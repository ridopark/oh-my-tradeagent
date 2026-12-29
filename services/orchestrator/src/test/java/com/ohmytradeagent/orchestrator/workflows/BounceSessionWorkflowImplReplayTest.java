package com.ohmytradeagent.orchestrator.workflows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.OptionQuoteResult;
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
import io.temporal.common.WorkflowExecutionHistory;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.testing.WorkflowReplayer;
import io.temporal.worker.Worker;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.Mockito;

/**
 * Replay-determinism coverage for {@link BounceSessionWorkflowImpl}. Two fixtures are tested: a
 * Phase 1 (record-only) session recorded before any order-placement code was added, and a Phase 3
 * (v1 orders-on) session recorded with {@code bounce_place_orders=true} and a good SPY signal. Any
 * new command introduced without a {@code Workflow.getVersion} guard will be detected here.
 */
class BounceSessionWorkflowImplReplayTest {

  private static final String CORE_QUEUE = "orchestrator-core";
  private static final String BROKER_QUEUE = "broker-alpaca-paper";
  private static final String MD_QUEUE = WatchlistTriggerWorkflowImpl.MARKET_DATA_TASK_QUEUE;

  private static final String PRE_ORDERS_FIXTURE_RESOURCE =
      "temporal/replay/bounce-session-pre-orders-history.json";
  private static final Path PRE_ORDERS_FIXTURE_SOURCE_PATH =
      Path.of("src/test/resources/temporal/replay/bounce-session-pre-orders-history.json");
  private static final String PRE_ORDERS_WORKFLOW_ID =
      "t-staging_paper/s-bounce_v1/bounce-session/pre-orders";

  private static final String V1_ORDERS_FIXTURE_RESOURCE =
      "temporal/replay/bounce-session-v1-orders-history.json";
  private static final Path V1_ORDERS_FIXTURE_SOURCE_PATH =
      Path.of("src/test/resources/temporal/replay/bounce-session-v1-orders-history.json");
  private static final String V1_ORDERS_WORKFLOW_ID =
      "t-staging_paper/s-bounce_v1/bounce-session/v1-orders";

  // Base64 of JSON-string "bounce-orders-v1" as recorded by Temporal's Version marker.
  private static final String BOUNCE_ORDERS_V1_MARKER_B64 = "ImJvdW5jZS1vcmRlcnMtdjEi";

  private static final LocalDate TODAY = LocalDate.of(2026, 12, 23);
  private static final LocalDate PREV_TRADING_DAY = LocalDate.of(2026, 12, 22);

  /**
   * A Phase 1 (record-only) session history replays under the Phase 3 impl unchanged. The {@code
   * bounce-orders-v1} marker will be absent from the recorded {@code strategy.get} result, so the
   * orders block stays off and no {@code StartChildWorkflowExecution} command appears.
   *
   * <p><b>Teeth verified:</b> removing the null-config guard and version-marker check from the
   * session makes this test fail with a non-determinism error (an unrecorded child-start command).
   */
  @Test
  void bounceSessionPreOrdersHistoryReplaysClean() throws Exception {
    assertThat(getClass().getClassLoader().getResource(PRE_ORDERS_FIXTURE_RESOURCE))
        .as(
            "Missing fixture resource %s. Run with -Dgenerate.legacy.fixture=true to regenerate.",
            PRE_ORDERS_FIXTURE_RESOURCE)
        .isNotNull();

    WorkflowReplayer.replayWorkflowExecutionFromResource(
        PRE_ORDERS_FIXTURE_RESOURCE, BounceSessionWorkflowImpl.class);
  }

  /** One-shot generator for {@link #bounceSessionPreOrdersHistoryReplaysClean}. */
  @Test
  @EnabledIfSystemProperty(named = "generate.legacy.fixture", matches = "true")
  void regenerateBounceSessionPreOrdersFixture() throws Exception {
    TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
    env.registerSearchAttribute("TenantStrategy", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);
    String json;
    try {
      AuditActivities audit = Mockito.mock(AuditActivities.class);
      StrategyActivities strategy = Mockito.mock(StrategyActivities.class);
      MarketCalendarActivities calendar = Mockito.mock(MarketCalendarActivities.class);
      EventDayActivities eventDay = Mockito.mock(EventDayActivities.class);
      CondorDayActivities condorDay = Mockito.mock(CondorDayActivities.class);
      BounceMarketActivity bounceMarket = Mockito.mock(BounceMarketActivity.class);
      GetOptionQuoteActivity optionQuote = Mockito.mock(GetOptionQuoteActivity.class);
      MarketCalendarActivity tradingCalendar = Mockito.mock(MarketCalendarActivity.class);

      // Phase 1 config: no bounce_place_orders field present.
      when(strategy.get("staging_paper", "bounce_v1"))
          .thenReturn(BounceSessionWorkflowImplTest.bounceConfig());
      when(calendar.todayEt()).thenReturn(TODAY);
      lenient().when(calendar.durationUntilEodCloseEt(any())).thenReturn(Duration.ofMinutes(5));
      lenient().when(eventDay.scheduledEventReason(any())).thenReturn(null);
      lenient().when(condorDay.eventSkipReason(any(), anyBoolean())).thenReturn(null);
      lenient()
          .when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
          .thenReturn(
              List.of(
                  PREV_TRADING_DAY, TODAY, LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 29)));
      lenient()
          .when(bounceMarket.vixPrevClose())
          .thenReturn(new VixClose(PREV_TRADING_DAY, 15.0, null));
      lenient().when(bounceMarket.underlying(anyString(), anyInt())).thenReturn(noSignalSnapshot());
      // SPY produces a call signal (spySnapshot), QQQ produces no signal (qqqSnapshot).
      when(bounceMarket.underlying(eq("SPY"), anyInt())).thenReturn(spySnapshot());
      when(bounceMarket.underlying(eq("QQQ"), anyInt())).thenReturn(qqqSnapshot());
      // SPY gets a good pick (occ present) → 4 marks follow.
      when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(goodPick());
      lenient()
          .when(bounceMarket.pickContract(eq("QQQ"), anyString(), any(), any()))
          .thenReturn(noChain());
      lenient().when(optionQuote.getOptionQuote(any())).thenReturn(okQuote());

      Worker core = env.newWorker(CORE_QUEUE);
      core.registerWorkflowImplementationTypes(BounceSessionWorkflowImpl.class);
      core.registerActivitiesImplementations(audit, strategy, calendar, eventDay, condorDay);
      env.newWorker(MD_QUEUE).registerActivitiesImplementations(bounceMarket, optionQuote);
      env.newWorker(BROKER_QUEUE).registerActivitiesImplementations(tradingCalendar);
      env.start();

      BounceSessionWorkflow wf =
          env.getWorkflowClient()
              .newWorkflowStub(
                  BounceSessionWorkflow.class,
                  WorkflowOptions.newBuilder()
                      .setTaskQueue(CORE_QUEUE)
                      .setWorkflowId(PRE_ORDERS_WORKFLOW_ID)
                      .build());
      String result = wf.run(new BounceSessionWorkflowInput("staging_paper", "bounce_v1"));
      assertThat(result).isEqualTo("decided");

      json = env.getWorkflowClient().fetchHistory(PRE_ORDERS_WORKFLOW_ID).toJson(true);
    } finally {
      env.close();
    }

    // Sanity checks: the fixture must be non-empty, completed, and contain the bounce audit rows.
    var events = WorkflowExecutionHistory.fromJson(json).getEvents();
    assertThat(events).isNotEmpty();
    // The fixture must end with WorkflowExecutionCompleted.
    var lastEvent = events.get(events.size() - 1);
    assertThat(lastEvent.getEventType().name())
        .isEqualTo("EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED");
    // Count ActivityTaskScheduled events whose decoded input payload contains 'BounceDecision' or
    // 'BounceQuote': must have at least 1 BounceDecision and 4 BounceQuote.
    long bounceDecisionCount =
        events.stream()
            .filter(
                e ->
                    e.getEventType().name().equals("EVENT_TYPE_ACTIVITY_TASK_SCHEDULED")
                        && e.hasActivityTaskScheduledEventAttributes())
            .filter(
                e ->
                    e
                        .getActivityTaskScheduledEventAttributes()
                        .getInput()
                        .getPayloadsList()
                        .stream()
                        .anyMatch(p -> p.getData().toStringUtf8().contains("BounceDecision")))
            .count();
    long bounceQuoteCount =
        events.stream()
            .filter(
                e ->
                    e.getEventType().name().equals("EVENT_TYPE_ACTIVITY_TASK_SCHEDULED")
                        && e.hasActivityTaskScheduledEventAttributes())
            .filter(
                e ->
                    e
                        .getActivityTaskScheduledEventAttributes()
                        .getInput()
                        .getPayloadsList()
                        .stream()
                        .anyMatch(p -> p.getData().toStringUtf8().contains("BounceQuote")))
            .count();
    assertThat(bounceDecisionCount)
        .as("BounceDecision audit rows in fixture")
        .isGreaterThanOrEqualTo(1);
    assertThat(bounceQuoteCount)
        .as("BounceQuote audit rows in fixture (entry + 2m + 4m + next_open)")
        .isEqualTo(4);
    // The fixture must NOT contain any orders-on marker.
    assertThat(json).doesNotContain("bounce-orders-v1");

    Files.createDirectories(PRE_ORDERS_FIXTURE_SOURCE_PATH.getParent());
    Files.writeString(PRE_ORDERS_FIXTURE_SOURCE_PATH, json, StandardCharsets.UTF_8);
  }

  /**
   * A Phase 3 (v1 orders-on) session history replays under the current impl unchanged. The {@code
   * bounce-orders-v1} marker is present in the recorded history (version 1), so the orders block
   * ran — but future v2 commands (nine reads, parallel scheduling, earnings call) must not appear.
   *
   * <p><b>Teeth verified:</b> replacing the marker read with a constant will cause the replay of
   * the pre-orders fixture to fail (a child-start command appears where none was recorded); on this
   * fixture it would cause a non-determinism error from the v2 path reading too many symbols.
   */
  @Test
  void bounceSessionV1OrdersHistoryReplaysClean() throws Exception {
    assertThat(getClass().getClassLoader().getResource(V1_ORDERS_FIXTURE_RESOURCE))
        .as(
            "Missing fixture resource %s. Run with -Dgenerate.legacy.fixture=true to regenerate.",
            V1_ORDERS_FIXTURE_RESOURCE)
        .isNotNull();

    WorkflowReplayer.replayWorkflowExecutionFromResource(
        V1_ORDERS_FIXTURE_RESOURCE, BounceSessionWorkflowImpl.class);
  }

  /** One-shot generator for {@link #bounceSessionV1OrdersHistoryReplaysClean}. */
  @Test
  @EnabledIfSystemProperty(named = "generate.legacy.fixture", matches = "true")
  void regenerateBounceSessionV1OrdersFixture() throws Exception {
    TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance();
    env.registerSearchAttribute("TenantStrategy", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);
    String json;
    try {
      AuditActivities audit = Mockito.mock(AuditActivities.class);
      StrategyActivities strategy = Mockito.mock(StrategyActivities.class);
      MarketCalendarActivities calendar = Mockito.mock(MarketCalendarActivities.class);
      EventDayActivities eventDay = Mockito.mock(EventDayActivities.class);
      CondorDayActivities condorDay = Mockito.mock(CondorDayActivities.class);
      BounceMarketActivity bounceMarket = Mockito.mock(BounceMarketActivity.class);
      GetOptionQuoteActivity optionQuote = Mockito.mock(GetOptionQuoteActivity.class);
      MarketCalendarActivity tradingCalendar = Mockito.mock(MarketCalendarActivity.class);

      // v1 orders-on config: bounce_place_orders=true, next_session_exit_et="09:45".
      when(strategy.get("staging_paper", "bounce_v1"))
          .thenReturn(
              BounceSessionWorkflowImplTest.bounceConfig()
                  .withBouncePlaceOrders(true)
                  .withNextSessionExitEt("09:45"));
      when(calendar.todayEt()).thenReturn(TODAY);
      lenient().when(calendar.durationUntilEodCloseEt(any())).thenReturn(Duration.ofMinutes(5));
      lenient().when(eventDay.scheduledEventReason(any())).thenReturn(null);
      lenient().when(condorDay.eventSkipReason(any(), anyBoolean())).thenReturn(null);
      lenient()
          .when(tradingCalendar.tradingDays(TODAY.minusDays(7), TODAY.plusDays(14)))
          .thenReturn(
              List.of(
                  PREV_TRADING_DAY, TODAY, LocalDate.of(2026, 12, 24), LocalDate.of(2026, 12, 29)));
      lenient()
          .when(bounceMarket.vixPrevClose())
          .thenReturn(new VixClose(PREV_TRADING_DAY, 15.0, null));
      lenient().when(bounceMarket.underlying(anyString(), anyInt())).thenReturn(noSignalSnapshot());
      // SPY produces a call signal (spySnapshot), QQQ produces no signal (noSignalSnapshot).
      when(bounceMarket.underlying(eq("SPY"), anyInt())).thenReturn(spySnapshot());
      // SPY gets a good pick (occ present) → child entry starts; 4 marks follow.
      when(bounceMarket.pickContract(eq("SPY"), eq("C"), any(), any())).thenReturn(goodPick());
      lenient().when(optionQuote.getOptionQuote(any())).thenReturn(okQuote());

      Worker core = env.newWorker(CORE_QUEUE);
      core.registerWorkflowImplementationTypes(
          BounceSessionWorkflowImpl.class,
          BounceSessionWorkflowImplTest.RecordingBounceEntryWorkflowImpl.class);
      BounceSessionWorkflowImplTest.RecordingBounceEntryWorkflowImpl.STARTED.clear();
      core.registerActivitiesImplementations(audit, strategy, calendar, eventDay, condorDay);
      env.newWorker(MD_QUEUE).registerActivitiesImplementations(bounceMarket, optionQuote);
      env.newWorker(BROKER_QUEUE).registerActivitiesImplementations(tradingCalendar);
      env.start();

      BounceSessionWorkflow wf =
          env.getWorkflowClient()
              .newWorkflowStub(
                  BounceSessionWorkflow.class,
                  WorkflowOptions.newBuilder()
                      .setTaskQueue(CORE_QUEUE)
                      .setWorkflowId(V1_ORDERS_WORKFLOW_ID)
                      .build());
      String result = wf.run(new BounceSessionWorkflowInput("staging_paper", "bounce_v1"));
      assertThat(result).isEqualTo("decided");

      json = env.getWorkflowClient().fetchHistory(V1_ORDERS_WORKFLOW_ID).toJson(true);
    } finally {
      env.close();
    }

    var events = WorkflowExecutionHistory.fromJson(json).getEvents();
    assertThat(events).isNotEmpty();
    // The fixture must end with WorkflowExecutionCompleted.
    var lastEvent = events.get(events.size() - 1);
    assertThat(lastEvent.getEventType().name())
        .isEqualTo("EVENT_TYPE_WORKFLOW_EXECUTION_COMPLETED");
    // Must contain the bounce-orders-v1 version marker (base64 of JSON-string "bounce-orders-v1").
    assertThat(json).as("bounce-orders-v1 marker").contains(BOUNCE_ORDERS_V1_MARKER_B64);
    // Must have exactly one StartChildWorkflowExecutionInitiated event (SPY entry only).
    long childStartCount =
        events.stream()
            .filter(
                e ->
                    e.getEventType()
                        .name()
                        .equals("EVENT_TYPE_START_CHILD_WORKFLOW_EXECUTION_INITIATED"))
            .count();
    assertThat(childStartCount).as("StartChildWorkflowExecutionInitiated events").isEqualTo(1);
    // Must have exactly two Underlying ActivityTaskScheduled events (SPY and QQQ).
    long underlyingCount =
        events.stream()
            .filter(
                e ->
                    e.getEventType().name().equals("EVENT_TYPE_ACTIVITY_TASK_SCHEDULED")
                        && e.hasActivityTaskScheduledEventAttributes())
            .filter(
                e ->
                    "Underlying"
                        .equals(
                            e.getActivityTaskScheduledEventAttributes()
                                .getActivityType()
                                .getName()))
            .count();
    assertThat(underlyingCount).as("Underlying ActivityTaskScheduled events").isEqualTo(2);

    Files.createDirectories(V1_ORDERS_FIXTURE_SOURCE_PATH.getParent());
    Files.writeString(V1_ORDERS_FIXTURE_SOURCE_PATH, json, StandardCharsets.UTF_8);
  }

  // ---- Fixture helpers (mirrors BounceSessionWorkflowImplTest) ----

  private static UnderlyingSnapshot spySnapshot() {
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

  private static UnderlyingSnapshot noSignalSnapshot() {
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
}
