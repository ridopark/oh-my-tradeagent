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
import com.ohmytradeagent.contract.identity.WorkflowIds;
import com.ohmytradeagent.orchestrator.activities.AuditActivities;
import com.ohmytradeagent.orchestrator.activities.CondorDayActivities;
import com.ohmytradeagent.orchestrator.activities.EventDayActivities;
import com.ohmytradeagent.orchestrator.activities.MarketCalendarActivities;
import com.ohmytradeagent.orchestrator.activities.StrategyActivities;
import com.ohmytradeagent.orchestrator.domain.BounceRules;
import com.ohmytradeagent.orchestrator.domain.BounceRules.SizeDecision;
import com.ohmytradeagent.orchestrator.domain.NextSessionExit;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.enums.v1.ParentClosePolicy;
import io.temporal.api.enums.v1.WorkflowIdReusePolicy;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ChildWorkflowFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Closing Bell Bounce (PLAN-2026-12-23 Phase 1) daily session. Determinism mirrors {@link
 * CondorSessionWorkflowImpl}: the body reads no wall clock and no RNG except via {@code Workflow.*}
 * helpers and Activity results; no signal handlers. This session never places an order itself: with
 * {@code bounce_place_orders=true} it starts one {@link BounceEntryWorkflow} per fund that has a
 * signal (PLAN-2026-12-24 Phase 3).
 *
 * <p>Flow: load config → dark/disabled/non-paper → event skip (EventDayActivities) → half-day
 * (CondorDayActivities, skipEventDays=false) → late-start → read VIX → read trading-days window →
 * no_calendar / market_closed guards → sleep to entry → late-start re-check → read BOTH underlying
 * prices → decide + pick contract per fund → audit one {@code BounceDecision} row per fund → on a
 * signal (occ present): audit entry BounceQuote → sleep 2m → audit +2m BounceQuote → sleep 2m →
 * audit +4m BounceQuote → sleep to 09:45 ET next trading day (from the broker calendar,
 * holiday-aware) → audit next_open BounceQuote. One fund failing never stops the other.
 */
public class BounceSessionWorkflowImpl implements BounceSessionWorkflow {

  static final List<String> FUNDS = List.of("SPY", "QQQ");

  /**
   * Number of daily closes passed to {@link BounceMarketActivity#underlying}. 120+ closes make the
   * EMA(10) seed influence negligible (seed × (9/11)^119 ≈ 4e-11).
   */
  static final int CLOSES = 120;

  /** How far past {@code bounce_entry_et} a session may still start. */
  static final Duration MAX_LATE_START = Duration.ofMinutes(2);

  /** Interval between the entry mark and the first follow-up mark (+2m, +4m). */
  static final Duration MARK_INTERVAL = Duration.ofMinutes(2);

  /**
   * ET time for the next-open mark (09:45 ET). Used with the broker-calendar next trading day to
   * compute a holiday-aware sleep that is immune to {@code durationUntilNextRthOpenEt}'s weekday-
   * only limitation.
   */
  static final LocalTime NEXT_OPEN_TIME_ET = LocalTime.of(9, 45);

  /**
   * Eastern Time zone identifier used for the next-open sleep computation. The JVM's timezone
   * database is loaded deterministically, so this is safe inside a Temporal workflow.
   */
  static final ZoneId ET_ZONE = ZoneId.of("America/New_York");

  static final String KIND_SKIP = "BounceSessionSkip";
  static final String KIND_DECISION = "BounceDecision";
  static final String KIND_QUOTE = "BounceQuote";

  private static final ActivityOptions DEFAULT_OPTIONS =
      ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build();

  // Market-data reads: short timeout so the entry quote is taken within ~30 seconds total (two
  // attempts × ~12s each). The activity never throws on stale/missing data; retries are for
  // transient infra failures only.
  // 30 s schedule-to-close, 12 s start-to-close, 2 attempts. A queued task
  // must start within 18 s and finish within 12 s or fail fast.
  private static final ActivityOptions MARKET_DATA_OPTIONS =
      ActivityOptions.newBuilder()
          .setTaskQueue(WatchlistTriggerWorkflowImpl.MARKET_DATA_TASK_QUEUE)
          .setScheduleToCloseTimeout(Duration.ofSeconds(30))
          .setStartToCloseTimeout(Duration.ofSeconds(12))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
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

    // Late-start guard (PRE-SLEEP): if more than MAX_LATE_START past the entry time, skip to avoid
    // running the frozen 15:55 signal rule at some later time of day.
    String entryEt = config.getBounceEntryEt();
    LocalTime entryTime = LocalTime.parse(entryEt);
    Duration untilLateCutoff = calendar.durationUntilEodCloseEt(entryTime.plus(MAX_LATE_START));
    if (untilLateCutoff == null || untilLateCutoff.compareTo(Duration.ZERO) <= 0) {
      return skip("late_start");
    }

    // VIX (read before the entry sleep; it is a daily CSV row that does not change intraday).
    VixClose vix = readVix();

    // One consolidated calendar call covers market_closed, prev-day stale-closes check,
    // expiry, and next-open mark. Read BEFORE the entry sleep so a calendar failure is detected
    // before we waste time sleeping, and so all derived values use the same consistent snapshot.
    List<LocalDate> tradingDays;
    try {
      tradingDays =
          tradingCalendar(brokerTarget).tradingDays(today.minusDays(7), today.plusDays(14));
    } catch (ActivityFailure e) {
      tradingDays = null;
    }
    // The broker adapter returns an empty list when it gets no answer; the window always holds
    // days.
    if (tradingDays == null || tradingDays.isEmpty()) {
      return skip("no_calendar");
    }
    if (!tradingDays.contains(today)) {
      return skip("market_closed");
    }
    LocalDate prevTradingDay = prevTradingDay(tradingDays, today);
    LocalDate nextTradingDay = nextTradingDay(tradingDays, today);
    LocalDate expiry = BounceRules.expiry(today, tradingDays);

    // If the calendar can't answer the previous day or the next trading day, we cannot run the
    // stale-closes check or the next-open mark: emit no_calendar decision rows and exit cleanly.
    if (prevTradingDay == null || nextTradingDay == null) {
      for (String symbol : FUNDS) {
        logAudit(
            KIND_DECISION,
            subject("et_date", today.toString(), "symbol", symbol, "reason", "no_calendar"));
      }
      return "decided";
    }

    // Sleep to entry.
    Duration untilEntry = calendar.durationUntilEodCloseEt(entryTime);
    if (untilEntry != null && untilEntry.compareTo(Duration.ZERO) > 0) {
      Workflow.sleep(untilEntry);
    }

    // Late-start guard (POST-SLEEP): if the worker was down across 15:55, the timer fires late and
    // the rule would run at the wrong time. Re-check after waking.
    Duration untilLateCutoff2 = calendar.durationUntilEodCloseEt(entryTime.plus(MAX_LATE_START));
    if (untilLateCutoff2 == null || untilLateCutoff2.compareTo(Duration.ZERO) <= 0) {
      return skip("late_start");
    }

    // --- Read BOTH fund prices at the entry minute before deciding ---
    // Reading both before the decision loop ensures QQQ's read is not delayed by SPY's
    // contract pick and audit.
    Map<String, UnderlyingSnapshot> snapshots = new LinkedHashMap<>();
    for (String symbol : FUNDS) {
      try {
        snapshots.put(symbol, bounceMarket.underlying(symbol, CLOSES));
      } catch (ActivityFailure e) {
        snapshots.put(symbol, null); // null sentinel = activity exhausted all retries
      }
    }

    // entry instant for the priceAt window guard.
    Instant entryInstant = today.atTime(entryTime).atZone(ET_ZONE).toInstant();

    // Sessions recorded before this marker, and strategies without the setting, start no children.
    boolean placeOrders =
        Workflow.getVersion("bounce-orders-v1", Workflow.DEFAULT_VERSION, 1) >= 1
            && Boolean.TRUE.equals(config.getBouncePlaceOrders());
    // Resolved before any order: a lot must never be bought without a sale time.
    Instant scheduledExit =
        placeOrders && config.getNextSessionExitEt() != null
            ? NextSessionExit.forFreshEntry(
                today, LocalTime.parse(config.getNextSessionExitEt()), tradingDays)
            : null;
    Map<String, BounceEntryWorkflow> entries = new LinkedHashMap<>();

    // --- Per-fund decision loop ---

    // FundSignal carries only what the follow-up quote loop needs (occ for the quote
    // request, symbol for the audit row). bid/ask/mid/quoteAt from the pick are not read later.
    record FundSignal(String symbol, String occ) {}
    List<FundSignal> signals = new ArrayList<>();

    for (String symbol : FUNDS) {
      UnderlyingSnapshot snap = snapshots.get(symbol);

      if (snap == null) {
        // All activity retries exhausted.
        logAudit(
            KIND_DECISION,
            subject(
                "et_date",
                today.toString(),
                "symbol",
                symbol,
                "reason",
                "activity_failed",
                "expiry",
                expiry == null ? null : expiry.toString(),
                "max_contracts",
                (long) BounceRules.maxContracts(symbol)));
        continue;
      }

      if (snap.reason() != null) {
        // snap.reason() catches "no_closes" (set by the activity when closes is empty),
        // making a later workflow-side closes==null/empty check dead. Include price/bid/ask/vix
        // here so "no_closes" rows carry the same fields as "stale_closes" rows.
        logAudit(
            KIND_DECISION,
            subject(
                "et_date", today.toString(),
                "symbol", symbol,
                "price", snap.price(),
                "bid", snap.bid(),
                "ask", snap.ask(),
                "price_at", snap.priceAt(),
                "price_basis", snap.price() != null ? "nbbo_mid" : null,
                "reason", snap.reason(),
                "vix_close", vixClose(vix),
                "vix_date", vixDateStr(vix),
                "expiry", expiry == null ? null : expiry.toString(),
                "max_contracts", (long) BounceRules.maxContracts(symbol)));
        continue;
      }

      // workflow-level price-window guard. The activity's own stale check runs before
      // this, but cannot detect a late price caused by a backed-up Temporal task queue (the
      // activity considers its quote fresh even if the queue delayed it past the entry window).
      if (snap.priceAt() != null) {
        Instant priceInstant = snap.priceAt().toInstant();
        if (priceInstant.isBefore(entryInstant.minus(Duration.ofSeconds(60)))) {
          logAudit(
              KIND_DECISION,
              subject(
                  "et_date", today.toString(),
                  "symbol", symbol,
                  "price", snap.price(),
                  "bid", snap.bid(),
                  "ask", snap.ask(),
                  "price_at", snap.priceAt(),
                  "price_basis", "nbbo_mid",
                  "reason", "stale_price",
                  "vix_close", vixClose(vix),
                  "vix_date", vixDateStr(vix),
                  "expiry", expiry == null ? null : expiry.toString(),
                  "max_contracts", (long) BounceRules.maxContracts(symbol)));
          continue;
        }
        if (priceInstant.isAfter(entryInstant.plus(MAX_LATE_START))) {
          logAudit(
              KIND_DECISION,
              subject(
                  "et_date", today.toString(),
                  "symbol", symbol,
                  "price", snap.price(),
                  "bid", snap.bid(),
                  "ask", snap.ask(),
                  "price_at", snap.priceAt(),
                  "price_basis", "nbbo_mid",
                  "reason", "late_price",
                  "vix_close", vixClose(vix),
                  "vix_date", vixDateStr(vix),
                  "expiry", expiry == null ? null : expiry.toString(),
                  "max_contracts", (long) BounceRules.maxContracts(symbol)));
          continue;
        }
      }

      // Stale closes check: last close date must be the previous trading day.
      List<DailyClose> closes = snap.closes();
      LocalDate lastCloseDate = closes.get(closes.size() - 1).date();
      if (!lastCloseDate.equals(prevTradingDay)) {
        logAudit(
            KIND_DECISION,
            subject(
                "et_date", today.toString(),
                "symbol", symbol,
                "price", snap.price(),
                "bid", snap.bid(),
                "ask", snap.ask(),
                "price_at", snap.priceAt(),
                "price_basis", "nbbo_mid",
                "prev_close_date", lastCloseDate.toString(),
                "closes_used", closes.size(),
                "reason", "stale_closes",
                "vix_close", vixClose(vix),
                "vix_date", vixDateStr(vix),
                "expiry", expiry == null ? null : expiry.toString(),
                "max_contracts", (long) BounceRules.maxContracts(symbol)));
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
          subject(
              "et_date", today.toString(),
              "symbol", symbol,
              "price", snap.price(),
              "bid", snap.bid(),
              "ask", snap.ask(),
              "price_at", snap.priceAt(),
              "price_basis", "nbbo_mid",
              "prev_close", prevClose,
              "prev_close_date", lastCloseDate.toString(),
              "change_pct", changePct,
              "ema10", ema10,
              "closes_used", closes.size(),
              "decision", decision,
              "vix_close", vixClose(vix),
              "vix_date", vixDateStr(vix),
              "size_multiplier", size.multiplier(),
              "size_reason", size.reason(),
              "reason", null, // always present; null = no skip reason
              "expiry", expiry == null ? null : expiry.toString(),
              "max_contracts", (long) BounceRules.maxContracts(symbol)));

      if (decision != null && expiry != null) {
        BigDecimal targetPremium =
            snap.price().multiply(BigDecimal.valueOf(BounceRules.TARGET_PREMIUM_RATIO));
        ContractPick pick;
        try {
          pick = bounceMarket.pickContract(symbol, decision, expiry, targetPremium);
        } catch (ActivityFailure e) {
          // Pick failed; record entry mark with reason and skip further marks for this fund.
          logAudit(
              KIND_QUOTE,
              subject("symbol", symbol, "mark", "entry", "occ", null, "reason", "activity_failed"));
          continue;
        }
        // Audit the entry mark (quote from pickContract).
        // pick_basis records that live selects on quote mids (not traded prices as the page did).
        logAudit(
            KIND_QUOTE,
            subject(
                "symbol", symbol,
                "mark", "entry",
                "occ", pick.occ(),
                "bid", pick.bid(),
                "ask", pick.ask(),
                "mid", pick.mid(),
                "quote_at", pick.quoteAt(),
                "pick_basis", pick.reason() == null ? "quote_mid" : null,
                "reason", pick.reason()));
        // Add to signals when there is a contract OCC (success or stale_quote).
        // A stale_quote has an OCC and known prices; its follow-up marks are still useful.
        // Only no_chain (occ == null) has no contract to quote.
        if (pick.occ() != null) {
          signals.add(new FundSignal(symbol, pick.occ()));
        }

        if (placeOrders) {
          String noEntryReason =
              pick.reason() != null
                  ? pick.reason()
                  : scheduledExit == null ? "no_exit_time_configured" : null;
          if (noEntryReason != null) {
            auditNoEntry(today, symbol, noEntryReason, null);
            continue;
          }
          BounceEntryWorkflowInput entry = new BounceEntryWorkflowInput();
          entry.setTenantId(in.getTenantId());
          entry.setStrategyId(in.getStrategyId());
          entry.setEtDate(today.toString());
          entry.setSymbol(symbol);
          entry.setRight(decision);
          entry.setOcc(pick.occ());
          entry.setExpiry(expiry.toString());
          entry.setDecisionTimeBid(pick.bid());
          entry.setDecisionTimeAsk(pick.ask());
          entry.setSizeMultiplier(BigDecimal.valueOf(size.multiplier()));
          entry.setSizeReason(size.reason());
          entry.setScheduledExitAt(scheduledExit.toString());
          entry.setCancelAt(entryInstant.plus(BounceRules.ENTRY_WINDOW).toString());
          entry.setBrokerTarget(brokerTarget);
          entries.put(symbol, startEntry(entry));
        }
      }
    }

    // Checked only after every fund's entry was started, so one fund never waits for the other.
    entries.forEach((symbol, entry) -> auditFailedStart(today, symbol, entry));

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

      // next_open mark: sleep to 09:45 ET on the next trading day from the broker calendar.
      // Uses nextTradingDay (holiday-aware) rather than durationUntilNextRthOpenEt() (which
      // only knows weekdays). The ET instant is computed deterministically from the Temporal
      // workflow clock and the JVM's timezone database.
      Instant nextOpenInstant =
          nextTradingDay.atTime(NEXT_OPEN_TIME_ET).atZone(ET_ZONE).toInstant();
      Duration untilNextOpen =
          Duration.between(Instant.ofEpochMilli(Workflow.currentTimeMillis()), nextOpenInstant);
      if (untilNextOpen.compareTo(Duration.ZERO) > 0) {
        Workflow.sleep(untilNextOpen);
      }
      for (FundSignal sig : signals) {
        OptionQuoteResult qn = safeGetQuote(sig.occ());
        logAudit(KIND_QUOTE, quoteFromResult(sig.symbol(), "next_open", sig.occ(), qn));
      }
    }

    return "decided";
  }

  /** Starts the fund's entry without waiting for it. It outlives this session. */
  private static BounceEntryWorkflow startEntry(BounceEntryWorkflowInput entry) {
    BounceEntryWorkflow child =
        Workflow.newChildWorkflowStub(
            BounceEntryWorkflow.class,
            ChildWorkflowOptions.newBuilder()
                .setWorkflowId(
                    WorkflowIds.bounceEntry(
                        entry.getTenantId(),
                        entry.getStrategyId(),
                        entry.getEtDate(),
                        entry.getSymbol()))
                .setWorkflowIdReusePolicy(
                    WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                .setParentClosePolicy(ParentClosePolicy.PARENT_CLOSE_POLICY_ABANDON)
                .build());
    Async.procedure(child::run, entry);
    return child;
  }

  private void auditFailedStart(LocalDate today, String symbol, BounceEntryWorkflow entry) {
    try {
      Workflow.getWorkflowExecution(entry).get();
    } catch (ChildWorkflowFailure e) {
      boolean duplicate = e.getCause() instanceof WorkflowExecutionAlreadyStarted;
      auditNoEntry(
          today,
          symbol,
          duplicate ? "already_started_today" : "child_start_failed",
          duplicate ? null : e.getMessage());
    }
  }

  private void auditNoEntry(LocalDate today, String symbol, String reason, String detail) {
    logAudit(
        BounceEntryWorkflowImpl.KIND_SKIPPED,
        subject("symbol", symbol, "et_date", today.toString(), "reason", reason, "detail", detail));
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

  private static String vixDateStr(VixClose v) {
    LocalDate d = vixDate(v);
    return d == null ? null : d.toString();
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

  /**
   * First trading day strictly after {@code today}, or null if the list doesn't have one. Used for
   * the next-open mark (holiday-aware; a weekday-only helper would miss holidays).
   */
  private static LocalDate nextTradingDay(List<LocalDate> tradingDays, LocalDate today) {
    for (LocalDate d : tradingDays) {
      if (d.isAfter(today)) {
        return d;
      }
    }
    return null;
  }

  private static MarketCalendarActivity tradingCalendar(String brokerTarget) {
    // Task queue follows the "broker-<target>" convention without importing the factory class so
    // this session has no order-placement references. This session never places an order.
    return Workflow.newActivityStub(
        MarketCalendarActivity.class,
        ActivityOptions.newBuilder()
            .setTaskQueue("broker-" + brokerTarget)
            .setStartToCloseTimeout(Duration.ofSeconds(15))
            // Bounds a broker worker outage, so the day still gets a no_calendar row.
            .setScheduleToCloseTimeout(Duration.ofSeconds(60))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
            .build());
  }

  private String skip(String reason) {
    logAudit(KIND_SKIP, subject("reason", reason));
    return "skip:" + reason;
  }

  /**
   * Builds the audit subject for a follow-up option quote mark (entry+2m, entry+4m, next_open).
   * Uses {@code quote_at} (from {@link OptionQuoteResult#getRetrievedAt()}) to record the actual
   * snapshot time; this aligns with the entry mark's {@code quote_at} from {@link
   * BounceMarketActivity.ContractPick#quoteAt()}.
   */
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
      return subject("symbol", symbol, "mark", mark, "occ", occ, "reason", reason);
    }
    return subject(
        "symbol",
        symbol,
        "mark",
        mark,
        "occ",
        occ,
        "bid",
        result.getBid(),
        "ask",
        result.getAsk(),
        "mid",
        result.getMid(),
        "quote_at",
        result.getRetrievedAt(),
        "reason",
        null);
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
