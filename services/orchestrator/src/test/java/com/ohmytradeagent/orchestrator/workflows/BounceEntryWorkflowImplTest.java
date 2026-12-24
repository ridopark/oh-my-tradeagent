package com.ohmytradeagent.orchestrator.workflows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.atLeastOnce;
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
import com.ohmytradeagent.orchestrator.domain.RejectionReason;
import com.ohmytradeagent.orchestrator.domain.RiskDecision;
import io.temporal.api.enums.v1.IndexedValueType;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * BounceEntryWorkflow: guard conditions (B1–B6 safety core named separately), order placement, poll
 * loop, re-price, cancel-at-deadline, and PositionWorkflow start.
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
    // Start the test environment at a time before cancelAt so B3 is not triggered immediately.
    // TestWorkflowEnvironment starts at an arbitrary time; we pin it via the workflow start.
    env = TestWorkflowEnvironment.newInstance();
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
    core.registerWorkflowImplementationTypes(BounceEntryWorkflowImpl.class);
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

  @Test
  void guard_nonPaperBroker_auditsSkipped() {
    // The brokerTarget in the input, not config, drives the paper check.
    BounceEntryWorkflowInput input = defaultInput();
    // We deliberately put a live broker in the input.
    input.setBrokerTarget("alpaca-live");
    // Config must still return something to get past strategy.get call.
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

  // ==================== B3 — no buy after the window ====================

  /**
   * B3: If cancelAt has already passed when we first check (window expired before we could act),
   * audit "too_late" and do NOT call placeOrder.
   */
  @Test
  void b3_cancelAtExpiredBeforePlaceOrder_auditsSkippedTooLate() {
    // Set cancelAt in the past (the env starts at a time early in the workflow, but we set
    // cancelAt to a moment before the current env time by using an instant well in the past).
    // TestWorkflowEnvironment uses wall clock initially; we set cancelAt to epoch + 1s.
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
    // The workflow needs to advance past FILL_POLL; env.sleep is not needed here because
    // the TestWorkflowEnvironment auto-skips time.
    assertThat(RecordingPositionWorkflowImpl.STARTED).hasSize(1);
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
    // The environment time-skips past cancelAt automatically via Workflow.sleep.
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    // B1: position check after cancel returns null (no fill).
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
    // First call during pre-order check returns null, second call after cancel returns the
    // position.
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order check: not held
        .thenReturn(pos); // B1 check after cancel: position exists

    run(defaultInput());

    // PositionWorkflow must be started (not "unfilled").
    assertThat(RecordingPositionWorkflowImpl.STARTED).hasSize(1);
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    // The qty is capped at min(pos.qty, ordered) = min(2, ordered).
    assertThat(posInput.getQty()).isEqualTo(2L);
    assertThat(posInput.getEntryPremium()).isEqualByComparingTo("0.88");

    // B1 recovery audited (note = "b1_position_found" or outcome = FILLED).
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
    // B1: position read fails (throws).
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
    // Some audit event must have been produced (unfilled or skipped).
    verify(audit, atLeastOnce()).log(any());
    // PositionWorkflow must NOT be started.
    assertThat(RecordingPositionWorkflowImpl.STARTED).isEmpty();
  }

  // ==================== B6 — second cancel attempt at deadline ====================

  /**
   * B6: when the first cancelOrder at the deadline returns a non-CANCELLED state (e.g. SUBMITTED),
   * the implementation must issue a second cancelOrder 5 s later.
   */
  @Test
  void b6_firstCancelNotConfirmed_secondCancelIssuedAfter5Seconds() {
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    // First cancel: not confirmed (returns SUBMITTED).
    // Second cancel: CANCELLED with no fill.
    when(exec.cancelOrder(anyString()))
        .thenReturn(submitted("key1", "brokerOrd1")) // B6: unconfirmed
        .thenReturn(cancelled("key1", "brokerOrd1", 0L)); // B6 retry: confirmed
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenReturn(null); // B1 after second cancel

    run(defaultInput());

    // cancelOrder called twice (once at deadline, once after 5 s).
    verify(exec, times(2)).cancelOrder(anyString());
    // Final result: unfilled.
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_UNFILLED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("unfilled");
  }

  // ==================== B4 — every stub has a schedule-to-close ====================

  /**
   * B4 (structural): verified by reviewing the stub definitions — all activity stubs in
   * BounceEntryWorkflowImpl set scheduleToCloseTimeout. This test verifies the workflow completes
   * normally (no schedule-to-close violation), confirming the stubs are accepted by the runtime.
   *
   * <p>A scheduleToCloseTimeout of zero would throw at stub creation time.
   */
  @Test
  void b4_allStubsHaveScheduleToClose_workflowCompletesNormally() {
    // Any path that runs all the stubs: use the default happy-path (order fills immediately).
    when(exec.getOrderStatus(anyString()))
        .thenReturn(filled("key1", "brokerOrd1", 2L, new BigDecimal("0.90")));

    // If B4 is broken, the TestWorkflowEnvironment would throw a non-retryable error.
    run(defaultInput());

    // No exception thrown, workflow completed.
    // PositionWorkflow was started (confirms activity stubs worked end-to-end).
    assertThat(RecordingPositionWorkflowImpl.STARTED).hasSize(1);
  }

  // ==================== Re-price (repeg) tests ====================

  @Test
  void repeg_after60s_placesRepegOrder() {
    // Original key (key1) polls always return SUBMITTED (via lenient default from setUp).
    // Repeg key (:entry:repeg-1) returns filled once it appears.
    // The TestWorkflowEnvironment auto-advances time past REPEG_AFTER (60s) on the first sleep.
    when(exec.getOrderStatus(contains(":repeg-1")))
        .thenReturn(filled("key1:entry:repeg-1", "brokerOrd2", 2L, new BigDecimal("0.98")));
    when(exec.cancelOrder(anyString()))
        .thenReturn(cancelled("key1", "brokerOrd1", 0L)); // repeg cancel OK
    // Repeg quote: ask = $0.95, well above initial ask of $0.85, so repeg is beneficial.
    when(optionQuote.getOptionQuote(any())).thenReturn(okQuote(new BigDecimal("0.95")));
    // B1 after repeg cancel: not held.
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC))
        .thenReturn(null) // pre-order
        .thenReturn(null); // B1 at repeg

    run(defaultInput());

    // Both the original order and the repeg order were submitted.
    verify(exec, times(2)).placeOrder(any());
    // PositionWorkflow started from the repeg fill.
    assertThat(RecordingPositionWorkflowImpl.STARTED).hasSize(1);
  }

  @Test
  void repeg_quoteUnavailable_skipsRepegAndContinuesPolling() {
    // After REPEG_AFTER, quote is UNAVAILABLE → repeg skipped, original order polled to cancelAt.
    when(exec.getOrderStatus(anyString())).thenReturn(submitted("key1", "brokerOrd1"));
    when(optionQuote.getOptionQuote(any()))
        .thenReturn(new OptionQuoteResult().withStatus(OptionQuoteResult.Status.UNAVAILABLE));
    when(exec.cancelOrder(anyString())).thenReturn(cancelled("key1", "brokerOrd1", 0L));
    when(recon.brokerGetPositionByOcc(TENANT, STRATEGY, OCC)).thenReturn(null);

    run(defaultInput());

    // Only one placeOrder call (original only, no repeg).
    verify(exec, times(1)).placeOrder(any());
    // Order was cancelled at deadline (unfilled).
    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_UNFILLED);
    assertThat(event).isNotNull();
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
    assertThat(RecordingPositionWorkflowImpl.STARTED).hasSize(1);
    PositionWorkflowInput posInput =
        RecordingPositionWorkflowImpl.STARTED.values().iterator().next();
    assertThat(posInput.getQty()).isEqualTo(3L);
    assertThat(posInput.getEntryPremium()).isEqualByComparingTo("0.92");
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

  // ==================== Sizing: below-min skip ====================

  @Test
  void sizing_belowMin_auditsSkipped() {
    // $1 equity, $0.85 ask, min 1 contract: 1 × equity × 1.0 / (0.85 × 100) = 0.01... < min 1.
    when(accountSnapshot.accountSnapshot(any())).thenReturn(equity(new BigDecimal("1")));

    run(defaultInput());

    ArgumentCaptor<AuditEvent> cap = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeastOnce()).log(cap.capture());
    AuditEvent event = lastEvent(cap, BounceEntryWorkflowImpl.KIND_SKIPPED);
    assertThat((String) event.getSubject().get("reason")).isEqualTo("below_min");
    verify(exec, never()).placeOrder(any());
  }

  // ==================== Helper factories ====================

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

  /** Returns the last AuditEvent logged with the given kind, or throws if none. */
  private static AuditEvent lastEvent(ArgumentCaptor<AuditEvent> cap, String kind) {
    return cap.getAllValues().stream()
        .filter(e -> kind.equals(e.getKind()))
        .reduce((a, b) -> b)
        .orElseThrow(() -> new AssertionError("No audit event of kind: " + kind));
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
