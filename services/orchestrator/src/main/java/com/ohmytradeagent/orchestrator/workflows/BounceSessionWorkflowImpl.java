package com.ohmytradeagent.orchestrator.workflows;

import com.ohmytradeagent.contract.AuditEvent;
import com.ohmytradeagent.contract.GetOptionQuoteRequest;
import com.ohmytradeagent.contract.OptionQuoteResult;
import com.ohmytradeagent.contract.StrategyConfig;
import com.ohmytradeagent.contract.activities.BounceMarketActivity;
import com.ohmytradeagent.contract.activities.BounceMarketActivity.ContractPick;
import com.ohmytradeagent.contract.activities.BounceMarketActivity.DailyClose;
import com.ohmytradeagent.contract.activities.BounceMarketActivity.UnderlyingSnapshot;
import com.ohmytradeagent.contract.activities.BounceMarketActivity.VixClose;
import com.ohmytradeagent.contract.activities.GetOptionQuoteActivity;
import com.ohmytradeagent.contract.activities.MarketCalendarActivity;
import com.ohmytradeagent.orchestrator.activities.AuditActivities;
import com.ohmytradeagent.orchestrator.activities.CondorDayActivities;
import com.ohmytradeagent.orchestrator.activities.EventDayActivities;
import com.ohmytradeagent.orchestrator.activities.MarketCalendarActivities;
import com.ohmytradeagent.orchestrator.activities.StrategyActivities;
import com.ohmytradeagent.orchestrator.domain.BounceRules;
import com.ohmytradeagent.orchestrator.domain.BounceRules.SizeDecision;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Closing Bell Bounce (PLAN-2026-12-23 Phase 1) daily session. Net-new workflow type, no {@code
 * Workflow.getVersion} gates. Determinism mirrors {@link CondorSessionWorkflowImpl}: the body reads
 * no wall clock and no RNG except via {@code Workflow.*} helpers and Activity results; no signal
 * handlers. No exec activities are ever called; this is a pure data-and-audit session.
 *
 * <p>Flow: load config → dark/disabled/non-paper → market closed (broker calendar) → event skip
 * (EventDayActivities) → half-day (CondorDayActivities, skipEventDays=false) → late-start → sleep
 * to entry → read VIX → read SPY and QQQ underlying at entry minute → evaluate bounce rules → audit
 * one {@code BounceDecision} row per fund → on a signal: pick contract, audit entry BounceQuote →
 * sleep 2m → audit +2m BounceQuote → sleep 2m → audit +4m BounceQuote → sleep to 09:45 ET next
 * trading day → audit next_open BounceQuote. One fund failing never stops the other.
 */
public class BounceSessionWorkflowImpl implements BounceSessionWorkflow {

  static final List<String> FUNDS = List.of("SPY", "QQQ");

  /**
   * Number of daily closes passed to {@link BounceMarketActivity#underlying}. 120+ closes make the
   * EMA(10) seed influence negligible (seed × (9/11)^119 ≈ 4e-11).
   */
  static final int CLOSES = 120;

  /** Contract target premium = 0.2% of the underlying price. */
  static final double TARGET_PREMIUM_RATIO = 0.002;

  /** How far past {@code bounce_entry_et} a session may still start. */
  static final Duration MAX_LATE_START = Duration.ofMinutes(2);

  /** Interval between the entry mark and the first follow-up mark (+2m, +4m). */
  static final Duration MARK_INTERVAL = Duration.ofMinutes(2);

  /** Duration added to the next RTH open (09:30 ET) to reach the next-open mark time (09:45 ET). */
  static final Duration NEXT_OPEN_OFFSET = Duration.ofMinutes(15);

  static final String KIND_SKIP = "BounceSessionSkip";
  static final String KIND_DECISION = "BounceDecision";
  static final String KIND_QUOTE = "BounceQuote";

  private static final ActivityOptions DEFAULT_OPTIONS =
      ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build();

  // Market-data reads: short timeout so the entry quote is taken within ~30 seconds total (two
  // attempts × ~12s each). The activity never throws on stale/missing data; retries are for
  // transient infra failures only.
  private static final ActivityOptions MARKET_DATA_OPTIONS =
      ActivityOptions.newBuilder()
          .setTaskQueue(WatchlistTriggerWorkflowImpl.MARKET_DATA_TASK_QUEUE)
          .setStartToCloseTimeout(Duration.ofSeconds(20))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
          .build();

  private static final ActivityOptions BROKER_CALENDAR_OPTIONS =
      ActivityOptions.newBuilder()
          .setStartToCloseTimeout(Duration.ofSeconds(15))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
          .build();

  private final AuditActivities audit =
      Workflow.newActivityStub(AuditActivities.class, DEFAULT_OPTIONS);
  private final StrategyActivities strategy =
      Workflow.newActivityStub(StrategyActivities.class, DEFAULT_OPTIONS);
  private final MarketCalendarActivities calendar =
      Workflow.newActivityStub(MarketCalendarActivities.class, DEFAULT_OPTIONS);
  private final EventDayActivities eventDay =
      Workflow.newActivityStub(EventDayActivities.class, DEFAULT_OPTIONS);
  private final CondorDayActivities condorDay =
      Workflow.newActivityStub(CondorDayActivities.class, DEFAULT_OPTIONS);
  private final BounceMarketActivity bounceMarket =
      Workflow.newActivityStub(BounceMarketActivity.class, MARKET_DATA_OPTIONS);
  private final GetOptionQuoteActivity optionQuote =
      Workflow.newActivityStub(GetOptionQuoteActivity.class, MARKET_DATA_OPTIONS);

  private BounceSessionWorkflowInput input;

  @Override
  public String run(BounceSessionWorkflowInput in) {
    if (in.getSchemaVersion() > BounceSessionWorkflowInput.SCHEMA_VERSION) {
      throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure(
          "BounceSessionWorkflowInput schema_version "
              + in.getSchemaVersion()
              + " is newer than this build",
          "SchemaVersionUnsupported");
    }
    this.input = in;
    StrategyConfig config = strategy.get(in.getTenantId(), in.getStrategyId());

    // --- Skip filters ---

    if (Boolean.FALSE.equals(config.getEnabled())) {
      return skip("strategy_disabled");
    }
    if (config.getBounceEntryEt() == null) {
      return skip("dark_config");
    }
    String brokerTarget =
        config.getBrokerTarget() == null ? null : config.getBrokerTarget().value();
    if (brokerTarget == null || !brokerTarget.endsWith("-paper")) {
      return skip("non_paper_broker_target");
    }

    LocalDate today = calendar.todayEt();
    List<LocalDate> tradingToday = tradingCalendar(brokerTarget).tradingDays(today, today);
    if (tradingToday == null || tradingToday.isEmpty()) {
      return skip("market_closed");
    }

    // Skip on scheduled event days (always skips; no config toggle for bounce).
    String eventReason = eventDay.scheduledEventReason(today);
    if (eventReason != null) {
      return skip(eventReason);
    }

    // Skip on half-day early close: reuse CondorDayActivities with skipEventDays=false so it
    // returns only "half_day" and never "fomc" (which would double-skip; EventDayActivities covers
    // that). No Condor class changes required (open question 2 in the plan, settled here).
    String halfDayReason = condorDay.eventSkipReason(today, false);
    if (halfDayReason != null) {
      return skip(halfDayReason);
    }

    // Late-start guard: if more than MAX_LATE_START past the entry time, skip to avoid running
    // the frozen 15:55 signal rule at some later time of day.
    String entryEt = config.getBounceEntryEt();
    Duration untilLateCutoff =
        calendar.durationUntilEodCloseEt(LocalTime.parse(entryEt).plus(MAX_LATE_START));
    if (untilLateCutoff == null || untilLateCutoff.compareTo(Duration.ZERO) <= 0) {
      return skip("late_start");
    }

    // Sleep to entry. Closes and VIX may be read early per the plan, but simplest is to read
    // everything at entry. VIX is a daily CSV; reading it here (before the sleep) is fine.
    VixClose vix = readVix();

    Duration untilEntry = calendar.durationUntilEodCloseEt(LocalTime.parse(entryEt));
    if (untilEntry != null && untilEntry.compareTo(Duration.ZERO) > 0) {
      Workflow.sleep(untilEntry);
    }

    // Trading days window: past week + next 2 weeks. Used for expiry and next-open mark.
    // One call covers both; the broker calendar knows holidays.
    List<LocalDate> tradingDays;
    try {
      tradingDays =
          tradingCalendar(brokerTarget).tradingDays(today.minusDays(7), today.plusDays(14));
    } catch (ActivityFailure e) {
      tradingDays = List.of(today);
    }
    LocalDate prevTradingDay = prevTradingDay(tradingDays, today);
    LocalDate expiry = BounceRules.expiry(today, tradingDays);

    // --- Per-fund decision loop ---

    // Signals: funds that produced a non-null direction. Carry the pick result for marks.
    record FundSignal(
        String symbol,
        String occ,
        BigDecimal bid,
        BigDecimal ask,
        BigDecimal mid,
        OffsetDateTime quoteAt) {}
    List<FundSignal> signals = new ArrayList<>();

    for (String symbol : FUNDS) {
      UnderlyingSnapshot snap;
      try {
        snap = bounceMarket.underlying(symbol, CLOSES);
      } catch (ActivityFailure e) {
        // All retries exhausted: record as a decision row with the failure as the reason.
        logAudit(
            KIND_DECISION,
            decisionSubject(
                symbol,
                today,
                null,
                null,
                null,
                null,
                0.0,
                0.0,
                0,
                null,
                "activity_failed",
                null,
                null,
                1.0,
                null,
                expiry,
                config.getMaxContracts()));
        continue;
      }

      if (snap.reason() != null) {
        logAudit(
            KIND_DECISION,
            decisionSubject(
                symbol,
                today,
                null,
                snap.priceAt(),
                null,
                null,
                0.0,
                0.0,
                0,
                null,
                snap.reason(),
                null,
                null,
                1.0,
                null,
                expiry,
                config.getMaxContracts()));
        continue;
      }

      // Stale closes check: last close date must be the previous trading day.
      List<DailyClose> closes = snap.closes();
      if (closes == null || closes.isEmpty()) {
        logAudit(
            KIND_DECISION,
            decisionSubject(
                symbol,
                today,
                snap.price(),
                snap.priceAt(),
                null,
                null,
                0.0,
                0.0,
                0,
                null,
                "no_closes",
                vixClose(vix),
                vixDate(vix),
                1.0,
                null,
                expiry,
                config.getMaxContracts()));
        continue;
      }
      LocalDate lastCloseDate = closes.get(closes.size() - 1).date();
      if (prevTradingDay != null && !lastCloseDate.equals(prevTradingDay)) {
        logAudit(
            KIND_DECISION,
            decisionSubject(
                symbol,
                today,
                snap.price(),
                snap.priceAt(),
                null,
                lastCloseDate,
                0.0,
                0.0,
                closes.size(),
                null,
                "stale_closes",
                vixClose(vix),
                vixDate(vix),
                1.0,
                null,
                expiry,
                config.getMaxContracts()));
        continue;
      }

      double prevClose = closes.get(closes.size() - 1).close();
      List<Double> closeValues = closes.stream().map(DailyClose::close).toList();
      double ema10 = BounceRules.ema10(closeValues);
      double price = snap.price().doubleValue();
      double changePct = BounceRules.changePct(price, prevClose);
      String decision = BounceRules.decide(symbol, price, prevClose, ema10);

      SizeDecision size = BounceRules.sizeMultiplier(vixClose(vix), vixDate(vix), prevTradingDay);

      logAudit(
          KIND_DECISION,
          decisionSubject(
              symbol,
              today,
              snap.price(),
              snap.priceAt(),
              prevClose,
              lastCloseDate,
              changePct,
              ema10,
              closes.size(),
              decision,
              null,
              vixClose(vix),
              vixDate(vix),
              size.multiplier(),
              size.reason(),
              expiry,
              config.getMaxContracts()));

      if (decision != null && expiry != null) {
        BigDecimal targetPremium = snap.price().multiply(BigDecimal.valueOf(TARGET_PREMIUM_RATIO));
        ContractPick pick;
        try {
          pick = bounceMarket.pickContract(symbol, decision, expiry, targetPremium);
        } catch (ActivityFailure e) {
          // Pick failed; record entry mark with reason and skip further marks for this fund.
          logAudit(
              KIND_QUOTE,
              quoteSubject(symbol, "entry", null, null, null, null, null, "activity_failed"));
          continue;
        }
        // Audit the entry mark (quote from pickContract).
        logAudit(
            KIND_QUOTE,
            quoteSubject(
                symbol,
                "entry",
                pick.occ(),
                pick.bid(),
                pick.ask(),
                pick.mid(),
                pick.quoteAt(),
                pick.reason()));
        if (pick.reason() == null) {
          signals.add(
              new FundSignal(
                  symbol, pick.occ(), pick.bid(), pick.ask(), pick.mid(), pick.quoteAt()));
        }
      }
    }

    // --- Follow-up marks (only for funds that have a signal and a valid contract) ---

    if (!signals.isEmpty()) {
      // +2m mark
      Workflow.sleep(MARK_INTERVAL);
      for (FundSignal sig : signals) {
        OptionQuoteResult q2 = safeGetQuote(sig.occ());
        logAudit(KIND_QUOTE, quoteFromResult(sig.symbol(), "entry+2m", sig.occ(), q2));
      }

      // +4m mark
      Workflow.sleep(MARK_INTERVAL);
      for (FundSignal sig : signals) {
        OptionQuoteResult q4 = safeGetQuote(sig.occ());
        logAudit(KIND_QUOTE, quoteFromResult(sig.symbol(), "entry+4m", sig.occ(), q4));
      }

      // next_open mark: sleep to 09:30 ET next trading day + 15 minutes (09:45 ET).
      Duration untilNextOpen = calendar.durationUntilNextRthOpenEt();
      if (untilNextOpen != null && untilNextOpen.compareTo(Duration.ZERO) > 0) {
        Workflow.sleep(untilNextOpen.plus(NEXT_OPEN_OFFSET));
      }
      for (FundSignal sig : signals) {
        OptionQuoteResult qn = safeGetQuote(sig.occ());
        logAudit(KIND_QUOTE, quoteFromResult(sig.symbol(), "next_open", sig.occ(), qn));
      }
    }

    return "decided";
  }

  /**
   * Fetches a fresh option quote, returning null-bid/ask/mid with status as reason on failure.
   * Never throws.
   */
  private OptionQuoteResult safeGetQuote(String occ) {
    GetOptionQuoteRequest req = new GetOptionQuoteRequest();
    req.setSchemaVersion(1L);
    req.setTenantId(input.getTenantId());
    req.setStrategyId(input.getStrategyId());
    req.setContractSymbol(occ);
    try {
      return optionQuote.getOptionQuote(req);
    } catch (ActivityFailure e) {
      OptionQuoteResult r = new OptionQuoteResult();
      r.setStatus(OptionQuoteResult.Status.FAILED);
      return r;
    }
  }

  private VixClose readVix() {
    try {
      return bounceMarket.vixPrevClose();
    } catch (ActivityFailure e) {
      return new VixClose(null, 0, "activity_failed");
    }
  }

  private static Double vixClose(VixClose v) {
    return (v == null || v.reason() != null) ? null : v.close();
  }

  private static LocalDate vixDate(VixClose v) {
    return (v == null || v.reason() != null) ? null : v.date();
  }

  /**
   * Last trading day strictly before {@code today}, or null if the list doesn't cover it. The list
   * is assumed ascending.
   */
  private static LocalDate prevTradingDay(List<LocalDate> tradingDays, LocalDate today) {
    LocalDate prev = null;
    for (LocalDate d : tradingDays) {
      if (d.isBefore(today)) {
        prev = d;
      } else {
        break;
      }
    }
    return prev;
  }

  private static MarketCalendarActivity tradingCalendar(String brokerTarget) {
    // Task queue follows the "broker-<target>" convention without importing the factory class so
    // this session has no order-placement references. This session never places an order.
    return Workflow.newActivityStub(
        MarketCalendarActivity.class,
        ActivityOptions.newBuilder()
            .setTaskQueue("broker-" + brokerTarget)
            .setStartToCloseTimeout(Duration.ofSeconds(15))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
            .build());
  }

  private String skip(String reason) {
    logAudit(KIND_SKIP, subject("reason", reason));
    return "skip:" + reason;
  }

  private static Map<String, Object> decisionSubject(
      String symbol,
      LocalDate etDate,
      BigDecimal price,
      OffsetDateTime priceAt,
      Double prevClose,
      LocalDate prevCloseDate,
      double changePct,
      double ema10,
      int closesUsed,
      String decision,
      String reason,
      Double vixClose,
      LocalDate vixDate,
      double sizeMultiplier,
      String sizeReason,
      LocalDate expiry,
      Long maxContracts) {
    return subject(
        "et_date", etDate == null ? null : etDate.toString(),
        "symbol", symbol,
        "price", price,
        "price_at", priceAt,
        "prev_close", prevClose,
        "prev_close_date", prevCloseDate == null ? null : prevCloseDate.toString(),
        "change_pct", changePct,
        "ema10", ema10,
        "closes_used", closesUsed,
        "decision", decision,
        "reason", reason,
        "vix_close", vixClose,
        "vix_date", vixDate == null ? null : vixDate.toString(),
        "size_multiplier", sizeMultiplier,
        "size_reason", sizeReason,
        "expiry", expiry == null ? null : expiry.toString(),
        "max_contracts", maxContracts);
  }

  private static Map<String, Object> quoteSubject(
      String symbol,
      String mark,
      String occ,
      BigDecimal bid,
      BigDecimal ask,
      BigDecimal mid,
      OffsetDateTime quoteAt,
      String reason) {
    return subject(
        "symbol", symbol,
        "mark", mark,
        "occ", occ,
        "bid", bid,
        "ask", ask,
        "mid", mid,
        "quote_at", quoteAt,
        "reason", reason);
  }

  private Map<String, Object> quoteFromResult(
      String symbol, String mark, String occ, OptionQuoteResult result) {
    if (result == null
        || result.getStatus() == null
        || result.getStatus() != OptionQuoteResult.Status.OK) {
      String reason =
          result == null
              ? "null_result"
              : result.getStatus() == null
                  ? "null_status"
                  : result.getStatus().toString().toLowerCase();
      return quoteSubject(symbol, mark, occ, null, null, null, null, reason);
    }
    return quoteSubject(
        symbol, mark, occ, result.getBid(), result.getAsk(), result.getMid(), workflowNow(), null);
  }

  private void logAudit(String kind, Map<String, Object> subjectMap) {
    AuditEvent event = new AuditEvent();
    event.setSchemaVersion(1L);
    event.setTenantId(input.getTenantId());
    event.setStrategyId(input.getStrategyId());
    event.setEventId(Workflow.randomUUID().toString());
    event.setOccurredAt(workflowNow());
    event.setKind(kind);
    event.setSubject(new LinkedHashMap<>(subjectMap));
    event.setActor("workflow:BounceSessionWorkflow");
    event.setWorkflowId(Workflow.getInfo().getWorkflowId());
    audit.log(event);
  }

  static Map<String, Object> subject(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>(kv.length);
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  static OffsetDateTime workflowNow() {
    return OffsetDateTime.ofInstant(
        Instant.ofEpochMilli(Workflow.currentTimeMillis()), ZoneOffset.UTC);
  }
}
