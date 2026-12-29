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
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * BounceSessionWorkflow: skip filters, decision rows per fund, signal-day marks, and error
 * handling. Covers the v1 rules; v2 is in {@link BounceSessionV2RulesTest}.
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
    // Single consolidated calendar call: provides market-open check + expiry/prev-day.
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
    core.registerWorkflowImplementationTypes(
        V1RulesSession.class, RecordingBounceEntryWorkflowImpl.class);
    RecordingBounceEntryWorkflowImpl.STARTED.clear();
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
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "dark_config"));
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void nonPaperBrokerTarget_skips() {
    when(strategy.get("staging_paper", "bounce_v1"))
        .thenReturn(bounceConfig().withBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_LIVE));

    assertThat(run()).isEqualTo("skip:non_paper_broker_target");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(
            e -> assertThat(e.getSubject()).containsEntry("reason", "non_paper_broker_target"));
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void calendarReturnsEmpty_skipsWithNoCalendar() {
    when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14))).thenReturn(List.of());

    assertThat(run()).isEqualTo("skip:no_calendar");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "no_calendar"));
  }

  @Test
  void marketClosed_skips() {
    // With the consolidated calendar call, market_closed fires when today is not in the list.
    when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
        .thenReturn(List.of(PREV_TRADING_DAY)); // list without TODAY

    assertThat(run()).isEqualTo("skip:market_closed");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "market_closed"));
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
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "half_day"));
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void lateStart_skips() {
    // durationUntilEodCloseEt(entryEt + 2m) <= 0 → late start.
    // Set the late-cutoff duration to zero (already past).
    when(calendar.durationUntilEodCloseEt(any())).thenReturn(Duration.ZERO);

    assertThat(run()).isEqualTo("skip:late_start");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "late_start"));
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
                // priceAt within the entry window: 2026-12-23 20:55 UTC (entry = 15:55 EST = 20:55
                // UTC).
                OffsetDateTime.of(2026, 12, 23, 20, 55, 0, 0, ZoneOffset.UTC),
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
    // List with only TODAY: today is a trading day (not market_closed) but no prev/next days
    // → no_calendar decision rows (cannot compute expiry or stale-closes check).
    when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
        .thenReturn(java.util.List.of(TODAY));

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
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "late_start"));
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
  void followUpMarks_useQuoteAtFromRetrievedAt() {
    // follow-up marks use quote_at (from retrievedAt), not the workflow clock.
    // The plan names the field quote_at for all four marks (entry uses pick's quoteAt,
    // follow-ups use OptionQuoteResult's retrievedAt under the same key).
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
    // follow-up marks use quote_at from retrievedAt — NOT read_at
    AuditEvent mark2m = quotes.get(1);
    // After Temporal's Jackson round-trip, OffsetDateTime is serialized as an ISO-8601 String.
    assertThat(mark2m.getSubject())
        .containsKey("quote_at")
        .doesNotContainKey("read_at")
        .containsEntry("quote_at", "2026-12-23T20:57:30Z");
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

  // ---- calendar failure skips with no_calendar (not workflow failure) ---

  @Test
  void calendarActivityThrows_skipsWithNoCalendar() {
    // When the broker-queue calendar activity throws (Temporal wraps it in ActivityFailure),
    // the workflow must write a skip row instead of failing the workflow with zero audit rows.
    when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
        .thenThrow(new RuntimeException("broker queue down"));

    String result = run();

    assertThat(result).isEqualTo("skip:no_calendar");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "no_calendar"));
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  @Test
  void calendarReturnsNull_skipsWithNoCalendar() {
    // docs/development.md convention: null = calendar unavailable; must produce a skip not a
    // failure.
    when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14))).thenReturn(null);

    String result = run();

    assertThat(result).isEqualTo("skip:no_calendar");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_SKIP))
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getSubject()).containsEntry("reason", "no_calendar"));
    verify(bounceMarket, never()).underlying(anyString(), anyInt());
  }

  // ---- priceAt window guard (workflow-level) ---

  @Test
  void priceAt_beforeEntryMinus60s_setsStalePrice() {
    // priceAt = 20:52 UTC; entry = 15:55 ET (20:55 UTC); entry-60s = 20:54 UTC.
    // 20:52 < 20:54 → stale_price from the workflow's window guard.
    OffsetDateTime stale = OffsetDateTime.of(2026, 12, 23, 20, 52, 0, 0, ZoneOffset.UTC);
    UnderlyingSnapshot snap =
        new UnderlyingSnapshot(
            new BigDecimal("579.00"),
            new BigDecimal("578.50"),
            new BigDecimal("579.50"),
            stale,
            List.of(new DailyClose(PREV_TRADING_DAY, 578.0)),
            null); // reason=null: activity says it's fine, workflow window guard rejects it
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES)).thenReturn(snap);
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES)).thenReturn(snap);

    run();

    // Both funds should have stale_price (window guard fires for all funds)
    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    assertThat(decisions).hasSize(2);
    decisions.forEach(e -> assertThat(e.getSubject()).containsEntry("reason", "stale_price"));
  }

  @Test
  void priceAt_afterEntryPlusMaxLateStart_setsLatePrice() {
    // priceAt = 20:58 UTC; entry = 20:55 UTC; entry+2m = 20:57 UTC.
    // 20:58 > 20:57 → late_price from the workflow's window guard.
    OffsetDateTime late = OffsetDateTime.of(2026, 12, 23, 20, 58, 0, 0, ZoneOffset.UTC);
    UnderlyingSnapshot snap =
        new UnderlyingSnapshot(
            new BigDecimal("579.00"),
            new BigDecimal("578.50"),
            new BigDecimal("579.50"),
            late,
            List.of(new DailyClose(PREV_TRADING_DAY, 578.0)),
            null); // reason=null: activity says it's fine, workflow window guard rejects it
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES)).thenReturn(snap);
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES)).thenReturn(snap);

    run();

    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    assertThat(decisions).hasSize(2);
    decisions.forEach(e -> assertThat(e.getSubject()).containsEntry("reason", "late_price"));
  }

  // ---- success decision row must include reason=null ---

  @Test
  void successDecisionRow_hasNullReasonKey() {
    when(bounceMarket.underlying("SPY", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());

    run();

    List<AuditEvent> decisions = auditsOfKind(BounceSessionWorkflowImpl.KIND_DECISION);
    decisions.forEach(
        e ->
            assertThat(e.getSubject())
                .containsKey("reason") // key must exist even when value is null
                .satisfies(s -> assertThat(s.get("reason")).isNull()));
  }

  // ---- pinned-clock test with workflow-time assertions ---

  /**
   * Thursday 2026-04-02 15:54 ET (Good Friday 2026-04-03 closed). Workflow fires at 15:55 ET. Marks
   * should land at 15:55, 15:57, 15:59 ET and Monday 2026-04-06 09:45 ET. Expiry = 2026-04-06.
   */
  @Test
  void pinnedClock_signalDay_marksHaveCorrectWorkflowTimes() {
    // 2026-04-02 15:54 ET = 2026-04-02T19:54:00Z (April is EDT, UTC-4).
    Instant initialTime = Instant.parse("2026-04-02T19:54:00Z");

    LocalDate pinnedToday = LocalDate.of(2026, 4, 2);
    LocalDate prevTd = LocalDate.of(2026, 4, 1);
    LocalDate nextTd = LocalDate.of(2026, 4, 6); // Monday (Good Friday 04-03 closed)
    // Trading days: Good Friday 04-03 excluded; expiry = 04-06 (first day >= 04-02 + 4 cal days).
    List<LocalDate> pinnedDays = List.of(prevTd, pinnedToday, nextTd, LocalDate.of(2026, 4, 7));

    // Snapshot for SPY: price 539 > prevClose 538, EMA ≈ 539.6 → price < EMA → call signal.
    OffsetDateTime priceAt = OffsetDateTime.parse("2026-04-02T19:55:00Z");
    List<DailyClose> pinnedCloses =
        List.of(new DailyClose(prevTd.minusDays(1), 540.0), new DailyClose(prevTd, 538.0));
    UnderlyingSnapshot pinnedSnap =
        new UnderlyingSnapshot(
            new BigDecimal("539.00"),
            new BigDecimal("538.50"),
            new BigDecimal("539.50"),
            priceAt,
            pinnedCloses,
            null);

    // Snapshot for QQQ: price 537 < prevClose 538 → no call; change -0.186% → no put.
    // This ensures QQQ produces no direction and no entry mark, giving exactly 4 SPY marks.
    UnderlyingSnapshot pinnedQqqSnap =
        new UnderlyingSnapshot(
            new BigDecimal("537.00"),
            new BigDecimal("536.50"),
            new BigDecimal("537.50"),
            priceAt,
            pinnedCloses,
            null);

    ContractPick pinnedPick =
        new ContractPick(
            "SPY260406C00540000",
            540,
            new BigDecimal("1.08"),
            new BigDecimal("1.12"),
            new BigDecimal("1.10"),
            priceAt,
            null);

    // Create a pinned env with time-skipping on so sleeps advance the clock to their target.
    TestWorkflowEnvironment pinnedEnv =
        TestWorkflowEnvironment.newInstance(
            TestEnvironmentOptions.newBuilder().setInitialTime(initialTime).build());
    pinnedEnv.registerSearchAttribute(
        "TenantStrategy", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);

    AuditActivities pinnedAudit = Mockito.mock(AuditActivities.class);
    StrategyActivities pinnedStrategy = Mockito.mock(StrategyActivities.class);
    MarketCalendarActivities pinnedCalendar = Mockito.mock(MarketCalendarActivities.class);
    EventDayActivities pinnedEventDay = Mockito.mock(EventDayActivities.class);
    CondorDayActivities pinnedCondorDay = Mockito.mock(CondorDayActivities.class);
    BounceMarketActivity pinnedBounceMarket = Mockito.mock(BounceMarketActivity.class);
    GetOptionQuoteActivity pinnedOptionQuote = Mockito.mock(GetOptionQuoteActivity.class);
    MarketCalendarActivity pinnedTradingCalendar = Mockito.mock(MarketCalendarActivity.class);

    when(pinnedStrategy.get("staging_paper", "bounce_v1")).thenReturn(bounceConfig());
    when(pinnedCalendar.todayEt()).thenReturn(pinnedToday);
    // Entry = 15:55, so sleep-until-entry returns 1 minute; late-cutoff (15:57) returns positive.
    when(pinnedCalendar.durationUntilEodCloseEt(java.time.LocalTime.of(15, 55)))
        .thenReturn(Duration.ofMinutes(1));
    when(pinnedCalendar.durationUntilEodCloseEt(java.time.LocalTime.of(15, 57)))
        .thenReturn(Duration.ofMinutes(3));
    when(pinnedTradingCalendar.tradingDays(pinnedToday.minusDays(7), pinnedToday.plusDays(14)))
        .thenReturn(pinnedDays);
    when(pinnedEventDay.scheduledEventReason(any())).thenReturn(null);
    when(pinnedCondorDay.eventSkipReason(any(), anyBoolean())).thenReturn(null);
    when(pinnedBounceMarket.vixPrevClose()).thenReturn(new VixClose(prevTd, 18.0, null));
    when(pinnedBounceMarket.underlying(eq("SPY"), anyInt())).thenReturn(pinnedSnap);
    when(pinnedBounceMarket.underlying(eq("QQQ"), anyInt())).thenReturn(pinnedQqqSnap);
    when(pinnedBounceMarket.pickContract(eq("SPY"), eq("C"), eq(nextTd), any()))
        .thenReturn(pinnedPick);
    when(pinnedOptionQuote.getOptionQuote(any())).thenReturn(okQuote());

    Worker pinnedCore = pinnedEnv.newWorker(CORE_QUEUE);
    pinnedCore.registerWorkflowImplementationTypes(V1RulesSession.class);
    pinnedCore.registerActivitiesImplementations(
        pinnedAudit, pinnedStrategy, pinnedCalendar, pinnedEventDay, pinnedCondorDay);
    pinnedEnv
        .newWorker(MD_QUEUE)
        .registerActivitiesImplementations(pinnedBounceMarket, pinnedOptionQuote);
    pinnedEnv.newWorker(BROKER_QUEUE).registerActivitiesImplementations(pinnedTradingCalendar);
    pinnedEnv.start();

    try {
      BounceSessionWorkflow wf =
          pinnedEnv
              .getWorkflowClient()
              .newWorkflowStub(
                  BounceSessionWorkflow.class,
                  WorkflowOptions.newBuilder()
                      .setTaskQueue(CORE_QUEUE)
                      .setWorkflowId("t-staging_paper/s-bounce_v1/bounce-session/pinned")
                      .build());
      String result = wf.run(new BounceSessionWorkflowInput("staging_paper", "bounce_v1"));
      assertThat(result).isEqualTo("decided");

      ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
      verify(pinnedAudit, Mockito.atLeast(1)).log(captor.capture());
      List<AuditEvent> all = captor.getAllValues();

      // Decision rows: one per fund.
      List<AuditEvent> decisions =
          all.stream()
              .filter(e -> BounceSessionWorkflowImpl.KIND_DECISION.equals(e.getKind()))
              .collect(Collectors.toList());
      assertThat(decisions).hasSize(2);

      // SPY decision: expiry = 2026-04-06.
      AuditEvent spyDecision =
          decisions.stream()
              .filter(e -> "SPY".equals(e.getSubject().get("symbol")))
              .findFirst()
              .orElseThrow();
      assertThat(spyDecision.getSubject()).containsEntry("expiry", "2026-04-06");

      // Quote marks: 4 for SPY (entry, +2m, +4m, next_open).
      List<AuditEvent> quotes =
          all.stream()
              .filter(e -> BounceSessionWorkflowImpl.KIND_QUOTE.equals(e.getKind()))
              .collect(Collectors.toList());
      assertThat(quotes).hasSize(4);

      // Each mark's occurredAt must be at the expected ET instant. The test clock also counts real
      // elapsed time, so allow 10 s for a slow runner.
      // entry: 2026-04-02 15:55 ET = 19:55 UTC
      assertThat(quotes.get(0).getOccurredAt())
          .isBetween(
              OffsetDateTime.parse("2026-04-02T19:55:00Z"),
              OffsetDateTime.parse("2026-04-02T19:55:00Z").plusSeconds(10));
      // entry+2m: 15:57 ET = 19:57 UTC
      assertThat(quotes.get(1).getOccurredAt())
          .isBetween(
              OffsetDateTime.parse("2026-04-02T19:57:00Z"),
              OffsetDateTime.parse("2026-04-02T19:57:00Z").plusSeconds(10));
      // entry+4m: 15:59 ET = 19:59 UTC
      assertThat(quotes.get(2).getOccurredAt())
          .isBetween(
              OffsetDateTime.parse("2026-04-02T19:59:00Z"),
              OffsetDateTime.parse("2026-04-02T19:59:00Z").plusSeconds(10));
      // next_open: 2026-04-06 09:45 ET = 13:45 UTC
      assertThat(quotes.get(3).getOccurredAt())
          .isBetween(
              OffsetDateTime.parse("2026-04-06T13:45:00Z"),
              OffsetDateTime.parse("2026-04-06T13:45:00Z").plusSeconds(10));
    } finally {
      pinnedEnv.close();
    }
  }

  // --- Paper orders (PLAN-2026-12-24 Phase 3) ---

  /** Records what the session handed over instead of buying. */
  /** Takes the path of a session started before the v2 rules were deployed. */
  public static class V1RulesSession extends BounceSessionWorkflowImpl {
    @Override
    int rulesVersion() {
      return Workflow.DEFAULT_VERSION;
    }
  }

  public static class RecordingBounceEntryWorkflowImpl implements BounceEntryWorkflow {
    static final Map<String, BounceEntryWorkflowInput> STARTED =
        Collections.synchronizedMap(new LinkedHashMap<>());

    @Override
    public void run(BounceEntryWorkflowInput input) {
      STARTED.put(Workflow.getInfo().getWorkflowId(), input);
    }
  }

  private static final String SPY_ENTRY_ID = "t-staging_paper/s-bounce_v1/bounce/2026-12-23/SPY";
  private static final String QQQ_ENTRY_ID = "t-staging_paper/s-bounce_v1/bounce/2026-12-23/QQQ";

  /** SPY has a call signal and a good contract; QQQ has no signal. */
  private void spySignal(StrategyConfig config, ContractPick pick) {
    when(strategy.get("staging_paper", "bounce_v1")).thenReturn(config);
    when(bounceMarket.underlying("QQQ", BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(noSignalSnapshot());
    when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(pick);
  }

  private static StrategyConfig ordersOn() {
    return bounceConfig().withBouncePlaceOrders(true).withNextSessionExitEt("09:45");
  }

  private void assertNoEntryStarted(String reason) {
    assertThat(run()).isEqualTo("decided");
    assertThat(RecordingBounceEntryWorkflowImpl.STARTED).isEmpty();
    List<AuditEvent> skipped = auditsOfKind(BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat(skipped).hasSize(1);
    assertThat(skipped.get(0).getSubject())
        .containsEntry("symbol", "SPY")
        .containsEntry("et_date", "2026-12-23")
        .containsEntry("reason", reason);
  }

  @Test
  void ordersOff_startsNothing_andWritesTheSameRowsAsBefore() {
    spySignal(bounceConfig().withNextSessionExitEt("09:45"), goodPick());

    run();

    assertThat(RecordingBounceEntryWorkflowImpl.STARTED).isEmpty();
    assertThat(audits().stream().map(AuditEvent::getKind))
        .containsExactly(
            "BounceDecision",
            "BounceQuote",
            "BounceDecision",
            "BounceQuote",
            "BounceQuote",
            "BounceQuote");
  }

  @Test
  void ordersOn_startsOneEntryWithTheSaleAndCancelTimes() {
    spySignal(ordersOn(), goodPick());

    run();

    assertThat(RecordingBounceEntryWorkflowImpl.STARTED).containsOnlyKeys(SPY_ENTRY_ID);
    BounceEntryWorkflowInput entry = RecordingBounceEntryWorkflowImpl.STARTED.get(SPY_ENTRY_ID);
    assertThat(entry.getTenantId()).isEqualTo("staging_paper");
    assertThat(entry.getStrategyId()).isEqualTo("bounce_v1");
    assertThat(entry.getEtDate()).isEqualTo("2026-12-23");
    assertThat(entry.getSymbol()).isEqualTo("SPY");
    assertThat(entry.getRight()).isEqualTo("C");
    assertThat(entry.getOcc()).isEqualTo(goodPick().occ());
    assertThat(entry.getExpiry()).isEqualTo("2026-12-29");
    assertThat(entry.getDecisionTimeBid()).isEqualByComparingTo("1.00");
    assertThat(entry.getDecisionTimeAsk()).isEqualByComparingTo("1.20");
    assertThat(entry.getSizeMultiplier()).isEqualByComparingTo("1.0");
    assertThat(entry.getScheduledExitAt()).isEqualTo("2026-12-24T14:45:00Z");
    assertThat(entry.getCancelAt()).isEqualTo("2026-12-23T20:59:00Z");
    assertThat(entry.getBrokerTarget()).isEqualTo("alpaca-paper");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE)).hasSize(4);
    assertThat(auditsOfKind(BounceEntryWorkflowImpl.KIND_SKIPPED)).isEmpty();
  }

  @Test
  void ordersOn_bothFundsSignal_startsBoth() {
    when(strategy.get("staging_paper", "bounce_v1")).thenReturn(ordersOn());
    when(bounceMarket.pickContract(anyString(), anyString(), any(), any())).thenReturn(goodPick());

    run();

    assertThat(RecordingBounceEntryWorkflowImpl.STARTED)
        .containsOnlyKeys(SPY_ENTRY_ID, QQQ_ENTRY_ID);
  }

  @Test
  void ordersOn_highVix_passesHalfSize() {
    spySignal(ordersOn(), goodPick());
    when(bounceMarket.vixPrevClose()).thenReturn(new VixClose(PREV_TRADING_DAY, 25.0, null));

    run();

    assertThat(RecordingBounceEntryWorkflowImpl.STARTED.get(SPY_ENTRY_ID).getSizeMultiplier())
        .isEqualByComparingTo("0.5");
  }

  @Test
  void ordersOn_noSaleTimeSet_buysNothing() {
    spySignal(bounceConfig().withBouncePlaceOrders(true), goodPick());
    assertNoEntryStarted("no_exit_time_configured");
  }

  @Test
  void ordersOn_noContract_buysNothing() {
    spySignal(ordersOn(), noChain());
    assertNoEntryStarted("no_chain");
  }

  @Test
  void ordersOn_staleQuote_buysNothing() {
    ContractPick good = goodPick();
    spySignal(
        ordersOn(),
        new ContractPick(
            good.occ(),
            good.strike(),
            good.bid(),
            good.ask(),
            good.mid(),
            good.quoteAt(),
            "stale_quote"));
    assertNoEntryStarted("stale_quote");
  }

  @Test
  void ordersOn_entryAlreadyRanToday_isNotStartedAgain_andMarksContinue() {
    spySignal(ordersOn(), goodPick());
    env.getWorkflowClient()
        .newWorkflowStub(
            BounceEntryWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(CORE_QUEUE)
                .setWorkflowId(SPY_ENTRY_ID)
                .build())
        .run(new BounceEntryWorkflowInput());
    RecordingBounceEntryWorkflowImpl.STARTED.clear();

    assertNoEntryStarted("already_started_today");
    assertThat(auditsOfKind(BounceSessionWorkflowImpl.KIND_QUOTE)).hasSize(4);
  }
}
