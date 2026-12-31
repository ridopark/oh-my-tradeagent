package com.ohmytradeagent.orchestrator.workflows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.AccountSnapshotResult;
import com.ohmytradeagent.contract.AuditEvent;
import com.ohmytradeagent.contract.BrokerOpenOrder;
import com.ohmytradeagent.contract.BrokerPosition;
import com.ohmytradeagent.contract.FillSignalPayload;
import com.ohmytradeagent.contract.OptionQuoteResult;
import com.ohmytradeagent.contract.OrderIntent;
import com.ohmytradeagent.contract.OrderIntentResult;
import com.ohmytradeagent.contract.PositionWorkflowInput;
import com.ohmytradeagent.contract.StrategyConfig;
import com.ohmytradeagent.contract.activities.AccountSnapshotActivity;
import com.ohmytradeagent.contract.activities.GetOptionQuoteActivity;
import com.ohmytradeagent.contract.activities.ReconciliationExecActivity;
import com.ohmytradeagent.contract.identity.WorkflowIds;
import com.ohmytradeagent.orchestrator.activities.AuditActivities;
import com.ohmytradeagent.orchestrator.activities.ExecActivities;
import com.ohmytradeagent.orchestrator.activities.PositionLookupActivities;
import com.ohmytradeagent.orchestrator.activities.RiskActivities;
import com.ohmytradeagent.orchestrator.activities.StrategyActivities;
import com.ohmytradeagent.orchestrator.domain.BounceRules;
import com.ohmytradeagent.orchestrator.domain.RejectionReason;
import com.ohmytradeagent.orchestrator.domain.RiskDecision;
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * BounceEntryWorkflow: guard conditions (B1–B12 safety core named separately), order placement,
 * poll loop, re-price, cancel-at-deadline, and PositionWorkflow start.
 *
 * <p>PLAN-2026-12-24 Phase 3 Step 2 success checklist.
 */
class BounceEntryWorkflowImplTest {

  private static final String CORE_QUEUE = "orchestrator-core";
  private static final String BROKER_QUEUE = "broker-alpaca-paper";
  private static final String MD_QUEUE = WatchlistTriggerWorkflowImpl.MARKET_DATA_TASK_QUEUE;
  private static final String TENANT = "staging_paper";
  private static final String STRATEGY = "bounce_v1";
  private static final String SYMBOL = "SPY";
  private static final String OCC = "SPY261229C00595000";
  private static final String ET_DATE = "2026-12-24";
  private static final String BROKER = "alpaca-paper";
  private static final Instant START = Instant.parse("2026-12-24T20:55:05Z");
  // cancelAt = 15:59 ET = 20:59 UTC
  private static final String CANCEL_AT = "2026-12-24T20:59:00Z";
  // scheduledExitAt = 09:45 ET next day
  private static final String SCHEDULED_EXIT = "2026-12-28T14:45:00Z";

  private TestWorkflowEnvironment env;
  private AuditActivities audit;
  private StrategyActivities strategyAct;
  private RiskActivities risk;
  private PositionLookupActivities posLookup;
  private AccountSnapshotActivity accountSnapshot;
  private ReconciliationExecActivity recon;
  private ExecActivities exec;
  private GetOptionQuoteActivity optionQuote;

  @BeforeEach
  void setUp() {
    // Pinned to just after the 15:55 ET check, so the tests never depend on today's date.
    env =
        TestWorkflowEnvironment.newInstance(
            TestEnvironmentOptions.newBuilder().setInitialTime(START).build());
    env.registerSearchAttribute("TenantStrategy", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);
    env.registerSearchAttribute("ContractSymbol", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD);

    audit = Mockito.mock(AuditActivities.class);
    strategyAct = Mockito.mock(StrategyActivities.class);
    risk = Mockito.mock(RiskActivities.class);
    posLookup = Mockito.mock(PositionLookupActivities.class);
    accountSnapshot = Mockito.mock(AccountSnapshotActivity.class);
    recon = Mockito.mock(ReconciliationExecActivity.class);
    exec = Mockito.mock(ExecActivities.class);
    optionQuote = Mockito.mock(GetOptionQuoteActivity.class);

    // Defaults: strategy active, place_orders=true, paper broker, capital_source=account_equity,
    // equity $100k, no holdings, risk approved, sizing passes, order placed and unfilled.
    lenient().when(strategyAct.get(TENANT, STRATEGY)).thenReturn(defaultConfig());
    lenient()
        .when(accountSnapshot.accountSnapshot(any()))
        .thenReturn(equity(new BigDecimal("100000")));
    lenient()
        .when(recon.brokerGetPositionByOcc(anyString(), anyString(), anyString()))
        .thenReturn(null);
    lenient().when(recon.brokerListOpenOrders(anyString(), anyString())).thenReturn(List.of());
    lenient()
        .when(risk.checkBounceEntry(anyString(), anyString(), anyString(), any(), any(), any()))
        .thenReturn(RiskDecision.approved());
    lenient().when(exec.placeOrder(any())).thenReturn(submitted("key1", "brokerOrd1"));
    lenient().when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    lenient().when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    lenient().when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));
    // posLookup: not running by default.
    lenient().when(posLookup.isPositionWorkflowRunning(anyString())).thenReturn(false);

    Worker core = env.newWorker(CORE_QUEUE);
    core.registerWorkflowImplementationTypes(EntryUnderTest.class);
    core.registerActivitiesImplementations(audit, strategyAct, risk, posLookup);

    Worker broker = env.newWorker(BROKER_QUEUE);
    broker.registerActivitiesImplementations(accountSnapshot, recon, exec);

    Worker md = env.newWorker(MD_QUEUE);
    md.registerActivitiesImplementations(optionQuote);

    // PositionWorkflow child: register the recording double so the child can start.
    core.registerWorkflowImplementationTypes(RecordingPositionWorkflowImpl.class);

    env.start();
  }

  @AfterEach
  void tearDown() {
    RecordingPositionWorkflowImpl.STARTED.clear();
    RecordingPositionWorkflowImpl.FILLS.clear();
    EntryUnderTest.pricing = null;
    env.close();
  }

  // ==================== Guard tests ====================

  @Test
  void guard_disabled_auditsSkipped() {
    when(strategyAct.get(TENANT, STRATEGY)).thenReturn(defaultConfig().withEnabled(false));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("disabled");
    verify(exec, never()).placeOrder(any());
  }

  @Test
  void guard_bouncePlaceOrdersNotTrue_auditsSkipped() {
    when(strategyAct.get(TENANT, STRATEGY))
        .thenReturn(defaultConfig().withBouncePlaceOrders(false));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("bounce_place_orders_not_true");
    verify(exec, never()).placeOrder(any());
  }

  /**
   * null bouncePlaceOrders (feature flag absent in a fresh config) must be treated the same as
   * false: !Boolean.TRUE.equals(null) is true.
   */
  @Test
  void guard_bouncePlaceOrdersNull_auditsSkipped() {
    when(strategyAct.get(TENANT, STRATEGY)).thenReturn(defaultConfig().withBouncePlaceOrders(null));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("bounce_place_orders_not_true");
    verify(exec, never()).placeOrder(any());
  }

  @Test
  void guard_nonPaperBroker_auditsSkipped() {
    // The brokerTarget in the input is live; B12 also checks config.
    BounceEntryWorkflowInput input = defaultInput();
    input.setBrokerTarget("alpaca-live");
    when(strategyAct.get(TENANT, STRATEGY)).thenReturn(defaultConfig());

    run(input);

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("non_paper_broker_target");
    verify(exec, never()).placeOrder(any());
  }

  @Test
  void guard_capitalSourceNotAccountEquity_auditsSkipped() {
    when(strategyAct.get(TENANT, STRATEGY))
        .thenReturn(defaultConfig().withCapitalSource(StrategyConfig.CapitalSource.STATIC));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason"))
        .isEqualTo("capital_source_not_account_equity");
    verify(exec, never()).placeOrder(any());
  }

  @Test
  void guard_equityZero_auditsSkipped() {
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(BigDecimal.ZERO));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("capital_unavailable");
    verify(exec, never()).placeOrder(any());
  }

  @Test
  void guard_alreadyHeld_auditsSkipped() {
    BrokerPosition pos = new BrokerPosition();
    pos.setQty(2L);
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC)).thenReturn(pos);

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("already_held");
    verify(exec, never()).placeOrder(any());
  }

  @Test
  void guard_alreadyOrdering_auditsSkipped() {
    BrokerOpenOrder openOrder = new BrokerOpenOrder();
    openOrder.setOptionSymbol(OCC);
    when(recon.brokerListOpenOrders(TENANT, STRATEGY)).thenReturn(List.of(openOrder));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("already_ordering");
    verify(exec, never()).placeOrder(any());
  }

  @Test
  void guard_riskRejected_auditsSkipped() {
    when(risk.checkBounceEntry(anyString(), anyString(), anyString(), any(), any(), any()))
        .thenReturn(RiskDecision.rejected(RejectionReason.KILL_SWITCH_TRIPPED, "kill switch on"));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("risk");
    verify(exec, never()).placeOrder(any());
  }

  /**
   * 2026-12-30 SPY: the open-position count was refused ("namespace rate limit exceeded") on all
   * three attempts, 3 s in total, and the buy was lost with four minutes of window left.
   */
  @Test
  void riskCheckRefusedForSeveralSeconds_isRetried_andTheBuyIsPlaced() {
    when(risk.checkBounceEntry(anyString(), anyString(), anyString(), any(), any(), any()))
        .thenThrow(
            new RuntimeException("rate limit 1"),
            new RuntimeException("rate limit 2"),
            new RuntimeException("rate limit 3"),
            new RuntimeException("rate limit 4"),
            new RuntimeException("rate limit 5"))
        .thenReturn(RiskDecision.approved());

    run(defaultInput());

    verify(risk, times(6))
        .checkBounceEntry(anyString(), anyString(), anyString(), any(), any(), any());
    verify(exec, atLeastOnce()).placeOrder(any());
  }

  /** No answer by the end of the window means no order: the check still fails closed. */
  @Test
  void riskCheckNeverAnswers_noOrder_auditsSkipped() {
    when(risk.checkBounceEntry(anyString(), anyString(), anyString(), any(), any(), any()))
        .thenThrow(new RuntimeException("rate limit"));
    // Not on a whole second: the test server (1.27.0) treats a retry deadline with zero nanoseconds
    // as "no deadline" and retries forever. The real server compares the full time.
    BounceEntryWorkflowInput input = defaultInput();
    input.setCancelAt("2026-12-24T20:59:00.500Z");

    run(input);

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("activity_failed");
    verify(exec, never()).placeOrder(any());
  }

  /**
   * nextSessionExitEt is null — the workflow does not know when to exit, so it must skip rather
   * than place a position it cannot manage.
   */
  @Test
  void guard_nextSessionExitEtNull_auditsSkipped() {
    when(strategyAct.get(TENANT, STRATEGY)).thenReturn(defaultConfig().withNextSessionExitEt(null));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("no_exit_time_configured");
    verify(exec, never()).placeOrder(any());
  }

  // ==================== B3 — no buy after the window ====================

  /**
   * B3: If cancelAt has already passed when we first check (window expired before we could act),
   * audit "too_late" and do NOT call placeOrder.
   */
  @Test
  void b3_cancelAtExpiredBeforePlaceOrder_auditsSkippedTooLate() {
    BounceEntryWorkflowInput input = defaultInput();
    input.setCancelAt("1970-01-01T00:00:01Z"); // definitely expired

    run(input);

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("too_late");
    verify(exec, never()).placeOrder(any());
  }

  // ==================== Happy path: order placed and filled ====================

  @Test
  void happyPath_orderFillsBeforeDeadline_startsPositionWorkflowAndSendsFill() {
    // Order fills on the first status poll.
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("0.90")));

    run(defaultInput());

    // PositionWorkflow was started.
    assertOnePositionStarted();
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getEntrySignalId()).isEqualTo("bounce/" + ET_DATE + "/" + SYMBOL);
    assertThat(posInput.getQty()).isEqualTo(2L);
    assertThat(posInput.getScheduledExitAt()).isEqualTo(SCHEDULED_EXIT);
    assertThat(posInput.getEodForceFlatten()).isFalse();
    assertThat(posInput.getTpRatio()).isNull();

    // onFill was forwarded.
    assertThat(RecordingPositionWorkflowImpl.FILLS).hasSize(1);
    FillSignalPayload fill = RecordingPositionWorkflowImpl.FILLS.values().iterator().next();
    assertThat(fill.getFilledQty()).isEqualTo(2L);
    assertThat(fill.getAvgFillPrice()).isEqualByComparingTo("0.90");

    // EntryFilled audit published.
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    assertThat(
            cap.getAllValues().stream()
                .anyMatch(
                    e ->
                        BounceEntryWorkflowImpl.KIND_ENTRY_FILLED.equals(e.getKind())
                            && "FILLED".equals(e.getSubject().get("outcome"))))
        .isTrue();
  }

  // ==================== Unfilled: cancelled at deadline ====================

  @Test
  void unfilled_cancelAtDeadlineFires_auditsUnfilled() {
    // Order never fills; cancelOrder returns CANCELLED with no fill.
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC)).thenReturn(null);

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_UNFILLED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("unfilled");
    // PositionWorkflow was NOT started.
    assertThat(RecordingPositionWorkflowImpl.STARTED).isEmpty();
  }

  // ==================== B1 — CANCELLED+0 is not proof of no fill ====================

  /**
   * B1: when cancelOrder returns CANCELLED with 0 filled_qty but the broker position exists, we
   * must book the fill from the position rather than record "unfilled".
   */
  @Test
  void b1_cancelledWithNoFillButPositionExists_booksFromPosition() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    // B1: position exists even though cancelOrder said 0 fill.
    BrokerPosition pos = new BrokerPosition();
    pos.setQty(2L);
    pos.setAvgEntryPrice(new BigDecimal("0.88"));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order check: not held
        .thenReturn(pos); // B1 check after cancel: position exists

    run(defaultInput());

    // PositionWorkflow must be started (not "unfilled").
    assertOnePositionStarted();
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getQty()).isEqualTo(2L);
    assertThat(posInput.getEntryPremium()).isEqualByComparingTo("0.88");

    // B1 recovery audited (outcome = FILLED).
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    assertThat(
            cap.getAllValues().stream()
                .anyMatch(e -> BounceEntryWorkflowImpl.KIND_ENTRY_FILLED.equals(e.getKind())))
        .isTrue();
  }

  /**
   * B1 negative case: when brokerGetPositionByOcc throws after cancel, treat result as unknown —
   * not "flat" — and audit unfilled with reason=fill_unknown.
   */
  @Test
  void b1_positionReadThrowsAfterCancel_auditsFillUnknown() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order check
        .thenThrow(new RuntimeException("broker unreachable"));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_UNFILLED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("fill_unknown");
    // PositionWorkflow must NOT be started.
    assertThat(RecordingPositionWorkflowImpl.STARTED).isEmpty();
  }

  // ==================== B2 — placeOrder failure treated as possibly live ====================

  /**
   * B2: when placeOrder throws, the implementation must attempt a cancel-and-check path rather than
   * silently completing. We verify that cancelOrder is called and the outcome is "unfilled" (not a
   * silent completion with no audit).
   */
  @Test
  void b2_placeOrderThrows_cancelAndCheckPath() {
    when(exec.placeOrder(any())).thenThrow(new RuntimeException("broker timeout"));
    // After the B2 cancel, position check: none held.
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order: not held
        .thenReturn(null); // B1 after cancel: not held

    run(defaultInput());

    // cancelOrder must have been called.
    verify(exec, atLeastOnce()).cancelOrder(anyString());
    // Never "skipped" once an order was attempted.
    assertThat(lastSubject(BounceEntryWorkflowImpl.KIND_UNFILLED)).isNotNull();
    // PositionWorkflow must NOT be started.
    assertThat(RecordingPositionWorkflowImpl.STARTED).isEmpty();
  }

  /** The broker may hold an order whose placement call failed, so "nothing found" isn't trusted. */
  @Test
  void placeFails_unknownAtBroker_positionAppearsLater_isBooked() {
    when(exec.placeOrder(any())).thenThrow(new RuntimeException("broker timeout"));
    when(exec.getOrderStatus(anyString())).thenReturn(cancelled("key1", null, 0L));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", null, 0L));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // before the order
        .thenReturn(null) // first look after the failure
        .thenReturn(position(3L, new BigDecimal("0.85")));

    run(defaultInput());

    assertOnePositionStarted();
    assertThat(RecordingPositionWorkflowImpl.STARTED.values().iterator().next().getQty())
        .isEqualTo(3L);
  }

  @Test
  void placeFails_nothingEverFound_endsAsUnknownNotUnfilled() {
    when(exec.placeOrder(any())).thenThrow(new RuntimeException("broker timeout"));
    when(exec.getOrderStatus(anyString())).thenReturn(cancelled("key1", null, 0L));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", null, 0L));

    run(defaultInput());

    assertThat(lastSubject(BounceEntryWorkflowImpl.KIND_UNFILLED).get("reason"))
        .isEqualTo("fill_unknown");
  }

  @Test
  void placeRefusedByBroker_endsAsRejectedAtOnce() {
    when(exec.placeOrder(any())).thenThrow(new RuntimeException("insufficient funds"));
    OrderIntentResult errored = cancelled("key1", null, 0L);
    errored.setState(OrderIntentResult.State.ERRORED);
    when(exec.getOrderStatus(anyString())).thenReturn(errored);

    run(defaultInput());

    assertThat(lastSubject(BounceEntryWorkflowImpl.KIND_UNFILLED).get("reason"))
        .isEqualTo("rejected");
    verify(exec, never()).cancelOrder(anyString());
  }

  /** A failed cancel may leave the first order working, so it must never be replaced. */
  @Test
  void cancelFails_noSecondOrder_andNeverReportedAsUnfilled() {
    when(exec.cancelOrder(anyString())).thenThrow(new RuntimeException("broker 503"));

    run(defaultInput());

    verify(exec, times(1)).placeOrder(any());
    assertThat(lastSubject(BounceEntryWorkflowImpl.KIND_UNFILLED).get("reason"))
        .isEqualTo("fill_unknown");
  }

  @Test
  void cancelSaysFilledWithoutQty_positionNotVisibleYet_noSecondOrder_laterBooked() {
    when(exec.cancelOrder(anyString())).thenReturn(filled("key1", "brokerOrd1", 0L, null));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // before the order
        .thenReturn(null) // at the re-price
        .thenReturn(position(3L, new BigDecimal("0.85")));

    run(defaultInput());

    verify(exec, times(1)).placeOrder(any());
    assertOnePositionStarted();
  }

  @Test
  void orderStaysLivePastTheMaxWait_isReportedAsStillLive() {
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.80")));
    when(exec.cancelOrder(anyString())).thenReturn(submitted("key1", "brokerOrd1"));

    run(defaultInput());

    Map<?, ?> row = lastSubject(BounceEntryWorkflowImpl.KIND_UNFILLED);
    assertThat(row.get("reason")).isEqualTo("cancel_rejected_order_live");
    assertThat(row.get("broker_order_id")).isEqualTo("brokerOrd1");
  }

  /** Without the id, a late report of the purchase could be booked as the sale. */
  @Test
  void fillHandedOver_carriesTheIdOfTheOrderThatFilled() {
    when(exec.placeOrder(any()))
        .thenReturn(submitted("key1", "brokerOrd1"))
        .thenReturn(submitted("key1:entry:repeg-1", "brokerOrd2"));
    when(exec.getOrderStatus(contains(":repeg-1")))
        .thenReturn(filled("key1:entry:repeg-1", "brokerOrd2", 2L, new BigDecimal("0.93")));

    run(defaultInput());

    assertThat(RecordingPositionWorkflowImpl.FILLS.values())
        .extracting(FillSignalPayload::getBrokerOrderId)
        .containsExactly("brokerOrd2");
  }

  /** A retried placement can come back already filled; that lot must get an owner. */
  @Test
  void repriceOrderReturnsFilled_isBooked() {
    when(exec.placeOrder(any()))
        .thenReturn(submitted("key1", "brokerOrd1"))
        .thenReturn(filled("key1:entry:repeg-1", "brokerOrd2", 2L, new BigDecimal("0.93")));
    when(exec.cancelOrder(anyString()))
        .thenReturn(cancelled("key1", "brokerOrd1", 0L))
        .thenReturn(filled("key1:entry:repeg-1", "brokerOrd2", 2L, new BigDecimal("0.93")));

    run(defaultInput());

    assertOnePositionStarted();
  }

  private Map<?, ?> lastSubject(String kind) {
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, kind);
    assertThat(event).isNotNull();
    return event.getSubject();
  }

  // ==================== B9 — deadline retry loop on LIVE/UNKNOWN ====================

  /**
   * B9: when the first cancel at the deadline returns a non-terminal state (SUBMITTED = still
   * live), the implementation must issue a second cancel after DEADLINE_RECHECK_INTERVAL and
   * eventually confirm the order is unfilled.
   */
  @Test
  void b9_firstSettleReturnsLive_secondSettleAfter15Seconds_finallyUnfilled() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    // Suppress repeg so the first cancelOrder call is consumed by the deadline (not the repeg).
    // ask 0.80 < firstLimit 0.85 → no repeg improvement → repeg skipped.
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.80")));
    // First cancel at deadline: not confirmed (SUBMITTED = live) → deadlineLoop sleeps 15 s.
    // Second cancel: CANCELLED with no fill → two reads → not held → NONE.
    when(exec.cancelOrder(anyString()))
        .thenReturn(submitted("key1", "brokerOrd1")) // B9 deadline: still live
        .thenReturn(cancelled("key1", "brokerOrd1", 0L)); // B9 retry after 15 s: confirmed
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenReturn(null); // in doTwoReads after second cancel

    run(defaultInput());

    // cancelOrder called twice: once at the deadline, once after 15 s.
    verify(exec, times(2)).cancelOrder(anyString());
    // Final result: unfilled.
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_UNFILLED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("unfilled");
  }

  /**
   * B9: order is LIVE at the deadline (first settle). After one 15-s wait, settle confirms FILLED.
   * The lot must be booked.
   */
  @Test
  void b9_stillLiveAfterDeadline_thenFilled_booked() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    // Suppress repeg so the first cancelOrder call is consumed by the deadline (not the repeg).
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.80")));
    when(exec.cancelOrder(anyString()))
        .thenReturn(submitted("key1", "brokerOrd1")) // B9 deadline initial: still live
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("1.21"))); // 15s later: filled

    run(defaultInput());

    verify(exec, times(2)).cancelOrder(anyString());
    assertOnePositionStarted();
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getQty()).isEqualTo(2L);
    assertThat(posInput.getEntryPremium()).isEqualByComparingTo("1.21");
  }

  // ==================== Re-price (repeg) tests ====================

  @Test
  void repeg_placesRepegOrder() {
    // Repeg key (:entry:repeg-1) returns filled once it appears.
    when(exec.getOrderStatus(contains(":repeg-1")))
        .thenReturn(filled("key1:entry:repeg-1", "brokerOrd2", 2L, new BigDecimal("0.98")));
    when(exec.cancelOrder(anyString()))
        .thenReturn(cancelled("key1", "brokerOrd1", 0L)); // repeg cancel OK
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenReturn(null); // B1 at repeg doTwoReads

    run(defaultInput());

    // Both the original order and the repeg order were submitted.
    verify(exec, times(2)).placeOrder(any());
    // PositionWorkflow started from the repeg fill.
    assertOnePositionStarted();
  }

  /** No quote after 10 s: the midpoint order is still replaced, at the decision-time ask + 5 %. */
  @Test
  void quoteUnavailable_midpointIsReplacedOnce_thenPolledToTheDeadline() {
    when(optionQuote.getOptionQuote(any()))
        .thenReturn(new OptionQuoteResult().withStatus(OptionQuoteResult.Status.UNAVAILABLE));

    run(defaultInput());

    assertThat(placedLimits(2)).containsExactly("0.83", "0.89");
    assertThat(lastSubject(BounceEntryWorkflowImpl.KIND_UNFILLED).get("limit_price"))
        .isEqualTo(0.89);
  }

  /** 1.35 / 1.42: the midpoint for 10 s, then the live ask + 5 %, then chased to the cap. */
  @Test
  void midpointFirst_thenTheAskPlusFivePercent_thenChasedToTheCap() {
    when(optionQuote.getOptionQuote(any()))
        .thenReturn(
            okQuote(new BigDecimal("1.42")),
            okQuote(new BigDecimal("1.50")),
            okQuote(new BigDecimal("1.60")),
            okQuote(new BigDecimal("1.80")));

    run(inputAt("1.35", "1.42"));

    assertThat(placedLimits(4)).containsExactly("1.39", "1.49", "1.58", "1.63");
    // The same count as v3 for every order, sized on the ask + 5 % (1.49), not on the midpoint.
    assertThat(placed(4)).extracting(OrderIntent::getQty).containsOnly(53L);
  }

  /** Filled at the midpoint: nothing else is ordered. */
  @Test
  void midpointFills_noSecondOrder() {
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 53L, new BigDecimal("1.39")));

    run(inputAt("1.35", "1.42"));

    assertThat(placedLimits(1)).containsExactly("1.39");
    assertOnePositionStarted();
  }

  /** The ask came down to the midpoint: the order can fill as it is, so it is left alone. */
  @Test
  void askFallsToTheMidpoint_orderIsLeftAlone() {
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("1.39")));

    run(inputAt("1.35", "1.42"));

    assertThat(placedLimits(1)).containsExactly("1.39");
  }

  /** Without a usable bid there is no midpoint: start at the ask + 5 %. */
  @Test
  void noUsableBid_startsAtTheAskPlusFivePercent() {
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("1.42")));

    run(inputAt(null, "1.42"));

    assertThat(placedLimits(1)).containsExactly("1.49");
  }

  /**
   * Repeg ceiling: decision-time ask 1.20 → ceiling = 1.20 × 1.15 = 1.38. Fresh ask = 1.40 is above
   * the ceiling, so the repeg limit must be capped at 1.38.
   */
  @Test
  void repegCap_ask120_then140_repegLimitIs138() {
    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("1.20"));
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("100000")));

    // After repeg cancel, repeg order placed and fills.
    when(exec.getOrderStatus(contains(":repeg-1")))
        .thenReturn(filled("key1:repeg-1", "brokerOrd2", 2L, new BigDecimal("1.32")));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("1.40")));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenReturn(null); // in doTwoReads at repeg

    run(input);

    // Repeg order was placed: capture and check the limit.
    ArgumentCaptor<OrderIntent> intentCap = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, times(2)).placeOrder(intentCap.capture());
    // The second placeOrder is the repeg: limit must be 1.38 (ceiling), not 1.40 (ask).
    OrderIntent repegIntent = intentCap.getAllValues().get(1);
    assertThat(repegIntent.getLimitPrice()).isEqualByComparingTo("1.38");
  }

  /**
   * The ask equals our limit (1.25 + 5 % = 1.31): the order can fill as it is, so it is left alone
   * and polled to the deadline.
   */
  @Test
  void repeg_askEqualToFirstLimit_repegSkipped_onlyOneOrder() {
    EntryUnderTest.pricing = BounceRules.ENTRY_PRICING_V3;
    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("1.25"));
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("100000")));

    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("1.31")));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC)).thenReturn(null);

    run(input);

    // Only the original order placed, no repeg.
    verify(exec, times(1)).placeOrder(any());
    // Order unfilled at deadline.
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    assertThat(
            cap.getAllValues().stream()
                .anyMatch(e -> BounceEntryWorkflowImpl.KIND_UNFILLED.equals(e.getKind())))
        .isTrue();
  }

  /** v3: the market runs away: each limit is the ask + 5 %, never above the first ask + 15 %. */
  @Test
  void v3_runawayAsk_isChasedToTheCap_thenLeftThereUntilTheDeadline() {
    EntryUnderTest.pricing = BounceRules.ENTRY_PRICING_V3;
    when(optionQuote.getOptionQuote(any()))
        .thenReturn(
            okQuote(new BigDecimal("1.50")), // passed 1.49 → 1.58 (1.575)
            okQuote(new BigDecimal("1.60")), // passed 1.58 → 1.68, capped at 1.63
            okQuote(new BigDecimal("1.80"))); // at the cap: nothing more to offer

    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("1.42"));
    run(input);

    ArgumentCaptor<OrderIntent> placed = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, times(3)).placeOrder(placed.capture());
    assertThat(placed.getAllValues())
        .extracting(OrderIntent::getLimitPrice)
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactly(new BigDecimal("1.49"), new BigDecimal("1.58"), new BigDecimal("1.63"));
    assertThat(placed.getAllValues()).extracting(OrderIntent::getIntentKey).doesNotHaveDuplicates();
    assertThat(placed.getAllValues()).extracting(OrderIntent::getQty).containsOnly(53L);
    // Two cancels before the two replacements, one at the deadline.
    verify(exec, times(3)).cancelOrder(anyString());
    assertThat(lastSubject(BounceEntryWorkflowImpl.KIND_UNFILLED).get("limit_price"))
        .isEqualTo(1.63);
  }

  /** A fill of part of an order during the chase ends it: the part is kept, nothing is added. */
  @Test
  void partFillDuringTheChase_isKept_andNothingMoreIsBought() {
    when(optionQuote.getOptionQuote(any()))
        .thenReturn(okQuote(new BigDecimal("0.90")), okQuote(new BigDecimal("1.50")));
    when(exec.cancelOrder(anyString()))
        .thenReturn(cancelled("key1", "brokerOrd1", 0L))
        .thenReturn(cancelled("key2", "brokerOrd2", 20L));

    run(defaultInput());

    verify(exec, times(2)).placeOrder(any());
    assertOnePositionStarted();
    assertThat(RecordingPositionWorkflowImpl.STARTED.values().iterator().next().getQty())
        .isEqualTo(20L);
  }

  /** Never two working orders: each order is confirmed gone before the next one is sent. */
  @Test
  void runawayAsk_everyReplacementComesAfterTheCancelOfTheOrderBefore() {
    java.util.Set<String> working = java.util.concurrent.ConcurrentHashMap.newKeySet();
    java.util.concurrent.atomic.AtomicInteger mostWorking =
        new java.util.concurrent.atomic.AtomicInteger();
    when(exec.placeOrder(any()))
        .thenAnswer(
            inv -> {
              String key = inv.<OrderIntent>getArgument(0).getIntentKey();
              working.add(key);
              mostWorking.accumulateAndGet(working.size(), Math::max);
              return submitted(key, "b-" + key);
            });
    when(exec.cancelOrder(anyString()))
        .thenAnswer(
            inv -> {
              String key = inv.getArgument(0);
              working.remove(key);
              return cancelled(key, "b-" + key, 0L);
            });
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));

    run(defaultInput());

    verify(exec, times(2)).placeOrder(any());
    assertThat(mostWorking).hasValue(1);
    assertThat(working).isEmpty();
  }

  /** The first replacement is sent about 10 seconds after the first order, not 60. */
  @Test
  void runawayAsk_isRepricedAfterTenSeconds() {
    java.util.List<Long> placedAt = new java.util.concurrent.CopyOnWriteArrayList<>();
    when(exec.placeOrder(any()))
        .thenAnswer(
            inv -> {
              placedAt.add(env.currentTimeMillis());
              return submitted(inv.<OrderIntent>getArgument(0).getIntentKey(), "b");
            });
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));

    run(defaultInput());

    assertThat(placedAt).hasSize(2);
    assertThat(placedAt.get(1) - placedAt.get(0)).isBetween(9_000L, 20_000L);
  }

  /** A quiet first look must not end the chase: the ask can still run away later. */
  @Test
  void askPassesOurLimitOnlyLater_isStillRepriced() {
    when(optionQuote.getOptionQuote(any()))
        .thenReturn(
            okQuote(new BigDecimal("0.85")),
            new OptionQuoteResult().withStatus(OptionQuoteResult.Status.UNAVAILABLE),
            okQuote(new BigDecimal("0.92")));

    run(defaultInput());

    ArgumentCaptor<OrderIntent> placed = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, times(3)).placeOrder(placed.capture());
    assertThat(placed.getAllValues().get(2).getLimitPrice()).isEqualByComparingTo("0.97");
  }

  /** An entry that was already waiting when v3 is deployed keeps its v2 pricing. */
  @Test
  void entryStartedBeforeV3_keepsOneRepriceAfter60sUpTo10Percent() {
    EntryUnderTest.pricing = BounceRules.ENTRY_PRICING_V2;
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("1.80")));
    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("1.42"));

    run(input);

    ArgumentCaptor<OrderIntent> placed = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, times(2)).placeOrder(placed.capture());
    assertThat(placed.getAllValues())
        .extracting(OrderIntent::getLimitPrice)
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactly(new BigDecimal("1.42"), new BigDecimal("1.56"));
  }

  // ==================== Cancel-on-filled race ====================

  @Test
  void cancelOnFilled_cancelReturnsFilledState_booksFromCancelResult() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    // cancelOrder at deadline returns FILLED (cancel-on-filled race).
    when(exec.cancelOrder(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 3L, new BigDecimal("0.92")));

    run(defaultInput());

    // PositionWorkflow must be started (fill was booked).
    assertOnePositionStarted();
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getQty()).isEqualTo(3L);
    assertThat(posInput.getEntryPremium()).isEqualByComparingTo("0.92");
  }

  /**
   * Partial fill at the deadline: cancelOrder returns CANCELLED with 20 of 66 contracts. The
   * partial fill must be booked, not discarded.
   */
  @Test
  void partial_at_deadline_cancelledWithPartialFill_booksPartialQty() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    // cancelOrder at deadline: CANCELLED with partial fill (20 contracts).
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 20L));

    run(defaultInput());

    assertOnePositionStarted();
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getQty()).isEqualTo(20L);
  }

  /**
   * Partial fill at the re-price time: settle at repeg returns FILLED with partial qty — the fill
   * must be booked and no replacement order placed.
   */
  @Test
  void partial_at_reprice_booked_noReplacement() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    // At repeg: cancel returns CANCELLED with partial fill (20 of 66 contracts).
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 20L));
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));

    run(defaultInput());

    // The partial fill was booked.
    assertOnePositionStarted();
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getQty()).isEqualTo(20L);
    // No replacement order placed: only the original placeOrder call.
    verify(exec, times(1)).placeOrder(any());
  }

  /**
   * Rejected cancel at re-price time: settle returns LIVE (cancel was rejected). No replacement
   * order may be placed; the original order continues to be polled to the deadline.
   */
  @Test
  void rejected_cancel_at_reprice_noReplacement_originalKept() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(exec.cancelOrder(anyString()))
        .thenReturn(submitted("key1", "brokerOrd1")) // repeg cancel: rejected (still live)
        .thenReturn(cancelled("key1", "brokerOrd1", 0L)); // deadline cancel: confirmed
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenReturn(null); // in doTwoReads at deadline

    run(defaultInput());

    // No replacement order: only the original placeOrder call.
    verify(exec, times(1)).placeOrder(any());
    // ORDER_CANCEL_FAILED was audited for the repeg rejection.
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    assertThat(
            cap.getAllValues().stream()
                .anyMatch(
                    e -> BounceEntryWorkflowImpl.KIND_ORDER_CANCEL_FAILED.equals(e.getKind())))
        .isTrue();
  }

  // ==================== PositionWorkflow already running (double-adoption guard)
  // ====================

  @Test
  void positionWorkflowAlreadyRunning_auditsOwnerAlreadyRunning_noSecondStart() {
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("0.90")));
    // Owner precheck: already running (recon adopted it first).
    when(posLookup.isPositionWorkflowRunning(anyString())).thenReturn(true);

    run(defaultInput());

    // No second PositionWorkflow was started from this workflow.
    assertThat(RecordingPositionWorkflowImpl.STARTED).isEmpty();
    // Audit event with note = owner_already_running.
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    assertThat(
            cap.getAllValues().stream()
                .anyMatch(
                    e ->
                        BounceEntryWorkflowImpl.KIND_ENTRY_FILLED.equals(e.getKind())
                            && "owner_already_running".equals(e.getSubject().get("note"))))
        .isTrue();
  }

  // ==================== Sizing tests ====================

  @Test
  void sizing_belowMin_auditsSkipped() {
    // $1 equity, $0.85 ask → 0 contracts, below min_contracts=1.
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("1")));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("below_min");
    verify(exec, never()).placeOrder(any());
  }

  /**
   * Sizing with ask = $90 and equity $5 000: raw = floor(5000 × 0.08 / (90 × 100)) = 0 → below_min
   * skip.
   */
  @Test
  void sizing_belowMin_ask90withEquity5000_auditsSkipped() {
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("5000")));
    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("90.00"));

    run(input);

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("below_min");
    verify(exec, never()).placeOrder(any());
  }

  /**
   * Sizing: 100 000 equity, ask = 1.20 → first limit 1.26, capital_weight = 0.08, sizeMultiplier =
   * 1.0 → floor(100000 × 0.08 / (1.26 × 100)) = 63 contracts.
   */
  @Test
  void sizing_63_contracts_placedWithCorrectQty() {
    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("1.20"));
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("100000")));
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 63L, new BigDecimal("1.20")));

    run(input);

    ArgumentCaptor<OrderIntent> intentCap = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec).placeOrder(intentCap.capture());
    assertThat(intentCap.getValue().getQty()).isEqualTo(63L);
  }

  /** Sizing with sizeMultiplier = 0.5: floor(100000 × 0.08 × 0.5 / (1.26 × 100)) = 31 contracts. */
  @Test
  void sizing_31_contracts_halfMultiplier() {
    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("1.20"));
    input.setSizeMultiplier(new BigDecimal("0.5"));
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("100000")));
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 31L, new BigDecimal("1.20")));

    run(input);

    ArgumentCaptor<OrderIntent> intentCap = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec).placeOrder(intentCap.capture());
    assertThat(intentCap.getValue().getQty()).isEqualTo(31L);
  }

  /**
   * Sizing QQQ cap: very large equity would yield >50 contracts, but BounceRules.maxContracts(QQQ)
   * = 50 caps it.
   */
  @Test
  void sizing_qqqCap50_capped() {
    BounceEntryWorkflowInput input = new BounceEntryWorkflowInput();
    input.setTenantId(TENANT);
    input.setStrategyId(STRATEGY);
    input.setEtDate(ET_DATE);
    input.setSymbol("QQQ");
    input.setRight("C");
    input.setOcc("QQQ261229C00540000");
    input.setDecisionTimeBid(new BigDecimal("1.15"));
    input.setDecisionTimeAsk(new BigDecimal("1.20"));
    input.setSizeMultiplier(BigDecimal.ONE);
    input.setScheduledExitAt(SCHEDULED_EXIT);
    input.setCancelAt(CANCEL_AT);
    input.setBrokerTarget(BROKER);
    // Large enough equity that raw contracts exceed 50.
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("1000000")));
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 50L, new BigDecimal("1.20")));
    // Allow risk for QQQ
    when(risk.checkBounceEntry(anyString(), anyString(), anyString(), any(), any(), any()))
        .thenReturn(RiskDecision.approved());
    // Not already held
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, "QQQ261229C00540000")).thenReturn(null);

    run(input);

    ArgumentCaptor<OrderIntent> intentCap = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec).placeOrder(intentCap.capture());
    assertThat(intentCap.getValue().getQty()).isEqualTo(50L);
  }

  /** Sizing stock cap: very large equity would yield >25 contracts, but a stock is capped at 25. */
  @Test
  void sizing_stockCap25_capped() {
    BounceEntryWorkflowInput input = new BounceEntryWorkflowInput();
    input.setTenantId(TENANT);
    input.setStrategyId(STRATEGY);
    input.setEtDate(ET_DATE);
    input.setSymbol("AAPL");
    input.setRight("C");
    input.setOcc("AAPL261231C00250000");
    input.setDecisionTimeBid(new BigDecimal("0.95"));
    input.setDecisionTimeAsk(new BigDecimal("1.00"));
    input.setSizeMultiplier(BigDecimal.ONE);
    input.setScheduledExitAt(SCHEDULED_EXIT);
    input.setCancelAt(CANCEL_AT);
    input.setBrokerTarget(BROKER);
    // Large enough equity that raw contracts exceed 25.
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("1000000")));
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 25L, new BigDecimal("1.00")));
    // Allow risk for AAPL
    when(risk.checkBounceEntry(anyString(), anyString(), anyString(), any(), any(), any()))
        .thenReturn(RiskDecision.approved());
    // Not already held
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, "AAPL261231C00250000")).thenReturn(null);

    run(input);

    ArgumentCaptor<OrderIntent> intentCap = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec).placeOrder(intentCap.capture());
    assertThat(intentCap.getValue().getQty()).isEqualTo(25L);
  }

  // ==================== B8 — settle() safety at re-price ====================

  /**
   * B8/Defect 1: when the position read fails during settle() at re-price time, the result is
   * UNKNOWN — not NONE — so NO replacement order is placed. Exactly one placeOrder must be called.
   */
  @Test
  void b8_positionReadFailsAtReprice_exactlyOnePlaceOrder() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));
    // 1st: pre-order guard; 2nd and beyond: throw (doTwoReads at repeg + deadline).
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenThrow(new RuntimeException("read failed")); // repeg doTwoReads and deadline

    run(defaultInput());

    // No repeg order placed — exactly one placeOrder (the original).
    verify(exec, times(1)).placeOrder(any());
    // No position workflow started.
    assertThat(RecordingPositionWorkflowImpl.STARTED).isEmpty();
  }

  /**
   * B8/Defect 4: when brokerListOpenOrders fails during settle() doTwoReads, the result is UNKNOWN
   * — not NONE — so no replacement order is placed.
   */
  @Test
  void b8_openOrdersReadFailsAtReprice_noReplacement() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));
    // Open orders: 1st call is pre-order guard (returns empty); 2nd and beyond throw.
    when(recon.brokerListOpenOrders(TENANT, STRATEGY))
        .thenReturn(List.of()) // pre-order
        .thenThrow(new RuntimeException("orders read failed")); // repeg doTwoReads + deadline
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenReturn(null); // in doTwoReads: pos=null

    run(defaultInput());

    // No repeg order placed.
    verify(exec, times(1)).placeOrder(any());
  }

  // ==================== B10 — getOrderStatus throw ignored until next poll ====================

  /**
   * B10: when getOrderStatus fails on the first poll (all 5 activity retries exhausted), the
   * workflow must catch the ActivityFailure, continue polling, and eventually book the fill.
   * ExecActivitiesFactory sets MAX_ATTEMPTS=5 for getOrderStatus; the mock must throw 5 times so
   * Temporal exhausts the retries and propagates to the workflow's try-catch.
   */
  @Test
  void b10_getOrderStatusThrowsOnce_continuesAndFills() {
    when(exec.getOrderStatus(anyString()))
        // First poll: 5 consecutive throws exhaust the activity retry budget.
        .thenThrow(new RuntimeException("t1"))
        .thenThrow(new RuntimeException("t2"))
        .thenThrow(new RuntimeException("t3"))
        .thenThrow(new RuntimeException("t4"))
        .thenThrow(new RuntimeException("t5"))
        // Second poll cycle: immediately fills.
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("0.90")));

    run(defaultInput());

    // PositionWorkflow started — the second poll's fill was booked.
    assertOnePositionStarted();
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getQty()).isEqualTo(2L);
  }

  // ==================== B11 — post-fill helper failures must not stop the hand-off
  // ====================

  /**
   * B11: when isPositionWorkflowRunning throws, the implementation must treat it as "not running"
   * and start the PositionWorkflow. A thrown precheck must NOT stop the hand-off.
   */
  @Test
  void b11_ownerCheckThrows_positionStillStarted() {
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("0.90")));
    when(posLookup.isPositionWorkflowRunning(anyString()))
        .thenThrow(new RuntimeException("lookup failed"));

    run(defaultInput());

    // The PositionWorkflow was started despite the check failing.
    assertOnePositionStarted();
  }

  // ==================== B12 — config broker target also checked ====================

  /**
   * B12: even if the input's brokerTarget is "alpaca-paper", the config's brokerTarget must also be
   * a paper target. Config is "alpaca-live" → refused with non_paper_broker_target.
   */
  @Test
  void b12_configAlpacaLive_inputAlpacaPaper_refused() {
    when(strategyAct.get(TENANT, STRATEGY))
        .thenReturn(defaultConfig().withBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_LIVE));

    BounceEntryWorkflowInput input = defaultInput(); // brokerTarget = "alpaca-paper"
    run(input);

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("non_paper_broker_target");
    verify(exec, never()).placeOrder(any());
  }

  // ==================== Idempotency: same workflow ID ====================

  /**
   * Idempotency: starting a second BounceEntryWorkflow with the same id while the first runs fails
   * with WorkflowExecutionAlreadyStarted, and the exec mock sees exactly one placeOrder.
   */
  @Test
  void idempotency_sameId_duplicateRejected_onePlaceOrder() {
    // Order stays submitted so the first workflow does not complete before we try the second start.
    // (TestWorkflowEnvironment auto-advances time only when all workflows are blocked; since the
    // first workflow is in its poll loop the second start attempt is synchronous.)

    String wfId = WorkflowIds.bounceEntry(TENANT, STRATEGY, ET_DATE, SYMBOL);
    WorkflowClient client = env.getWorkflowClient();
    BounceEntryWorkflowInput input = defaultInput();
    // Suppress repeg to keep exactly one placeOrder call: ask below firstLimit means no
    // improvement.
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.80")));

    BounceEntryWorkflow wf1 =
        client.newWorkflowStub(
            BounceEntryWorkflow.class,
            WorkflowOptions.newBuilder().setWorkflowId(wfId).setTaskQueue(CORE_QUEUE).build());

    // Start the first workflow asynchronously.
    WorkflowClient.start(wf1::run, input);

    // Immediately try to start the second with the same ID: must throw.
    BounceEntryWorkflow wf2 =
        client.newWorkflowStub(
            BounceEntryWorkflow.class,
            WorkflowOptions.newBuilder().setWorkflowId(wfId).setTaskQueue(CORE_QUEUE).build());
    assertThatThrownBy(() -> WorkflowClient.start(wf2::run, input))
        .isInstanceOf(WorkflowExecutionAlreadyStarted.class);

    // Let the first workflow complete (time-skip past cancelAt).
    env.sleep(Duration.ofHours(2));

    // Only one placeOrder call across both start attempts.
    verify(exec, times(1)).placeOrder(any());
  }

  // ==================== Robustness ====================

  /**
   * When accountSnapshot throws (simulate broker outage or activity-timeout), the workflow must
   * complete normally (no position started, no order placed, skipped audit).
   */
  @Test
  void accountSnapshot_throws_normalCompletion_noOrderPlaced() {
    when(accountSnapshot.accountSnapshot(any())).thenThrow(new RuntimeException("broker outage"));

    run(defaultInput());

    // Workflow completed without crashing; audit was written.
    verify(audit, atLeastOnce()).log(any());
    // No order was placed.
    verify(exec, never()).placeOrder(any());
    assertThat(RecordingPositionWorkflowImpl.STARTED).isEmpty();
  }

  /**
   * Audit throwing after the order is placed must NOT prevent cancelOrder from being called.
   * logAuditBounded swallows exceptions so the poll loop continues to the deadline.
   */
  @Test
  void auditThrowsAfterOrderPlaced_cancelStillHappens() {
    // Make audit.log() throw for the ORDER_SUBMITTED event (the bounded post-order audit).
    // logAuditBounded catches and swallows this, so the loop continues.
    doAnswer(
            inv -> {
              AuditEvent e = inv.getArgument(0);
              if (BounceEntryWorkflowImpl.KIND_ORDER_SUBMITTED.equals(e.getKind())) {
                throw new RuntimeException("audit failure");
              }
              return null;
            })
        .when(audit)
        .log(any());
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC)).thenReturn(null);

    run(defaultInput());

    // cancelOrder was still called at the deadline.
    verify(exec, atLeastOnce()).cancelOrder(anyString());
  }

  // ==================== Intent fields verified ====================

  /**
   * Verifies the full OrderIntent fields: side = BUY, intentKey contains ":entry", signalId =
   * "bounce/<date>/<symbol>", brokerAccountId = from config, limitPrice = round(decisionTimeAsk).
   */
  @Test
  void intentFields_buy_key_signalId_limit_brokerAccountId() {
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("0.85")));

    run(defaultInput());

    ArgumentCaptor<OrderIntent> intentCap = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec).placeOrder(intentCap.capture());
    OrderIntent intent = intentCap.getValue();

    assertThat(intent.getSide()).isEqualTo(OrderIntent.Side.BUY);
    assertThat(intent.getSignalId()).isEqualTo("bounce/" + ET_DATE + "/" + SYMBOL);
    assertThat(intent.getBrokerAccountId()).isEqualTo("PA3FKGPFYPLH");
    assertThat(intent.getLimitPrice()).isEqualByComparingTo("0.83");
    assertThat(intent.getIntentKey()).contains(":entry");
    assertThat(intent.getOptionSymbol()).isEqualTo(OCC);
    assertThat(intent.getBrokerTarget()).isNotNull();
    assertThat(intent.getTenantId()).isEqualTo(TENANT);
    assertThat(intent.getStrategyId()).isEqualTo(STRATEGY);
  }

  // ==================== PositionWorkflowInput full fields verified ====================

  /**
   * Verifies the full PositionWorkflowInput: bounce-specific fields (eodForceFlatten=false,
   * tpRatio=null, slPct=null, noProgressTimeStopSecs=null, firstFillTtlSecs=90), plus entrySignalId
   * and contractSymbol.
   */
  @Test
  void positionWorkflowInput_allBounceFields_verified() {
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("0.90")));

    run(defaultInput());

    assertOnePositionStarted();
    PositionWorkflowInput pos = RecordingPositionWorkflowImpl.STARTED.values().iterator().next();

    // Core identity
    assertThat(pos.getTenantId()).isEqualTo(TENANT);
    assertThat(pos.getStrategyId()).isEqualTo(STRATEGY);
    assertThat(pos.getContractSymbol()).isEqualTo(OCC);
    assertThat(pos.getEntrySignalId()).isEqualTo("bounce/" + ET_DATE + "/" + SYMBOL);
    assertThat(pos.getScheduledExitAt()).isEqualTo(SCHEDULED_EXIT);

    // Bounce-specific: never force-flatten EOD; no watchlist-exit rules.
    assertThat(pos.getEodForceFlatten()).isFalse();
    assertThat(pos.getTpRatio()).isNull();
    assertThat(pos.getSlPct()).isNull();
    assertThat(pos.getNoProgressTimeStopSecs()).isNull();
    assertThat(pos.getTrailGivebackPct()).isNull();
    assertThat(pos.getForceCloseEodEt()).isNull();

    // TTL: defaultConfig has no pendingTtlPaperSecs → default 90 s.
    assertThat(pos.getFirstFillTtlSecs()).isEqualTo(90L);
    assertThat(pos.getExitFillTtlSecs()).isEqualTo(90L);

    // Broker target forwarded.
    assertThat(pos.getBrokerTarget()).isNotNull();
  }

  // ==================== EntryFilled audit context (Defect 9) ====================

  /**
   * EntryFilled audit must carry contracts_ordered (the ORDERED count, not the filled count) and
   * equity (from the account snapshot). These are the two fields Defect 9 found missing.
   */
  @Test
  void entryFilled_auditsOrderedContractsAndEquity() {
    // Input with ask=1.20 → first limit 1.26 → floor(100000 × 0.08 / (1.26 × 100)) = 63.
    BounceEntryWorkflowInput input = defaultInput();
    input.setDecisionTimeAsk(new BigDecimal("1.20"));
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("100000")));
    // Only 2 contracts fill (partial).
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("1.20")));

    run(input);

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent filledEvent = lastEvent(cap, BounceEntryWorkflowImpl.KIND_ENTRY_FILLED);
    // contracts_ordered is the ORDERED qty (63), not the filled qty (2).
    // Temporal JSON serialization roundtrip: Map<String,Object> numbers come back as Integer
    // for values that fit; use Number.longValue() to compare safely.
    assertThat(((Number) filledEvent.getSubject().get("contracts_ordered")).longValue())
        .isEqualTo(63L);
    // equity was threaded through from the account snapshot.
    // JSON roundtrip turns BigDecimal into Integer/Long; compare via Number.
    assertThat(((Number) filledEvent.getSubject().get("equity")).longValue()).isEqualTo(100000L);
  }

  // ==================== Helper factories ====================

  private static BounceEntryWorkflowInput inputAt(String bid, String ask) {
    BounceEntryWorkflowInput in = defaultInput();
    in.setDecisionTimeBid(bid == null ? null : new BigDecimal(bid));
    in.setDecisionTimeAsk(new BigDecimal(ask));
    return in;
  }

  private List<OrderIntent> placed(int orders) {
    ArgumentCaptor<OrderIntent> cap = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, times(orders)).placeOrder(cap.capture());
    return cap.getAllValues();
  }

  private List<String> placedLimits(int orders) {
    return placed(orders).stream().map(o -> o.getLimitPrice().toPlainString()).toList();
  }

  /** Default input: SPY call, 15:55–15:59 ET window, paper broker, full-size multiplier. */
  private static BounceEntryWorkflowInput defaultInput() {
    BounceEntryWorkflowInput in = new BounceEntryWorkflowInput();
    in.setTenantId(TENANT);
    in.setStrategyId(STRATEGY);
    in.setEtDate(ET_DATE);
    in.setSymbol(SYMBOL);
    in.setRight("C");
    in.setOcc(OCC);
    in.setExpiry("2026-12-29");
    in.setDecisionTimeBid(new BigDecimal("0.80"));
    in.setDecisionTimeAsk(new BigDecimal("0.85"));
    in.setSizeMultiplier(BigDecimal.ONE);
    in.setScheduledExitAt(SCHEDULED_EXIT);
    in.setCancelAt(CANCEL_AT);
    in.setBrokerTarget(BROKER);
    return in;
  }

  /**
   * Default config: enabled, bounce_place_orders=true, paper broker, capital_source=account_equity,
   * min_contracts=1, capital_weight=0.08.
   */
  private static StrategyConfig defaultConfig() {
    StrategyConfig c = new StrategyConfig();
    c.setEnabled(true);
    c.setBouncePlaceOrders(true);
    c.setBrokerTarget(StrategyConfig.BrokerTarget.ALPACA_PAPER);
    c.setCapitalSource(StrategyConfig.CapitalSource.ACCOUNT_EQUITY);
    c.setCapitalWeight(new BigDecimal("0.08"));
    c.setMinContracts(1L);
    c.setMaxContracts(100L);
    c.setNextSessionExitEt("09:45");
    c.setBrokerAccountId("PA3FKGPFYPLH");
    return c;
  }

  private static AccountSnapshotResult equity(BigDecimal amount) {
    AccountSnapshotResult r = new AccountSnapshotResult();
    r.setEquity(amount);
    return r;
  }

  private static OrderIntentResult submitted(String key, String brokerOrderId) {
    OrderIntentResult r = new OrderIntentResult();
    r.setIntentKey(key);
    r.setBrokerOrderId(brokerOrderId);
    r.setState(OrderIntentResult.State.SUBMITTED);
    return r;
  }

  private static OrderIntentResult filled(
      String key, String brokerOrderId, long qty, BigDecimal avgPrice) {
    OrderIntentResult r = new OrderIntentResult();
    r.setIntentKey(key);
    r.setBrokerOrderId(brokerOrderId);
    r.setState(OrderIntentResult.State.FILLED);
    r.setFilledQty(qty);
    r.setAvgFillPrice(avgPrice);
    return r;
  }

  private static OrderIntentResult cancelled(String key, String brokerOrderId, long filledQty) {
    OrderIntentResult r = new OrderIntentResult();
    r.setIntentKey(key);
    r.setBrokerOrderId(brokerOrderId);
    r.setState(OrderIntentResult.State.CANCELLED);
    if (filledQty > 0) {
      r.setFilledQty(filledQty);
    }
    return r;
  }

  private static BrokerPosition position(long qty, BigDecimal avg) {
    BrokerPosition pos = new BrokerPosition();
    pos.setOptionSymbol(OCC);
    pos.setQty(qty);
    pos.setAvgEntryPrice(avg);
    return pos;
  }

  private static OptionQuoteResult okQuote(BigDecimal ask) {
    OptionQuoteResult r = new OptionQuoteResult();
    r.setStatus(OptionQuoteResult.Status.OK);
    r.setAsk(ask);
    r.setBid(ask.subtract(new BigDecimal("0.05")));
    return r;
  }

  /** Run the workflow synchronously; throws if the workflow itself throws (not expected). */
  private void run(BounceEntryWorkflowInput input) {
    String wfId =
        WorkflowIds.bounceEntry(
            input.getTenantId(), input.getStrategyId(), input.getEtDate(), input.getSymbol());
    WorkflowClient client = env.getWorkflowClient();
    BounceEntryWorkflow wf =
        client.newWorkflowStub(
            BounceEntryWorkflow.class,
            WorkflowOptions.newBuilder().setWorkflowId(wfId).setTaskQueue(CORE_QUEUE).build());
    wf.run(input);
  }

  /** The entry can finish before the abandoned child runs its first step, so wait for it. */
  private static void assertOnePositionStarted() {
    long deadline = System.currentTimeMillis() + 10_000;
    while (RecordingPositionWorkflowImpl.STARTED.isEmpty()
        && System.currentTimeMillis() < deadline) {
      java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
    }
    assertThat(RecordingPositionWorkflowImpl.STARTED).hasSize(1);
  }

  /** Returns the last AuditEvent logged with the given kind, or throws if none. */
  private static AuditEvent lastEvent(ArgumentCaptor<AuditEvent> cap, String kind) {
    return cap.getAllValues().stream()
        .filter(e -> kind.equals(e.getKind()))
        .reduce((a, b) -> b)
        .orElseThrow(() -> new AssertionError("No audit event of kind: " + kind));
  }

  /** The real workflow; a test can pin the pricing that an entry started before v3 replays with. */
  public static final class EntryUnderTest extends BounceEntryWorkflowImpl {
    static volatile BounceRules.EntryPricing pricing;

    @Override
    BounceRules.EntryPricing entryPricing() {
      return pricing != null ? pricing : super.entryPricing();
    }
  }

  // ==================== RecordingPositionWorkflowImpl ====================

  /**
   * Minimal PositionWorkflow double that records the start input and blocks until onFill, then
   * completes. This prevents the child workflow from hanging the test.
   */
  public static final class RecordingPositionWorkflowImpl implements PositionWorkflow {

    static final Map<String, PositionWorkflowInput> STARTED = new ConcurrentHashMap<>();
    static final Map<String, FillSignalPayload> FILLS = new ConcurrentHashMap<>();

    @Override
    public String run(PositionWorkflowInput input) {
      STARTED.put(Workflow.getInfo().getWorkflowId(), input);
      Workflow.await(() -> FILLS.containsKey(Workflow.getInfo().getWorkflowId()));
      return input.getEntrySignalId();
    }

    @Override
    public void onFill(FillSignalPayload event) {
      FILLS.put(Workflow.getInfo().getWorkflowId(), event);
    }

    @Override
    public void partialExit(com.ohmytradeagent.contract.PartialExitRequest req) {}

    @Override
    public void armChandelier(com.ohmytradeagent.contract.ArmChandelierPayload payload) {}

    @Override
    public void chandelierTick(com.ohmytradeagent.contract.PremiumTick tick) {}

    @Override
    public void riskBreach(com.ohmytradeagent.contract.RiskBreachPayload payload) {}

    @Override
    public void supersede(String correctedSignalId, String correctedOcc) {}

    @Override
    public TrailingState trailingState() {
      return null;
    }

    @Override
    public PositionState positionState() {
      return null;
    }

    @Override
    public ExitProximityView exitProximity() {
      return null;
    }

    @Override
    public void forceCloseValidator(com.ohmytradeagent.contract.ForceCloseRequest request) {}

    @Override
    public com.ohmytradeagent.contract.ForceCloseResult forceClose(
        com.ohmytradeagent.contract.ForceCloseRequest request) {
      return null;
    }

    @Override
    public void partialCloseValidator(com.ohmytradeagent.contract.PartialCloseRequest request) {}

    @Override
    public com.ohmytradeagent.contract.PartialCloseResult partialClose(
        com.ohmytradeagent.contract.PartialCloseRequest request) {
      return null;
    }

    @Override
    public void armTrailValidator(com.ohmytradeagent.contract.ArmTrailRequest request) {}

    @Override
    public com.ohmytradeagent.contract.ArmTrailResult armTrail(
        com.ohmytradeagent.contract.ArmTrailRequest request) {
      return null;
    }

    @Override
    public void correctBookedLotValidator(
        com.ohmytradeagent.contract.CorrectBookedLotRequest request) {}

    @Override
    public com.ohmytradeagent.contract.CorrectBookedLotResult correctBookedLot(
        com.ohmytradeagent.contract.CorrectBookedLotRequest request) {
      return null;
    }

    @Override
    public void disarmTrailValidator(com.ohmytradeagent.contract.DisarmTrailRequest request) {}

    @Override
    public com.ohmytradeagent.contract.DisarmTrailResult disarmTrail(
        com.ohmytradeagent.contract.DisarmTrailRequest request) {
      return null;
    }

    @Override
    public void setTargetValidator(com.ohmytradeagent.contract.SetTargetRequest request) {}

    @Override
    public com.ohmytradeagent.contract.SetTargetResult setTarget(
        com.ohmytradeagent.contract.SetTargetRequest request) {
      return null;
    }
  }
}
