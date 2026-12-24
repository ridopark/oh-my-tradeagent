package com.ohmytradeagent.orchestrator.workflows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.AuditEvent;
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
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * BounceSessionWorkflow: skip filters, decision rows per fund, signal-day marks, and error
 * handling.
 */
class BounceSessionWorkflowImplTest {

  private static final String CORE_QUEUE = "orchestrator-core";
  private static final String BROKER_QUEUE = "broker-alpaca-paper";
  private static final String MD_QUEUE = WatchlistTriggerWorkflowImpl.MARKET_DATA_TASK_QUEUE;
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 23);
  private static final LocalDate PREV_TRADING_DAY = LocalDate.of(2026, 12, 22);
  // First trading day >= TODAY + 4 calendar days = 2026-12-29
  private static final LocalDate EXPIRY = LocalDate.of(2026, 12, 29);

  private TestWorkflowEnvironment env;
  private AuditActivities audit;
  private StrategyActivities strategy;
  private MarketCalendarActivities calendar;
  private EventDayActivities eventDay;
  private CondorDayActivities condorDay;
  private BounceMarketActivity bounceMarket;
  private GetOptionQuoteActivity optionQuote;
  private MarketCalendarActivity tradingCalendar;

  @BeforeEach
  void setUp() {
    env = TestWorkflowEnvironment.newInstance();
    env.registerSearchAttribute("TenantStrategy", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);
    audit = Mockito.mock(AuditActivities.class);
    strategy = Mockito.mock(StrategyActivities.class);
    calendar = Mockito.mock(MarketCalendarActivities.class);
    eventDay = Mockito.mock(EventDayActivities.class);
    condorDay = Mockito.mock(CondorDayActivities.class);
    bounceMarket = Mockito.mock(BounceMarketActivity.class);
    optionQuote = Mockito.mock(GetOptionQuoteActivity.class);
    tradingCalendar = Mockito.mock(MarketCalendarActivity.class);

    when(strategy.get("staging_paper", "bounce_v1")).thenReturn(bounceConfig());
    when(calendar.todayEt()).thenReturn(TODAY);
    lenient().when(calendar.durationUntilEodCloseEt(any())).thenReturn(Duration.ofMinutes(5));
    lenient().when(calendar.durationUntilNextRthOpenEt()).thenReturn(Duration.ofHours(17));
    lenient().when(tradingCalendar.tradingDays(TODAY, TODAY)).thenReturn(List.of(TODAY));
    // Wide window for expiry + prev trading day computation:
    lenient()
        .when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
        .thenReturn(
            List.of(
                PREV_TRADING_DAY, TODAY, LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 29)));
    lenient().when(eventDay.scheduledEventReason(any())).thenReturn(null);
    lenient().when(condorDay.eventSkipReason(any(), anyBoolean())).thenReturn(null);
    lenient()
        .when(bounceMarket.vixPrevClose())
        .thenReturn(new VixClose(PREV_TRADING_DAY, 15.0, null));
    lenient().when(bounceMarket.underlying(anyString(), anyInt())).thenReturn(spySnapshot());
    lenient()
        .when(bounceMarket.pickContract(anyString(), anyString(), any(), any()))
        .thenReturn(noChain());
    lenient().when(optionQuote.getOptionQuote(any())).thenReturn(okQuote());

    Worker core = env.newWorker(CORE_QUEUE);
    core.registerWorkflowImplementationTypes(BounceSessionWorkflowImpl.class);
    core.registerActivitiesImplementations(audit, strategy, calendar, eventDay, condorDay);
    env.newWorker(MD_QUEUE).registerActivitiesImplementations(bounceMarket, optionQuote);
    env.newWorker(BROKER_QUEUE).registerActivitiesImplementations(tradingCalendar);
    env.start();
  }

  @AfterEach
  void tearDown() {
    env.close();
  }

  // --- Factory helpers ---

  static StrategyConfig bounceConfig() {
    return new StrategyConfig()
        .withBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_PAPER)
        .withBounceEntryEt("15:55")
        .withMaxContracts(100L);
  }

  /** Snapshot for SPY: price above prev close, below EMA → call signal. */
  private static UnderlyingSnapshot spySnapshot() {
    // prevClose = 578.00, price = 579.00; EMA10 ≈ 580 (closes at 580)
    List<DailyClose> closes =
        List.of(
            new DailyClose(PREV_TRADING_DAY.minusDays(1), 580.0),
            new DailyClose(PREV_TRADING_DAY, 578.0));
    return new UnderlyingSnapshot(
        new BigDecimal("579.00"),
        new BigDecimal("578.50"),
        new BigDecimal("579.50"),
        OffsetDateTime.of(2026, 12, 23, 20, 55, 0, 0, ZoneOffset.UTC),
        closes,
        null);
  }

  /**
   * Snapshot with no signal: price below prevClose by only 0.17% (not enough for a put) and above
   * ema10 (so not a call either). Safe to use for both SPY and QQQ in no-signal tests.
   */
  private static UnderlyingSnapshot noSignalSnapshot() {
    // prevClose=580, price=579, ema ≈ 580 from closes all at 580.
    // changePct = (579-580)/580 × 100 = -0.17241% → not <= -0.575, no put.
    // price=579 < prevClose=580 → not a call.
    List<DailyClose> closes =
        List.of(
            new DailyClose(PREV_TRADING_DAY.minusDays(1), 580.0),
            new DailyClose(PREV_TRADING_DAY, 580.0));
    return new UnderlyingSnapshot(
        new BigDecimal("579.00"),
        new BigDecimal("578.50"),
        new BigDecimal("579.50"),
        OffsetDateTime.of(2026, 12, 23, 20, 55, 0, 0, ZoneOffset.UTC),
        closes,
        null);
  }

  /** Snapshot for QQQ: no signal (price below prev close by small amount). */
  private static UnderlyingSnapshot qqqSnapshot() {
    List<DailyClose> closes =
        List.of(
            new DailyClose(PREV_TRADING_DAY.minusDays(1), 490.0),
            new DailyClose(PREV_TRADING_DAY, 500.0));
    return new UnderlyingSnapshot(
        new BigDecimal("495.00"),
        new BigDecimal("494.50"),
        new BigDecimal("495.50"),
        OffsetDateTime.of(2026, 12, 23, 20, 55, 0, 0, ZoneOffset.UTC),
        closes,
        null);
  }

  private static ContractPick goodPick() {
    return new ContractPick(
        "SPY261229C00580000",
        580,
        new BigDecimal("1.00"),
        new BigDecimal("1.20"),
        new BigDecimal("1.10"),
        OffsetDateTime.of(2026, 12, 23, 20, 55, 0, 0, ZoneOffset.UTC),
        null);
  }

  private static ContractPick noChain() {
    return new ContractPick(null, 0, null, null, null, null, "no_chain");
  }

  private static OptionQuoteResult okQuote() {
    OptionQuoteResult r = new OptionQuoteResult();
    r.setStatus(OptionQuoteResult.Status.OK);
    r.setBid(new BigDecimal("0.90"));
    r.setAsk(new BigDecimal("1.10"));
    r.setMid(new BigDecimal("1.00"));
    return r;
  }

  private String run() {
    BounceSessionWorkflow wf =
        env.getWorkflowClient()
            .newWorkflowStub(
                BounceSessionWorkflow.class,
                WorkflowOptions.newBuilder()
                    .setTaskQueue(CORE_QUEUE)
                    .setWorkflowId("t-staging_paper/s-bounce_v1/bounce-session/x")
                    .build());
    return wf.run(new BounceSessionWorkflowInput("staging_paper", "bounce_v1"));
  }

  private List<AuditEvent> audits() {
    ArgumentCaptor<AuditEvent> c = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, Mockito.atLeast(0)).log(c.capture());
    return c.getAllValues();
  }

  private List<AuditEvent> auditsOfKind(String kind) {
    return audits().stream().filter(e -> kind.equals(e.getKind())).collect(Collectors.toList());
  }

  // --- Skip tests ---

  @Test
  void strategyDisabled_skips() {
    when(strategy.get("staging_paper", "bounce_v1")).thenReturn(bounceConfig().withEnabled(false));

    assertThat(run()).isEqualTo("skip:strategy_disabled");

    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "strategy_disabled"));
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void darkConfig_skips() {
    when(strategy.get("staging_paper", "bounce_v1"))
        .thenReturn(bounceConfig().withBounceEntryEt(null));

    assertThat(run()).isEqualTo("skip:dark_config");
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void nonPaperBrokerTarget_skips() {
    when(strategy.get("staging_paper", "bounce_v1"))
        .thenReturn(bounceConfig().withBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_LIVE));

    assertThat(run()).isEqualTo("skip:non_paper_broker_target");
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void marketClosed_skips() {
    when(tradingCalendar.tradingDays(TODAY, TODAY)).thenReturn(List.of());

    assertThat(run()).isEqualTo("skip:market_closed");
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void fomcDay_skips() {
    when(eventDay.scheduledEventReason(TODAY)).thenReturn("fomc");

    assertThat(run()).isEqualTo("skip:fomc");

    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "fomc"));
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void halfDay_skips() {
    when(condorDay.eventSkipReason(TODAY, false)).thenReturn("half_day");

    assertThat(run()).isEqualTo("skip:half_day");
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void lateStart_skips() {
    // durationUntilEodCloseEt(entryEt + 2m) <= 0 → late start.
    // Set the late-cutoff duration to zero (already past).
    when(calendar.durationUntilEodCloseEt(any())).thenReturn(Duration.ZERO);

    assertThat(run()).isEqualTo("skip:late_start");
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  // --- Normal day: one BounceDecision per fund ---

  @Test
  void normalDay_auditsOneBounceDecisionPerFund() {
    // Both funds return a snapshot with no signal.
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());

    String result = run();

    assertThat(result).isEqualTo("decided");
    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    assertThat(decisions).hasSize(2);
    List<String> symbols =
        decisions.stream()
            .map(e -> (String) e.getSubject().get("symbol"))
            .collect(Collectors.toList());
    assertThat(symbols).containsExactlyInAnyOrder("SPY", "QQQ");
    // No signal → decision=null
    decisions.forEach(e -> assertThat(e.getSubject()).containsEntry("decision", null));
    // Required keys present
    decisions.forEach(
        e ->
            assertThat(e.getSubject())
                .containsKey("et_date")
                .containsKey("price")
                .containsKey("ema10")
                .containsKey("closes_used")
                .containsKey("vix_close")
                .containsKey("size_multiplier")
                .containsKey("expiry")
                .containsKey("max_contracts"));
  }

  @Test
  void missingPrice_producesDecisionRowWithReason() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(new UnderlyingSnapshot(null, null, null, null, null, "no_price"));
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());

    run();

    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    assertThat(decisions).hasSize(2);
    AuditEvent spyDecision =
        decisions.stream()
            .filter(e -> "SPY".equals(e.getSubject().get("symbol")))
            .findFirst()
            .orElseThrow();
    assertThat(spyDecision.getSubject()).containsEntry("reason", "no_price");
  }

  @Test
  void staleCloses_producesDecisionRowWithReason() {
    // Last close date = TODAY (not PREV_TRADING_DAY) → stale_closes.
    List<DailyClose> staleCloses =
        List.of(
            new DailyClose(TODAY.minusDays(2), 578.0),
            new DailyClose(TODAY, 580.0)); // TODAY, not PREV_TRADING_DAY
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(
            new UnderlyingSnapshot(
                new BigDecimal("581.00"),
                new BigDecimal("580.50"),
                new BigDecimal("581.50"),
                OffsetDateTime.now(ZoneOffset.UTC),
                staleCloses,
                null));
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());

    run();

    AuditEvent spyDecision =
        auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION).stream()
            .filter(e -> "SPY".equals(e.getSubject().get("symbol")))
            .findFirst()
            .orElseThrow();
    assertThat(spyDecision.getSubject()).containsEntry("reason", "stale_closes");
  }

  @Test
  void missingVix_producesDecisionWithSizeMultiplierHalf() {
    when(bounceMarket.vixPrevClose()).thenReturn(new VixClose(null, 0, "vix_unavailable"));
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());

    run();

    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    assertThat(decisions).hasSize(2);
    decisions.forEach(e -> assertThat(e.getSubject()).containsEntry("size_multiplier", 0.5));
  }

  @Test
  void oneFundFailing_doesNotStopTheOtherFundDecisionRow() {
    // SPY underlying() returns a no_price result; QQQ is fine.
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(new UnderlyingSnapshot(null, null, null, null, null, "no_price"));
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());

    String result = run();

    assertThat(result).isEqualTo("decided");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION)).hasSize(2);
  }

  // --- Signal day: marks ---

  @Test
  void signalDay_picksContractAndAuditsEntryPlusTwoMorePlusNextOpen() {
    // SPY produces a call signal (price above prevClose, below EMA10).
    // spySnapshot() gives price=579 > prevClose=578 AND price < EMA ≈580 → "C"
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(goodPick());

    String result = run();

    assertThat(result).isEqualTo("decided");

    // 1 decision per fund
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION)).hasSize(2);

    // BounceQuote marks: entry + entry+2m + entry+4m + next_open = 4 marks for SPY
    List<AuditEvent> quotes = auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE);
    assertThat(quotes).hasSize(4);

    List<String> marks =
        quotes.stream().map(e -> (String) e.getSubject().get("mark")).collect(Collectors.toList());
    assertThat(marks).containsExactly("entry", "entry+2m", "entry+4m", "next_open");

    // entry mark uses the pickContract result
    AuditEvent entryMark = quotes.get(0);
    assertThat(entryMark.getSubject())
        .containsEntry("occ", "SPY261229C00580000")
        .containsEntry("symbol", "SPY")
        .containsEntry("mark", "entry");

    // env.sleep was called for the 2m intervals and the overnight
    verify(optionQuote, Mockito.times(3)).getOptionQuote(any());
  }

  @Test
  void signalDay_pickContract_calledWithTarget0_2pctOfPrice() {
    // price = 579.00; target = 579 × 0.002 = 1.158
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(anyString(), anyString(), any(), any())).thenReturn(noChain());

    run();

    ArgumentCaptor<BigDecimal> target = ArgumentCaptor.forClass(BigDecimal.class);
    verify(bounceMarket).pickContract(eq("SPY"), eq("C"), eq(EXPIRY), target.capture());
    assertThat(target.getValue()).isEqualByComparingTo("1.1580");
  }

  @Test
  void noChain_skipsMarks_butDecisionRowStillAudited() {
    // SPY produces a signal but pickContract returns no_chain.
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(anyString(), anyString(), any(), any())).thenReturn(noChain());

    run();

    // The entry mark (with no_chain reason) is still audited.
    List<AuditEvent> quotes = auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE);
    assertThat(quotes).hasSize(1);
    assertThat(quotes.get(0).getSubject())
        .containsEntry("mark", "entry")
        .containsEntry("reason", "no_chain");

    // No follow-up marks or overnight sleep since there is no valid contract.
    verify(optionQuote, never()).getOptionQuote(any());
  }

  // ---- Defect 1: holiday-aware next_open ---

  @Test
  void nextOpenMark_doesNotUseDurationHelperThatIgnoresHolidays() {
    // On a signal day the next_open sleep must be computed from the broker calendar's next trading
    // day (holiday-aware), never via calendar.durationUntilNextRthOpenEt() (weekday-only).
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(goodPick());

    run();

    verify(calendar, Mockito.never()).durationUntilNextRthOpenEt();
    // next_open mark is still emitted
    List<AuditEvent> quotes = auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE);
    assertThat(quotes).hasSize(4);
    assertThat(quotes.get(3).getSubject()).containsEntry("mark", "next_open");
  }

  // ---- Defect 3: trading-days read before sleep, no_calendar on failure ---

  @Test
  void tradingDaysLacksHistory_producesNoCalendarDecisionRows() {
    // Empty tradingDays list: no previous day, no expiry, no next day → no_calendar rows.
    when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
        .thenReturn(java.util.List.of());

    String result = run();

    assertThat(result).isEqualTo("decided");
    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    assertThat(decisions).hasSize(2);
    decisions.forEach(e -> assertThat(e.getSubject()).containsEntry("reason", "no_calendar"));
    // No underlying reads: calendar failure short-circuits before the entry sleep
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  // ---- Defect 4: read both fund prices before deciding ---

  @Test
  void bothUnderlyingReadsHappenBeforeAnyPickContract() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(goodPick());

    run();

    org.mockito.InOrder order = Mockito.inOrder(bounceMarket);
    order.verify(bounceMarket).underlying("SPY", BounceSessionWorkflowImpl.CLOSES);
    order.verify(bounceMarket).underlying("QQQ", BounceSessionWorkflowImpl.CLOSES);
    order.verify(bounceMarket).pickContract(eq("SPY"), eq("C"), any(), any());
  }

  // ---- Defect 5: late-start re-check after sleep ---

  @Test
  void lateStartAfterSleep_skips() {
    // 1st call (pre-sleep late-start check): 5 min to cutoff → pass
    // 2nd call (until-entry): 5 min → sleep
    // 3rd call (post-sleep late-start check): 0 → skip
    when(calendar.durationUntilEodCloseEt(any()))
        .thenReturn(Duration.ofMinutes(5))
        .thenReturn(Duration.ofMinutes(5))
        .thenReturn(Duration.ZERO);

    assertThat(run()).isEqualTo("skip:late_start");
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  // ---- Defect 6: bid/ask/price_basis in BounceDecision, pick_basis in entry BounceQuote ---

  @Test
  void normalDay_decisionRowIncludesBidAskAndPriceBasis() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());

    run();

    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    decisions.forEach(
        e ->
            assertThat(e.getSubject())
                .containsKey("bid")
                .containsKey("ask")
                .containsEntry("price_basis", "nbbo_mid"));
  }

  @Test
  void signalDay_entryQuoteHasPickBasis() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(goodPick());

    run();

    AuditEvent entryQuote =
        auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE).stream()
            .filter(e -> "entry".equals(e.getSubject().get("mark")))
            .findFirst()
            .orElseThrow();
    assertThat(entryQuote.getSubject()).containsEntry("pick_basis", "quote_mid");
  }

  // ---- Defect 7: stale_quote (occ present) still gets +2m, +4m, next_open marks ---

  @Test
  void staleQuote_signalStillGetsFollowUpMarks() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    // stale_quote: occ is set, reason is "stale_quote" (non-null occ → must still get marks)
    ContractPick stale =
        new ContractPick(
            "SPY261229C00580000",
            580,
            new BigDecimal("1.00"),
            new BigDecimal("1.20"),
            new BigDecimal("1.10"),
            OffsetDateTime.of(2026, 12, 23, 18, 0, 0, 0, ZoneOffset.UTC),
            "stale_quote");
    when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(stale);

    String result = run();

    assertThat(result).isEqualTo("decided");
    List<AuditEvent> quotes = auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE);
    // entry + 2m + 4m + next_open
    assertThat(quotes).hasSize(4);
    assertThat(quotes.get(0).getSubject())
        .containsEntry("occ", "SPY261229C00580000")
        .containsEntry("reason", "stale_quote");
    assertThat(
            quotes.stream()
                .map(e -> (String) e.getSubject().get("mark"))
                .collect(Collectors.toList()))
        .containsExactly("entry", "entry+2m", "entry+4m", "next_open");
  }

  // ---- Defect 8: later marks use read_at (from retrievedAt), not quote_at / workflow clock ---

  @Test
  void followUpMarks_useReadAtFieldNotWorkflowClock() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(goodPick());

    OffsetDateTime retrieved = OffsetDateTime.of(2026, 12, 23, 20, 57, 30, 0, ZoneOffset.UTC);
    OptionQuoteResult okWithTime = new OptionQuoteResult();
    okWithTime.setStatus(OptionQuoteResult.Status.OK);
    okWithTime.setBid(new BigDecimal("0.90"));
    okWithTime.setAsk(new BigDecimal("1.10"));
    okWithTime.setMid(new BigDecimal("1.00"));
    okWithTime.setRetrievedAt(retrieved);
    okWithTime.setContractSymbol("SPY261229C00580000");
    okWithTime.setSchemaVersion(1L);
    when(optionQuote.getOptionQuote(any())).thenReturn(okWithTime);

    run();

    List<AuditEvent> quotes = auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE);
    // entry mark uses quote_at (from pickContract quoteAt)
    assertThat(quotes.get(0).getSubject()).containsKey("quote_at");
    // follow-up marks use read_at from retrievedAt, not the workflow clock
    AuditEvent mark2m = quotes.get(1);
    // After Temporal's Jackson round-trip, OffsetDateTime is serialized as an ISO-8601 String.
    assertThat(mark2m.getSubject())
        .containsKey("read_at")
        .doesNotContainKey("quote_at")
        .containsEntry("read_at", "2026-12-23T20:57:30Z");
  }

  // ---- Defect 9: max_contracts from BounceRules constants, TARGET_PREMIUM_RATIO from BounceRules

  @Test
  void maxContractsIsPerFundConstant_spyIs100_qqqIs50() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());

    run();

    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    AuditEvent spyRow =
        decisions.stream()
            .filter(e -> "SPY".equals(e.getSubject().get("symbol")))
            .findFirst()
            .orElseThrow();
    AuditEvent qqqRow =
        decisions.stream()
            .filter(e -> "QQQ".equals(e.getSubject().get("symbol")))
            .findFirst()
            .orElseThrow();
    // After Jackson round-trip, small longs deserialize as Integer.
    assertThat(((Number) spyRow.getSubject().get("max_contracts")).intValue()).isEqualTo(100);
    assertThat(((Number) qqqRow.getSubject().get("max_contracts")).intValue()).isEqualTo(50);
  }

  @Test
  void signalDay_targetPremiumIs0_2pctFromBounceRules() {
    // Uses BounceRules.TARGET_PREMIUM_RATIO (0.002) instead of a local constant.
    // price=579; target = 579 × 0.002 = 1.158
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(spySnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());
    when(bounceMarket.pickContract(anyString(), anyString(), any(), any())).thenReturn(noChain());

    run();

    ArgumentCaptor<java.math.BigDecimal> target =
        ArgumentCaptor.forClass(java.math.BigDecimal.class);
    verify(bounceMarket).pickContract(eq("SPY"), eq("C"), eq(EXPIRY), target.capture());
    assertThat(target.getValue()).isEqualByComparingTo("1.1580");
  }

  // ---- Defect 10: null for uncomputed fields (not 0.0 / 1.0) ---

  @Test
  void activityFailedDecisionRow_hasNullForUncomputedFields() {
    // The activity throws: snap=null; change_pct/ema10/size_multiplier are uncomputed → null
    lenient()
        .when(bounceMarket.underlying(eq("SPY"), anyInt()))
        .thenThrow(new RuntimeException("test failure"));
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(qqqSnapshot());

    run();

    AuditEvent spyRow =
        auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION).stream()
            .filter(e -> "SPY".equals(e.getSubject().get("symbol")))
            .findFirst()
            .orElseThrow();
    assertThat(spyRow.getSubject()).containsEntry("reason", "activity_failed");
    // These must be null (not 0.0 or 1.0)
    assertThat(spyRow.getSubject().get("change_pct")).isNull();
    assertThat(spyRow.getSubject().get("ema10")).isNull();
    assertThat(spyRow.getSubject().get("size_multiplier")).isNull();
  }
}
