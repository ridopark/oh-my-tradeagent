package com.ohmytradeagent.orchestrator.workflows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
import com.ohmytradeagent.orchestrator.domain.BounceRules;
import com.ohmytradeagent.orchestrator.workflows.BounceSessionWorkflowImplTest.RecordingBounceEntryWorkflowImpl;
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.worker.Worker;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/** The nine-symbol v2 rules through a whole session, as every new session runs them. */
class BounceSessionV2RulesTest {

  private static final String CORE_QUEUE = "orchestrator-core";
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 23);
  private static final LocalDate PREV = LocalDate.of(2026, 12, 22);
  private static final LocalDate FUND_EXPIRY = LocalDate.of(2026, 12, 28);
  // QQQ's expiry is 5 days out; the closest weekly at least 3 days out is Thu 12-31 (8 days).
  private static final LocalDate STOCK_EXPIRY = LocalDate.of(2026, 12, 31);
  private static final OffsetDateTime AT_ENTRY =
      OffsetDateTime.of(2026, 12, 23, 20, 55, 0, 0, ZoneOffset.UTC);

  private TestWorkflowEnvironment env;
  private final AuditActivities audit = Mockito.mock(AuditActivities.class);
  private final StrategyActivities strategy = Mockito.mock(StrategyActivities.class);
  private final MarketCalendarActivities calendar = Mockito.mock(MarketCalendarActivities.class);
  private final EventDayActivities eventDay = Mockito.mock(EventDayActivities.class);
  private final CondorDayActivities condorDay = Mockito.mock(CondorDayActivities.class);
  private final BounceMarketActivity market = Mockito.mock(BounceMarketActivity.class);
  private final GetOptionQuoteActivity optionQuote = Mockito.mock(GetOptionQuoteActivity.class);
  private final MarketCalendarActivity days = Mockito.mock(MarketCalendarActivity.class);

  @BeforeEach
  void setUp() {
    env = TestWorkflowEnvironment.newInstance();
    env.registerSearchAttribute("TenantStrategy", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);
    when(strategy.get("staging_paper", "bounce_v1"))
        .thenReturn(
            BounceSessionWorkflowImplTest.bounceConfig()
                .withBouncePlaceOrders(true)
                .withNextSessionExitEt("09:45"));
    when(calendar.todayEt()).thenReturn(TODAY);
    when(calendar.durationUntilEodCloseEt(any())).thenReturn(Duration.ofMinutes(5));
    when(days.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
        .thenReturn(
            List.of(
                PREV,
                TODAY,
                LocalDate.of(2026, 12, 24),
                FUND_EXPIRY,
                LocalDate.of(2026, 12, 29),
                LocalDate.of(2026, 12, 30),
                STOCK_EXPIRY,
                LocalDate.of(2027, 1, 4)));
    lenient().when(eventDay.scheduledEventReason(any())).thenReturn(null);
    lenient().when(condorDay.eventSkipReason(any(), anyBoolean())).thenReturn(null);
    earnings(Map.of());
    vix(15.0);
    for (String symbol : BounceRules.SYMBOLS) {
      snapshot(symbol, quiet(1.0));
    }
    lenient()
        .when(market.pickContract(anyString(), anyString(), any(), any()))
        .thenAnswer(i -> pick(i.getArgument(0) + "261231C00250000", null));
    OptionQuoteResult quote = new OptionQuoteResult();
    quote.setStatus(OptionQuoteResult.Status.OK);
    lenient().when(optionQuote.getOptionQuote(any())).thenReturn(quote);

    Worker core = env.newWorker(CORE_QUEUE);
    core.registerWorkflowImplementationTypes(
        BounceSessionWorkflowImpl.class, RecordingBounceEntryWorkflowImpl.class);
    RecordingBounceEntryWorkflowImpl.STARTED.clear();
    core.registerActivitiesImplementations(audit, strategy, calendar, eventDay, condorDay);
    env.newWorker(WatchlistTriggerWorkflowImpl.MARKET_DATA_TASK_QUEUE)
        .registerActivitiesImplementations(market, optionQuote);
    env.newWorker("broker-alpaca-paper").registerActivitiesImplementations(days);
    env.start();
  }

  @AfterEach
  void tearDown() {
    env.close();
  }

  // --- helpers ---

  /** 120 closes ending yesterday at 100, alternating around it by {@code size} percent. */
  private static List<DailyClose> closes(double size) {
    List<DailyClose> out = new ArrayList<>();
    for (int i = 119; i >= 0; i--) {
      out.add(new DailyClose(PREV.minusDays(i), i % 2 == 0 ? 100.0 : 100.0 * (1 + size / 100)));
    }
    return out;
  }

  private static UnderlyingSnapshot at(String price, List<DailyClose> closes) {
    BigDecimal p = new BigDecimal(price);
    return new UnderlyingSnapshot(p, p, p, AT_ENTRY, closes, null);
  }

  /** Unchanged on the day: no signal. */
  private static UnderlyingSnapshot quiet(double size) {
    return at("100.00", closes(size));
  }

  /** Up 0.20 % and below the average (about 100.45 for size 1). */
  private static UnderlyingSnapshot call(double size) {
    return at("100.20", closes(size));
  }

  /** Down 0.30 % and above the average, which the falling zigzag puts near 99.1. */
  private static UnderlyingSnapshot put() {
    return at("99.70", closes(-2.0));
  }

  /** The same data whichever way it is read: closes ahead plus price, or both at the entry. */
  private void snapshot(String symbol, UnderlyingSnapshot s) {
    lenient()
        .when(market.dailyCloses(symbol, BounceSessionWorkflowImpl.CLOSES))
        .thenReturn(s.closes());
    lenient().when(market.underlying(symbol, BounceSessionWorkflowImpl.CLOSES)).thenReturn(s);
    lenient()
        .when(market.underlying(symbol, 0))
        .thenReturn(
            new UnderlyingSnapshot(
                s.price(), s.bid(), s.ask(), s.priceAt(), List.of(), s.reason()));
  }

  /** Every read of this symbol fails. */
  private void down(String symbol) {
    lenient()
        .when(market.dailyCloses(eq(symbol), anyInt()))
        .thenThrow(new RuntimeException("down"));
    lenient().when(market.underlying(eq(symbol), anyInt())).thenThrow(new RuntimeException("down"));
  }

  private void vix(double close) {
    lenient().when(market.vixPrevClose()).thenReturn(new VixClose(PREV, close, null));
  }

  /** Every stock clear except the given ones. */
  private void earnings(Map<String, String> except) {
    Map<String, String> m = new HashMap<>();
    BounceRules.STOCKS.forEach(s -> m.put(s, EventDayActivities.EARNINGS_CLEAR));
    m.putAll(except);
    lenient().when(eventDay.earningsSkipReasons(any(), any())).thenReturn(m);
  }

  private static ContractPick pick(String occ, String reason) {
    return new ContractPick(
        occ,
        250,
        new BigDecimal("1.00"),
        new BigDecimal("1.20"),
        new BigDecimal("1.10"),
        AT_ENTRY,
        reason);
  }

  private void run() {
    assertThat(runForResult()).isEqualTo("decided");
  }

  private String runForResult() {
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

  private List<Map<String, Object>> rows(String kind) {
    ArgumentCaptor<AuditEvent> c = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, Mockito.atLeast(0)).log(c.capture());
    return c.getAllValues().stream()
        .filter(e -> kind.equals(e.getKind()))
        .map(AuditEvent::getSubject)
        .toList();
  }

  private Map<String, Object> decision(String symbol) {
    return rows(BounceSessionWorkflowImpl.KIND_DECISION).stream()
        .filter(r -> symbol.equals(r.get("symbol")))
        .findFirst()
        .orElseThrow();
  }

  private static BounceEntryWorkflowInput started(String symbol) {
    return RecordingBounceEntryWorkflowImpl.STARTED.get(
        "t-staging_paper/s-bounce_v1/bounce/2026-12-23/" + symbol);
  }

  private void assertGated(String symbol, String signal, String reason) {
    assertThat(decision(symbol))
        .containsEntry("decision", null)
        .containsEntry("rule_signal", signal)
        .containsEntry("reason", reason);
    verify(market, never()).pickContract(eq(symbol), anyString(), any(), any());
    assertThat(started(symbol)).isNull();
  }

  // --- sessions started before a deploy ---

  private static final String V2_FIXTURE = "temporal/replay/bounce-session-v2-history.json";

  /**
   * A v2 session recorded before the closes were read ahead of the entry minute replays unchanged:
   * nine closes+price reads at the entry, two signals, two entries.
   */
  @Test
  void sessionRecordedBeforeThePrefetchReplaysClean() throws Exception {
    WorkflowReplayer.replayWorkflowExecutionFromResource(
        V2_FIXTURE, BounceSessionWorkflowImpl.class);
  }

  /** One-shot generator; only meaningful on code without the change it guards. */
  @Test
  @EnabledIfSystemProperty(named = "generate.bounce.v2.fixture", matches = "true")
  void regenerateV2Fixture() throws Exception {
    snapshot("SPY", call(1.0));
    snapshot("AAPL", call(2.0));
    run();
    assertThat(RecordingBounceEntryWorkflowImpl.STARTED).hasSize(2);
    Files.writeString(
        Path.of("src/test/resources", V2_FIXTURE),
        env.getWorkflowClient()
            .fetchHistory("t-staging_paper/s-bounce_v1/bounce-session/x")
            .toJson(true));
  }

  // --- nine symbols ---

  @Test
  void nineSymbolsAreReadInParallel_andEachGetsOneRowInOrder() {
    CountDownLatch allStarted = new CountDownLatch(9);
    when(market.underlying(anyString(), anyInt()))
        .thenAnswer(
            i -> {
              allStarted.countDown();
              // Serial reads would never bring the ninth one here.
              if (!allStarted.await(8, TimeUnit.SECONDS)) {
                throw new IllegalStateException("reads are not parallel");
              }
              return quiet(1.0);
            });

    run();

    verify(market, times(9)).underlying(anyString(), anyInt());
    List<Map<String, Object>> rows = rows(BounceSessionWorkflowImpl.KIND_DECISION);
    assertThat(rows.stream().map(r -> r.get("symbol")).toList())
        .isEqualTo((Object) BounceRules.SYMBOLS);
    assertThat(rows)
        .allSatisfy(
            r ->
                assertThat(r)
                    .containsEntry("decision", null)
                    .containsEntry("rule_signal", null)
                    .containsEntry("reason", null)
                    .containsEntry("rules_version", 2));
    assertThat(RecordingBounceEntryWorkflowImpl.STARTED).isEmpty();
  }

  @Test
  void aFailedOrUnusableSymbolDoesNotStopTheOthers() {
    down("MSFT");
    snapshot("NVDA", new UnderlyingSnapshot(null, null, null, AT_ENTRY, closes(1.0), null));
    snapshot("AMZN", at("100.20", List.of()));
    snapshot("AAPL", call(2.0));

    run();

    assertThat(rows(BounceSessionWorkflowImpl.KIND_DECISION)).hasSize(9);
    assertThat(decision("MSFT")).containsEntry("reason", "activity_failed");
    assertThat(decision("NVDA")).containsEntry("reason", "no_price");
    assertThat(decision("AMZN")).containsEntry("reason", "no_closes");
    assertThat(started("AAPL")).isNotNull();
  }

  // --- closes read ahead of the entry minute ---

  @Test
  void closesAreReadAhead_soTheEntryReadsOnlyPrices() {
    snapshot("SPY", call(1.0));

    run();

    verify(market, times(9)).dailyCloses(anyString(), eq(BounceSessionWorkflowImpl.CLOSES));
    verify(market, times(9)).underlying(anyString(), eq(0));
    verify(market, never()).underlying(anyString(), eq(BounceSessionWorkflowImpl.CLOSES));
    org.mockito.InOrder order = Mockito.inOrder(market);
    order.verify(market, times(9)).dailyCloses(anyString(), anyInt());
    order.verify(market, times(9)).underlying(anyString(), anyInt());
    assertThat(started("SPY")).isNotNull();
    assertThat(decision("SPY")).containsEntry("closes_used", 120);
  }

  @Test
  void aSymbolWithoutUsableClosesAhead_isReadInFullAtTheEntry() {
    snapshot("SPY", call(1.0));
    snapshot("QQQ", call(1.0));
    snapshot("AAPL", call(2.0));
    when(market.dailyCloses(eq("SPY"), anyInt())).thenThrow(new RuntimeException("down"));
    when(market.dailyCloses(eq("QQQ"), anyInt())).thenReturn(List.of());
    // Ends a day early: yesterday's bar was not there yet.
    when(market.dailyCloses(eq("AAPL"), anyInt())).thenReturn(closes(2.0).subList(0, 119));

    run();

    for (String s : List.of("SPY", "QQQ", "AAPL")) {
      verify(market).underlying(s, BounceSessionWorkflowImpl.CLOSES);
      assertThat(started(s)).as(s).isNotNull();
    }
    verify(market).underlying("MSFT", 0);
  }

  @Test
  void switchedOffBetweenTheEarlyStartAndTheEntry_buysNothing() {
    StrategyConfig on =
        BounceSessionWorkflowImplTest.bounceConfig()
            .withBouncePlaceOrders(true)
            .withNextSessionExitEt("09:45");
    StrategyConfig off = BounceSessionWorkflowImplTest.bounceConfig().withEnabled(false);
    when(strategy.get("staging_paper", "bounce_v1")).thenReturn(on, off);
    snapshot("SPY", call(1.0));

    assertThat(runForResult()).isEqualTo("skip:strategy_disabled");

    assertThat(RecordingBounceEntryWorkflowImpl.STARTED).isEmpty();
    verify(market, never()).underlying(anyString(), anyInt());
  }

  // --- targets, expiries, children ---

  @Test
  void fundsAndStocksGetTheirOwnTargetAndExpiry() {
    snapshot("SPY", call(1.0));
    snapshot("AAPL", call(2.0)); // moves about twice as much as SPY

    run();

    ArgumentCaptor<BigDecimal> target = ArgumentCaptor.forClass(BigDecimal.class);
    verify(market).pickContract(eq("SPY"), eq("C"), eq(FUND_EXPIRY), target.capture());
    assertThat(target.getValue()).isEqualByComparingTo("0.2004"); // 100.20 × 0.2 %

    double ratio = ((Number) decision("AAPL").get("ratio")).doubleValue();
    assertThat(ratio).isBetween(1.95, 2.05);
    verify(market).pickContract(eq("AAPL"), eq("C"), eq(STOCK_EXPIRY), target.capture());
    assertThat(target.getValue().doubleValue())
        .isCloseTo(100.20 * 0.002 * ratio, org.assertj.core.data.Offset.offset(0.0001));

    assertThat(started("SPY").getExpiry()).isEqualTo("2026-12-28");
    assertThat(started("AAPL").getExpiry()).isEqualTo("2026-12-31");
    assertThat(started("AAPL").getOcc()).isEqualTo("AAPL261231C00250000");
    assertThat(started("AAPL").getScheduledExitAt()).isEqualTo("2026-12-24T14:45:00Z");
    assertThat(decision("AAPL"))
        .containsEntry("expiry", "2026-12-31")
        .containsEntry("max_contracts", 25);
    // Four marks for each of the two symbols.
    assertThat(rows(BounceSessionWorkflowImpl.KIND_QUOTE)).hasSize(8);
  }

  @Test
  void onePickFailing_stillStartsTheOthers_andIsRecorded() {
    snapshot("SPY", call(1.0));
    snapshot("QQQ", call(1.0));
    when(market.pickContract(eq("SPY"), anyString(), any(), any()))
        .thenThrow(new RuntimeException("down"));

    run();

    assertThat(started("SPY")).isNull();
    assertThat(started("QQQ")).isNotNull();
    assertThat(rows(BounceEntryWorkflowImpl.KIND_SKIPPED))
        .singleElement()
        .satisfies(
            r ->
                assertThat(r)
                    .containsEntry("symbol", "SPY")
                    .containsEntry("reason", "activity_failed"));
  }

  @Test
  void ordersOff_recordsButStartsNothing() {
    when(strategy.get("staging_paper", "bounce_v1"))
        .thenReturn(BounceSessionWorkflowImplTest.bounceConfig());
    snapshot("SPY", call(1.0));

    run();

    assertThat(RecordingBounceEntryWorkflowImpl.STARTED).isEmpty();
    assertThat(rows(BounceEntryWorkflowImpl.KIND_SKIPPED)).isEmpty();
    assertThat(rows(BounceSessionWorkflowImpl.KIND_QUOTE)).hasSize(4);
  }

  // --- VIX ---

  @Test
  void vixBelow13_halvesCalls() {
    vix(12.99);
    snapshot("SPY", call(1.0));

    run();

    assertThat(started("SPY").getSizeMultiplier()).isEqualByComparingTo("0.5");
    assertThat(started("SPY").getSizeReason()).isEqualTo("vix_below_13");
  }

  @Test
  void vixAbove19_skipsPuts_andLeavesCallsFull() {
    vix(19.5);
    snapshot("SPY", put());
    snapshot("QQQ", call(1.0));

    run();

    assertGated("SPY", "P", "vix_above_19");
    assertThat(started("QQQ").getSizeMultiplier()).isEqualByComparingTo("1");
    assertThat(started("QQQ").getSizeReason()).isNull();
  }

  @Test
  void vixAt19_buysThePut() {
    vix(19.0);
    snapshot("SPY", put());

    run();

    assertThat(started("SPY").getRight()).isEqualTo("P");
  }

  @Test
  void missingVix_skipsPuts_andHalvesCalls() {
    when(market.vixPrevClose()).thenReturn(new VixClose(null, 0, "vix_unavailable"));
    snapshot("SPY", put());
    snapshot("QQQ", call(1.0));

    run();

    assertGated("SPY", "P", "vix_missing");
    assertThat(started("QQQ").getSizeReason()).isEqualTo("vix_missing");
  }

  // --- earnings ---

  @Test
  void earningsGate_skipsEachUncoveredStock_andKeyMissingFromTheAnswerIsNotClear() {
    Map<String, String> m = new HashMap<>();
    m.put("AAPL", "earnings_tonight");
    m.put("NVDA", "earnings_calendar_expired");
    m.put("TSLA", null);
    m.put("META", EventDayActivities.EARNINGS_CLEAR);
    when(eventDay.earningsSkipReasons(any(), any())).thenReturn(m); // MSFT has no key
    for (String s : List.of("AAPL", "NVDA", "TSLA", "META", "MSFT")) {
      snapshot(s, call(2.0));
    }

    run();

    assertGated("AAPL", "C", "earnings_tonight");
    assertGated("NVDA", "C", "earnings_calendar_expired");
    assertGated("TSLA", "C", "earnings_unknown");
    assertGated("MSFT", "C", "earnings_unknown");
    assertThat(started("META")).isNotNull();
  }

  @Test
  void unreadableEarningsList_skipsStocksButNotFunds() {
    when(eventDay.earningsSkipReasons(any(), any())).thenThrow(new RuntimeException("bad file"));
    snapshot("AAPL", call(2.0));
    snapshot("SPY", call(1.0));

    run();

    assertGated("AAPL", "C", "earnings_list_unreadable");
    assertThat(started("SPY")).isNotNull();
  }

  // --- ratio ---

  @Test
  void noSpyCloses_meansNoRatio_andNoStockTrade() {
    down("SPY");
    snapshot("TSLA", call(2.0));

    run();

    assertGated("TSLA", "C", "no_ratio");
  }

  @Test
  void alignedRatio_needsTheSameLast61Days_butNotTheSameLength() {
    List<DailyClose> spy = closes(1.0);
    List<DailyClose> stock = closes(2.0);
    Double full = BounceSessionWorkflowImpl.alignedRatio(stock, spy);
    assertThat(full).isNotNull();
    assertThat(BounceSessionWorkflowImpl.alignedRatio(stock.subList(30, 120), spy)).isEqualTo(full);

    List<DailyClose> oneDayOff = new ArrayList<>(stock);
    DailyClose mid = stock.get(90);
    oneDayOff.set(90, new DailyClose(mid.date().minusYears(1), mid.close()));
    assertThat(BounceSessionWorkflowImpl.alignedRatio(oneDayOff, spy)).isNull();
    assertThat(BounceSessionWorkflowImpl.alignedRatio(stock.subList(60, 120), spy)).isNull();
    assertThat(BounceSessionWorkflowImpl.alignedRatio(stock, null)).isNull();
  }
}
