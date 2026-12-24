package com.ohmytradeagent.orchestrator.workflows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.AuditEvent;
import com.ohmytradeagent.contract.FillSignalPayload;
import com.ohmytradeagent.contract.ForceCloseRequest;
import com.ohmytradeagent.contract.OptionQuoteResult;
import com.ohmytradeagent.contract.OrderIntent;
import com.ohmytradeagent.contract.OrderIntentResult;
import com.ohmytradeagent.contract.PositionWorkflowInput;
import com.ohmytradeagent.contract.SubscribePremiumResult;
import com.ohmytradeagent.orchestrator.activities.AuditActivities;
import com.ohmytradeagent.orchestrator.activities.ExecActivities;
import com.ohmytradeagent.orchestrator.activities.GetOptionQuoteActivity;
import com.ohmytradeagent.orchestrator.activities.MarketCalendarActivities;
import com.ohmytradeagent.orchestrator.activities.SubscribePremiumActivity;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.WorkflowStub;
import io.temporal.testing.TestEnvironmentOptions;
import io.temporal.testing.TestWorkflowEnvironment;
import io.temporal.worker.Worker;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * PLAN-2026-12-23 Phase 2: PositionWorkflowImpl next-session-exit timer behaviour.
 *
 * <p>These tests directly set {@code scheduled_exit_at} on the input (bypassing
 * AdoptionWorkflowImpl) so the timer arm is verified in isolation. The virtual clock is advanced
 * via {@code env.sleep()} so the timer fires deterministically without real-time waits.
 */
class PositionWorkflowNextSessionExitTest {

  private static final String CORE_QUEUE = "orchestrator-core";

  /** A future-expiry OCC (now+2yr) so the expiry-day self-close guard never fires. */
  private static final String FUTURE_OCC_SYMBOL =
      "NVDA  "
          + LocalDate.now(ZoneId.of("America/New_York"))
              .plusYears(2)
              .format(DateTimeFormatter.ofPattern("yyMMdd"))
          + "C00140000";

  private static final long WAIT_DEADLINE_MS = 50_000L;
  private static final long POLL_INTERVAL_MS = 25L;

  private TestWorkflowEnvironment env;
  private AuditActivities audit;
  private ExecActivities exec;
  private MarketCalendarActivities calendar;
  private SubscribePremiumActivity marketData;
  private GetOptionQuoteActivity optionQuote;

  @BeforeEach
  void setUp() {
    env = TestWorkflowEnvironment.newInstance();
    Worker coreWorker = env.newWorker(CORE_QUEUE);
    coreWorker.registerWorkflowImplementationTypes(PositionWorkflowImpl.class);

    audit = Mockito.mock(AuditActivities.class);
    calendar = Mockito.mock(MarketCalendarActivities.class);
    exec = Mockito.mock(ExecActivities.class);
    marketData = Mockito.mock(SubscribePremiumActivity.class);
    optionQuote = Mockito.mock(GetOptionQuoteActivity.class);

    // No EOD/expiry pressure in these tests.
    when(calendar.durationUntilEodEt()).thenReturn(Duration.ofHours(8));
    when(calendar.durationUntilExpiryCloseEt(any(), any())).thenReturn(Duration.ZERO);
    when(calendar.durationUntilExpiryFlattenEt(
            any(), org.mockito.ArgumentMatchers.anyLong(), any()))
        .thenReturn(Duration.ZERO);
    when(marketData.subscribePremium(any())).thenReturn(subscribedResult());
    // Bounded flatten needs a live bid (plan-2A R-AA-2/R-AA-3).
    when(optionQuote.getOptionQuote(any()))
        .thenReturn(
            quoteOk(new BigDecimal("2.50"), new BigDecimal("2.55"), new BigDecimal("2.60")));

    coreWorker.registerActivitiesImplementations(audit, calendar);
    Worker brokerWorker = env.newWorker(CopytradeSignalWorkflowImpl.EXEC_TASK_QUEUE_ALPACA_PAPER);
    brokerWorker.registerActivitiesImplementations(exec);
    Worker mdWorker = env.newWorker(PositionWorkflowImpl.MARKET_DATA_TASK_QUEUE);
    mdWorker.registerActivitiesImplementations(marketData, optionQuote);

    env.start();
  }

  @AfterEach
  void tearDown() {
    env.close();
  }

  // ------------------------------------------------------------------ happy path

  /**
   * PLAN-2026-12-23 Phase 2 success checklist item 1: a next-session-exit timer fires after the
   * entry fill is confirmed, flattens with reason=next_session, and the workflow completes.
   *
   * <p>The virtual clock is advanced via {@code env.sleep} past {@code scheduled_exit_at}; the
   * timer fires, the main loop breaks, {@code flattenRemaining("next_session")} runs, a fill signal
   * confirms the sale, and the workflow returns its own ID.
   */
  @Test
  void nextSessionTimer_firesAfterEntry_flattensAndCompletes() throws Exception {
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    // Set scheduled_exit_at = now + 500ms (small so env.sleep easily covers it).
    // The env's virtual clock starts at approximately wall-clock time, so Instant.now() is a safe
    // approximation of Workflow.currentTimeMillis() at workflow-start.
    Instant sellAt = Instant.now().plusMillis(500);

    PositionWorkflowInput in = futureInput(3L);
    in.setScheduledExitAt(sellAt.toString());
    // exit_floor_abs=0.05 makes the bounded flatten place a real LIMIT (not a market fallback).
    in.setExitFloorAbs(new BigDecimal("0.05"));

    PositionWorkflow stub = newStub("wf-next-session-happy");
    WorkflowStub.fromTyped(stub).start(in);

    // Confirm entry.
    stub.onFill(fill("brk-entry", 3L, new BigDecimal("2.30")));

    // Advance virtual time past the sell instant; the timer fires → nextSessionFired = true →
    // main loop breaks → flattenRemaining("next_session") places a bounded SELL.
    env.sleep(Duration.ofSeconds(2));
    waitForPlaceOrderCount(1);

    // Verify the placed order is a SELL of the whole lot.
    ArgumentCaptor<OrderIntent> captor = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, atLeastOnce()).placeOrder(captor.capture());
    List<OrderIntent> sells =
        captor.getAllValues().stream()
            .filter(o -> OrderIntent.Side.SELL.equals(o.getSide()))
            .toList();
    assertThat(sells).as("at least one SELL placed by next-session flatten").isNotEmpty();
    OrderIntent sell = sells.get(0);
    assertThat(sell.getQty()).as("full lot (3) sold").isEqualTo(3L);
    assertThat(sell.getLimitPrice()).as("bounded limit (non-null)").isNotNull();
    // Intent key ends with :exit:flatten-next_session
    assertThat(sell.getIntentKey()).as("intent key suffix").contains(":exit:flatten-next_session");

    // Confirm the flatten fill → workflow completes.
    stub.onFill(fill("brk-flatten", 3L, new BigDecimal("2.50")));

    String result = WorkflowStub.fromTyped(stub).getResult(String.class);
    assertThat(result).isEqualTo("wf-next-session-happy");

    // Audit: NextSessionFlattenRequested then NextSessionFlattened.
    AuditEvent requested = captureKind("NextSessionFlattenRequested");
    assertThat(asLong(requested.getSubject().get("remaining_qty"))).isEqualTo(3L);
    captureKind("NextSessionFlattened");
    captureKind("PositionClosed");
  }

  /**
   * PLAN-2026-12-23 Phase 2 success checklist item 2 (due-now case): when {@code scheduled_exit_at}
   * has ALREADY PASSED at workflow start (remaining &lt;= 0), {@code nextSessionFired} is set
   * immediately, and the workflow flattens right after the first fill confirms — no timer arm.
   *
   * <p>No {@code env.sleep} is needed here: the timer fires synchronously in the timer-arm block.
   */
  @Test
  void nextSessionTimer_dueNow_flattensRightAfterFill() throws Exception {
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    // scheduled_exit_at in the past → remaining <= 0 → fire immediately.
    Instant sellAt = Instant.now().minusSeconds(60);

    PositionWorkflowInput in = futureInput(2L);
    in.setScheduledExitAt(sellAt.toString());

    PositionWorkflow stub = newStub("wf-next-session-due-now");
    WorkflowStub.fromTyped(stub).start(in);

    // The timer arm block sets nextSessionFired = true immediately. The first-fill await is NOT
    // affected; it blocks until the fill arrives. After this onFill the first-fill await unblocks,
    // remainingQty = 2, main loop starts and immediately breaks (nextSessionFired = true).
    stub.onFill(fill("brk-entry", 2L, new BigDecimal("2.30")));

    waitForPlaceOrderCount(1);

    // Only the actually-filled qty (2) should be sold — never more than was filled.
    ArgumentCaptor<OrderIntent> captor = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, atLeastOnce()).placeOrder(captor.capture());
    List<OrderIntent> sells =
        captor.getAllValues().stream()
            .filter(o -> OrderIntent.Side.SELL.equals(o.getSide()))
            .toList();
    assertThat(sells).isNotEmpty();
    assertThat(sells.get(0).getQty()).as("sells only what was filled").isEqualTo(2L);

    stub.onFill(fill("brk-flatten", 2L, new BigDecimal("2.50")));
    WorkflowStub.fromTyped(stub).getResult(String.class);

    captureKind("NextSessionFlattenRequested");
    captureKind("NextSessionFlattened");
  }

  // ------------------------------------------------------------------ null field: no regression

  /**
   * PLAN-2026-12-23 Phase 2 success checklist item 5 (null field — live-money safety): when {@code
   * scheduled_exit_at} is null, NO new timer is armed, and the workflow behaves exactly as before
   * (EOD timer drives the flatten).
   *
   * <p>The only new Temporal command on this history is the {@code
   * getVersion(VERSION_NEXT_SESSION_EXIT)} marker, which resolves to DEFAULT_VERSION for a
   * null-field lot and records no timer command.
   */
  @Test
  void nullScheduledExitAt_noNextSessionTimer_eodPathUnchanged() throws Exception {
    when(calendar.durationUntilEodEt()).thenReturn(Duration.ofMillis(100));
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    PositionWorkflowInput in = futureInput(1L);
    in.setScheduledExitAt(null); // explicitly null — the default
    in.setEodForceFlatten(Boolean.TRUE);

    PositionWorkflow stub = newStub("wf-no-next-session");
    WorkflowStub.fromTyped(stub).start(in);
    stub.onFill(fill("brk-entry", 1L, new BigDecimal("2.30")));

    // EOD timer fires normally (no next-session involvement).
    env.sleep(Duration.ofSeconds(1));
    waitForPlaceOrderCount(1);

    stub.onFill(fill("brk-flatten", 1L, new BigDecimal("2.50")));
    WorkflowStub.fromTyped(stub).getResult(String.class);

    captureKind("EodForceFlattenRequested");
    captureKind("EodForceFlattened");
    // No next-session kinds emitted.
    assertThat(captureAll("NextSessionFlattenRequested"))
        .as("no next-session audit on null field")
        .isEmpty();
  }

  // ------------------------------------------------------------------ malformed field: no crash

  /**
   * PLAN-2026-12-23 Phase 2: a malformed {@code scheduled_exit_at} must not crash the position. The
   * workflow audits the parse failure (NextSessionMalformedInstant), leaves all other timers in
   * charge, and completes normally via the EOD path.
   */
  @Test
  void malformedScheduledExitAt_auditsAndContinues_eodFlattens() throws Exception {
    when(calendar.durationUntilEodEt()).thenReturn(Duration.ofMillis(100));
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    PositionWorkflowInput in = futureInput(1L);
    in.setScheduledExitAt("not-a-valid-instant");
    in.setEodForceFlatten(Boolean.TRUE);

    PositionWorkflow stub = newStub("wf-malformed-exit-at");
    WorkflowStub.fromTyped(stub).start(in);
    stub.onFill(fill("brk-entry", 1L, new BigDecimal("2.30")));

    env.sleep(Duration.ofSeconds(1));
    waitForPlaceOrderCount(1);

    stub.onFill(fill("brk-flatten", 1L, new BigDecimal("2.50")));
    WorkflowStub.fromTyped(stub).getResult(String.class);

    // Malformed instant was audited.
    AuditEvent malformed = captureKind("NextSessionMalformedInstant");
    assertThat(malformed.getSubject().get("scheduled_exit_at")).isEqualTo("not-a-valid-instant");

    // EOD still drove the flatten.
    captureKind("EodForceFlattenRequested");
    captureKind("EodForceFlattened");
  }

  // ------------------------------------------------------------------ operator pre-empts

  /**
   * PLAN-2026-12-23 Phase 2: an operator force-close before the timer fires completes the workflow
   * before the timer fires — no second sell happens.
   *
   * <p>The force-close sets {@code closeReason} and drives a flatten independently of {@code
   * nextSessionFired}. The workflow terminates before the next-session timer can fire.
   */
  @Test
  void operatorForceClose_beforeTimer_noDoubleFlat() throws Exception {
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    // scheduled_exit_at far enough in the future that the timer won't fire in this test.
    Instant sellAt = Instant.now().plusSeconds(300);

    PositionWorkflowInput in = futureInput(2L);
    in.setScheduledExitAt(sellAt.toString());

    PositionWorkflow stub = newStub("wf-force-close-before-timer");
    WorkflowStub.fromTyped(stub).start(in);
    stub.onFill(fill("brk-entry", 2L, new BigDecimal("2.30")));

    // Operator force-close while timer is still pending.
    ForceCloseRequest fcReq = new ForceCloseRequest();
    fcReq.setSchemaVersion(1L);
    fcReq.setOperatorId("ops-1");
    fcReq.setReason("test force-close before timer");
    @SuppressWarnings("unused")
    var ignored = stub.forceClose(fcReq);

    waitForPlaceOrderCount(1);
    stub.onFill(fill("brk-flatten", 2L, new BigDecimal("2.50")));
    WorkflowStub.fromTyped(stub).getResult(String.class);

    // Exactly one flatten order placed (the force-close, not the timer).
    verify(exec, org.mockito.Mockito.times(1)).placeOrder(any());
    // No next-session kinds emitted — force-close completed before the timer fired.
    assertThat(captureAll("NextSessionFlattenRequested"))
        .as("no next-session audit when force-close beat the timer")
        .isEmpty();
  }

  // ------------------------------------------------------------------ Finding 5: pinned
  // Friday→Monday

  /**
   * PLAN-2026-12-23 Fix Round 2: virtual clock pinned to Friday 2027-01-08 15:56 ET;
   * scheduled_exit_at = 2027-01-11T14:45:00Z (Monday 09:45 ET). Time-skipping is ON (default) so
   * env.sleep advances virtual time instantly — no wall-clock waits on CI. The 65h49m Friday→Monday
   * gap is traversed by two env.sleep calls:
   *
   * <ul>
   *   <li>65h48m → virtual clock reaches 09:44 ET Monday → timer not yet fired → no SELL;
   *   <li>+2m → virtual clock reaches 09:46 ET Monday → timer fires → exactly one SELL.
   * </ul>
   *
   * <p>eod_force_flatten=false and expiry timers mocked to ZERO so only the next-session timer
   * arms. Interference would show as a spurious SELL before the 09:45 ET mark.
   */
  @Test
  void nextSessionTimer_fridayToMonday_noSellBeforeMonday() throws Exception {
    Instant pinnedFriday = Instant.parse("2027-01-08T20:56:00Z"); // Friday 15:56 ET
    Instant exitAt = Instant.parse("2027-01-11T14:45:00Z"); // Monday 09:45 ET = +65h49m

    when(exec.placeOrder(any())).thenReturn(submittedResult());

    // Create a fresh env with the virtual clock pinned to Friday 15:56 ET.
    // Time-skipping is ON (default) so env.sleep advances virtual time instantly.
    TestWorkflowEnvironment pinnedEnv =
        TestWorkflowEnvironment.newInstance(
            TestEnvironmentOptions.newBuilder().setInitialTime(pinnedFriday).build());
    Worker coreWorker = pinnedEnv.newWorker(CORE_QUEUE);
    coreWorker.registerWorkflowImplementationTypes(PositionWorkflowImpl.class);
    coreWorker.registerActivitiesImplementations(audit, calendar);
    Worker brokerWorker =
        pinnedEnv.newWorker(CopytradeSignalWorkflowImpl.EXEC_TASK_QUEUE_ALPACA_PAPER);
    brokerWorker.registerActivitiesImplementations(exec);
    Worker mdWorker = pinnedEnv.newWorker(PositionWorkflowImpl.MARKET_DATA_TASK_QUEUE);
    mdWorker.registerActivitiesImplementations(marketData, optionQuote);
    pinnedEnv.start();

    try {
      PositionWorkflowInput in = futureInput(5L);
      in.setScheduledExitAt(exitAt.toString());
      in.setEodForceFlatten(Boolean.FALSE); // EOD timer does not arm
      in.setExitFloorAbs(new BigDecimal("0.05"));

      PositionWorkflow stub =
          pinnedEnv
              .getWorkflowClient()
              .newWorkflowStub(
                  PositionWorkflow.class,
                  WorkflowOptions.newBuilder()
                      .setTaskQueue(CORE_QUEUE)
                      .setWorkflowId("wf-friday-to-monday")
                      .build());

      // Start ASYNC — do NOT call getResult before assertions.
      WorkflowStub.fromTyped(stub).start(in);
      stub.onFill(fill("brk-entry", 5L, new BigDecimal("2.30")));

      // Wait until PositionEntered is audited so the fill has been processed and the
      // next-session timer (65h49m from pinnedFriday) is registered before we advance virtual time.
      long fillDeadline = System.currentTimeMillis() + WAIT_DEADLINE_MS;
      while (System.currentTimeMillis() < fillDeadline) {
        ArgumentCaptor<AuditEvent> ac = ArgumentCaptor.forClass(AuditEvent.class);
        verify(audit, atLeast(0)).log(ac.capture());
        if (ac.getAllValues().stream().anyMatch(e -> "PositionEntered".equals(e.getKind()))) break;
        Thread.sleep(POLL_INTERVAL_MS);
      }

      // Advance virtual time to Monday 09:44 ET (1 minute before the exit at 09:45 ET).
      // pinnedFriday + 65h48m = 2027-01-11T14:44:00Z — the 65h49m timer has NOT yet fired.
      pinnedEnv.sleep(Duration.ofHours(65).plusMinutes(48));
      Mockito.verify(exec, Mockito.never())
          .placeOrder(Mockito.argThat(o -> OrderIntent.Side.SELL.equals(o.getSide())));

      // Advance 2 more minutes (total 65h50m = 2027-01-11T14:46:00Z, Monday 09:46 ET).
      // The 65h49m timer fires during this sleep — virtual clock when it fires = Monday 09:45 ET.
      pinnedEnv.sleep(Duration.ofMinutes(2));

      // Wait for the SELL (workflow activities run on background threads).
      long sellDeadline = System.currentTimeMillis() + WAIT_DEADLINE_MS;
      while (System.currentTimeMillis() < sellDeadline) {
        try {
          ArgumentCaptor<OrderIntent> c = ArgumentCaptor.forClass(OrderIntent.class);
          Mockito.verify(exec, Mockito.atLeastOnce()).placeOrder(c.capture());
          if (c.getAllValues().stream().anyMatch(o -> OrderIntent.Side.SELL.equals(o.getSide()))) {
            break;
          }
        } catch (AssertionError ignored) {
          // ignore
        }
        Thread.sleep(POLL_INTERVAL_MS);
      }

      ArgumentCaptor<OrderIntent> captor = ArgumentCaptor.forClass(OrderIntent.class);
      Mockito.verify(exec, Mockito.atLeastOnce()).placeOrder(captor.capture());
      List<OrderIntent> sells =
          captor.getAllValues().stream()
              .filter(o -> OrderIntent.Side.SELL.equals(o.getSide()))
              .toList();
      // Proof that clock was Monday 09:45–09:46 ET: slept 65h48m with no SELL, slept +2m and
      // got a SELL; the timer was set for 65h49m from pinnedFriday = 2027-01-11T14:45:00Z.
      assertThat(sells).as("exactly one SELL of the whole lot").hasSize(1);
      assertThat(sells.get(0).getQty()).as("full lot (5) sold").isEqualTo(5L);
    } finally {
      pinnedEnv.close();
    }
  }

  // ------------------------------------------------------------------ Finding 6a:
  // limit-then-market

  /**
   * PLAN-2026-12-23 Fix Round 1 Finding 6a: with {@code exit_market_fallback_secs=30}, when only 2
   * of 5 fill on the initial limit order and the 30-second market-fallback timeout fires, the
   * workflow cancels the resting limit and places a market SELL for the remaining 3.
   *
   * <p>Timeline (virtual): timer fires → limit for 5 placed → partial fill (2) → 30s timeout →
   * cancel → market order for 3 → fill → PositionClosed.
   */
  @Test
  void nextSessionTimer_limitPartialFill_thenMarketForResidue() throws Exception {
    when(exec.cancelOrder(any())).thenReturn(cancelledResult());
    when(exec.getOrderStatus(any())).thenReturn(cancelledResult());
    when(calendar.isMarketOpen()).thenReturn(true);
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    Instant sellAt = Instant.now().plusMillis(100);
    PositionWorkflowInput in = futureInput(5L);
    in.setScheduledExitAt(sellAt.toString());
    in.setExitFloorAbs(new BigDecimal("0.05"));
    in.setExitMarketFallbackSecs(30L); // 30 virtual seconds

    PositionWorkflow stub = newStub("wf-limit-then-market");
    WorkflowStub.fromTyped(stub).start(in);
    stub.onFill(fill("brk-entry", 5L, new BigDecimal("2.30")));

    // Advance past the next-session timer (100ms) + partial fill window (< 30s).
    env.sleep(Duration.ofSeconds(2));
    waitForPlaceOrderCount(1); // limit order placed

    // Send partial fill: 2 of 5 — booked immediately via onFill before the market fallback.
    stub.onFill(fill("brk-limit-partial", 2L, new BigDecimal("2.50")));

    // Advance past the 30-second market-fallback timer — cancel then market order.
    env.sleep(Duration.ofSeconds(31));
    waitForPlaceOrderCount(2); // market order placed for the residual 3

    // Confirm the market fill.
    stub.onFill(fill("brk-market", 3L, new BigDecimal("2.48")));

    WorkflowStub.fromTyped(stub).getResult(String.class);

    ArgumentCaptor<OrderIntent> captor = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, atLeastOnce()).placeOrder(captor.capture());
    List<OrderIntent> sells =
        captor.getAllValues().stream()
            .filter(o -> OrderIntent.Side.SELL.equals(o.getSide()))
            .toList();
    assertThat(sells).as("two SELL orders placed (limit + market)").hasSizeGreaterThanOrEqualTo(2);

    // Last sell is the market order for the residual.
    OrderIntent marketOrder = sells.get(sells.size() - 1);
    assertThat(marketOrder.getLimitPrice()).as("market order has null limitPrice").isNull();
    assertThat(marketOrder.getQty()).as("market order sells remaining 3").isEqualTo(3L);

    // Audit: FlattenMarketFallback emitted after the limit cancel.
    captureKind("FlattenMarketFallback");
    captureKind("NextSessionFlattened");
    captureKind("PositionClosed");
  }

  // ------------------------------------------------------------------ Finding 6b: market closed

  /**
   * PLAN-2026-12-23 Fix Round 2: when the next-session-exit timer fires and the market is closed,
   * the lot is NOT lost. The workflow arms the retry timer ({@code durationUntilNextRthOpenEt}),
   * retries the flatten once the market reopens, and the lot is sold exactly once.
   *
   * <p>Uses the default env (time-skipping ON) with virtual durations chosen so the sleep lands
   * between the retry timer firing and limit #2's TTL, keeping the sell count at exactly 2:
   *
   * <ul>
   *   <li>next-session timer: 500ms;
   *   <li>limit TTL (exit_market_fallback_secs): 10 minutes;
   *   <li>retry timer (durationUntilNextRthOpenEt): 17 hours;
   *   <li>limit #2's TTL fires at ~17h+20min; sleep at 17h+15min clears the retry, not limit #2.
   * </ul>
   *
   * <p>Timeline: timer(500ms) → limit #1 placed → limit TTL(10m) → cancel → isMarketOpen()=false →
   * retry timer(17h) fires at ~17h10min → FlattenRetryScheduled → limit #2 placed → fill arrives
   * before limit #2's TTL at ~17h20min → PositionClosed.
   */
  @Test
  void nextSessionTimer_marketClosed_retriesAtNextOpen() throws Exception {
    // Cancel returns CANCELLED with no fill (order never executed — market was closed).
    when(exec.cancelOrder(any())).thenReturn(cancelledResult());
    when(exec.getOrderStatus(any())).thenReturn(cancelledResult());
    // First flatten: market is closed. Retry flatten: market is open.
    when(calendar.isMarketOpen()).thenReturn(false, true);
    // Realistic 17-hour next-open duration; virtual time advances instantly with time-skipping ON.
    when(calendar.durationUntilNextRthOpenEt()).thenReturn(Duration.ofHours(17));
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    Instant sellAt = Instant.now().plusMillis(500);
    PositionWorkflowInput in = futureInput(5L);
    in.setScheduledExitAt(sellAt.toString());
    in.setExitFloorAbs(new BigDecimal("0.05"));
    // 10-minute TTL: limit #1 fires at ~10min; retry at 17h fires at ~17h10min;
    // limit #2's TTL at ~17h20min. Sleep at 17h+15min clears the retry but not limit #2's TTL.
    in.setExitMarketFallbackSecs(600L);

    PositionWorkflow stub = newStub("wf-market-closed-retry");
    WorkflowStub.fromTyped(stub).start(in);
    stub.onFill(fill("brk-entry", 5L, new BigDecimal("2.30")));

    // Advance virtual time past: ~500ms (next-session) + ~600s (limit #1 TTL) + 17h (retry timer).
    // Sleep ends at ~17h15min, between retry firing (~17h10min) and limit #2's TTL (~17h20min):
    //   limit #1 placed → TTL at ~10min → cancel → isMarketOpen()=false → retry timer at 17h →
    //   fires at ~17h10min → FlattenRetryScheduled → limit #2 placed.
    env.sleep(Duration.ofHours(17).plusMinutes(15));
    waitForPlaceOrderCount(2);

    // Confirm the retry fill — arrives before limit #2's TTL at ~17h20min.
    stub.onFill(fill("brk-retry-fill", 5L, new BigDecimal("2.48")));
    WorkflowStub.fromTyped(stub).getResult(String.class);

    // Audit trail confirms the overnight-hold + retry path.
    captureKind("FlattenRetryScheduled");
    captureKind("NextSessionFlattened");
    captureKind("PositionClosed");

    // Exactly 2 SELL orders: the market-closed limit and the successful retry limit.
    ArgumentCaptor<OrderIntent> captor = ArgumentCaptor.forClass(OrderIntent.class);
    Mockito.verify(exec, Mockito.atLeastOnce()).placeOrder(captor.capture());
    long sellCount =
        captor.getAllValues().stream()
            .filter(o -> OrderIntent.Side.SELL.equals(o.getSide()))
            .count();
    assertThat(sellCount).as("exactly 2 SELL orders: market-closed + retry").isEqualTo(2L);
  }

  // ------------------------------------------------------------------ Finding 6c: partial entry
  // fill

  /**
   * PLAN-2026-12-23 Fix Round 1 Finding 6c: when {@code scheduled_exit_at} is already in the past
   * ("due now") and the entry fill is PARTIAL (3 of 10 filled), the flatten sells only the 3 that
   * actually filled — never the full 10.
   *
   * <p>This guards against the risk that "due-now" takes remainingQty from {@code input.qty} (10)
   * rather than from {@code firstFilledQty} (3).
   */
  @Test
  void nextSessionTimer_dueNow_partialEntryFill_sellsOnlyFilled() throws Exception {
    when(exec.placeOrder(any())).thenReturn(submittedResult());

    // scheduled_exit_at in the past → "due now" → nextSessionFired immediately.
    Instant sellAt = Instant.now().minusSeconds(60);
    PositionWorkflowInput in = futureInput(10L); // input qty = 10
    in.setScheduledExitAt(sellAt.toString());

    PositionWorkflow stub = newStub("wf-due-now-partial-entry");
    WorkflowStub.fromTyped(stub).start(in);

    // Only 3 of 10 fill (partial entry). remainingQty = firstFilledQty = 3.
    stub.onFill(fill("brk-entry", 3L, new BigDecimal("2.30")));

    waitForPlaceOrderCount(1);

    ArgumentCaptor<OrderIntent> captor = ArgumentCaptor.forClass(OrderIntent.class);
    verify(exec, atLeastOnce()).placeOrder(captor.capture());
    List<OrderIntent> sells =
        captor.getAllValues().stream()
            .filter(o -> OrderIntent.Side.SELL.equals(o.getSide()))
            .toList();
    assertThat(sells).as("SELL placed for the partial fill").isNotEmpty();
    assertThat(sells.get(0).getQty())
        .as("sells only the 3 that filled, not the full input qty of 10")
        .isEqualTo(3L);

    stub.onFill(fill("brk-flatten", 3L, new BigDecimal("2.50")));
    WorkflowStub.fromTyped(stub).getResult(String.class);

    captureKind("NextSessionFlattenRequested");
    captureKind("NextSessionFlattened");
  }

  // ------------------------------------------------------------------ fixture helpers

  private PositionWorkflow newStub(String workflowId) {
    return env.getWorkflowClient()
        .newWorkflowStub(
            PositionWorkflow.class,
            WorkflowOptions.newBuilder()
                .setTaskQueue(CORE_QUEUE)
                .setWorkflowId(workflowId)
                .build());
  }

  private PositionWorkflowInput futureInput(long qty) {
    PositionWorkflowInput in = new PositionWorkflowInput();
    in.setSchemaVersion(1L);
    in.setTenantId("dev");
    in.setStrategyId("copytrade-v1");
    in.setEntrySignalId("entry-1");
    in.setContractSymbol(FUTURE_OCC_SYMBOL);
    in.setQty(qty);
    in.setEntryPremium(new BigDecimal("2.30"));
    return in;
  }

  private static FillSignalPayload fill(String brokerOrderId, long qty, BigDecimal avg) {
    return new FillSignalPayload()
        .withBrokerOrderId(brokerOrderId)
        .withFilledQty(qty)
        .withAvgFillPrice(avg)
        .withFilledAt(OffsetDateTime.now());
  }

  private OrderIntentResult submittedResult() {
    OrderIntentResult r = new OrderIntentResult();
    r.setSchemaVersion(1L);
    r.setIntentKey("exit-key");
    r.setBrokerOrderId("brk-exit");
    r.setState(OrderIntentResult.State.SUBMITTED);
    r.setLastStateAt(OffsetDateTime.now());
    return r;
  }

  private static SubscribePremiumResult subscribedResult() {
    SubscribePremiumResult r = new SubscribePremiumResult();
    r.setSchemaVersion(1L);
    r.setSubscriptionId("sub-test");
    r.setSubscribedAt(OffsetDateTime.now());
    r.setStatus(SubscribePremiumResult.Status.SUBSCRIBED);
    return r;
  }

  private static OptionQuoteResult quoteOk(BigDecimal bid, BigDecimal mid, BigDecimal ask) {
    OptionQuoteResult r = new OptionQuoteResult();
    r.setSchemaVersion(1L);
    r.setContractSymbol(FUTURE_OCC_SYMBOL);
    r.setBid(bid);
    r.setMid(mid);
    r.setAsk(ask);
    r.setRetrievedAt(OffsetDateTime.now());
    r.setStatus(OptionQuoteResult.Status.OK);
    return r;
  }

  private void waitForPlaceOrderCount(int n) throws InterruptedException {
    long deadline = System.currentTimeMillis() + WAIT_DEADLINE_MS;
    while (System.currentTimeMillis() < deadline) {
      try {
        verify(exec, org.mockito.Mockito.times(n)).placeOrder(any());
        return;
      } catch (AssertionError ignored) {
        Thread.sleep(POLL_INTERVAL_MS);
      }
    }
    verify(exec, org.mockito.Mockito.times(n)).placeOrder(any());
  }

  private AuditEvent captureKind(String kind) {
    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeast(0)).log(captor.capture());
    return captor.getAllValues().stream()
        .filter(e -> kind.equals(e.getKind()))
        .reduce((a, b) -> b)
        .orElseThrow(
            () ->
                new AssertionError(
                    "no audit event with kind=" + kind + "; observed=" + observedKinds()));
  }

  private List<AuditEvent> captureAll(String kind) {
    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeast(0)).log(captor.capture());
    return captor.getAllValues().stream().filter(e -> kind.equals(e.getKind())).toList();
  }

  private List<String> observedKinds() {
    ArgumentCaptor<AuditEvent> captor = ArgumentCaptor.forClass(AuditEvent.class);
    verify(audit, atLeast(0)).log(captor.capture());
    return captor.getAllValues().stream().map(AuditEvent::getKind).toList();
  }

  private static long asLong(Object o) {
    if (o instanceof Number n) return n.longValue();
    throw new AssertionError("expected Number, got " + o);
  }

  /**
   * Returns an {@link OrderIntentResult} in state {@code CANCELLED} with no fill (filledQty null).
   * Used to simulate a cancel-confirmed-but-unfilled order (e.g. the broker closed it without
   * executing, as occurs when the market is closed).
   */
  private OrderIntentResult cancelledResult() {
    OrderIntentResult r = new OrderIntentResult();
    r.setSchemaVersion(1L);
    r.setIntentKey("cancel-key");
    r.setBrokerOrderId("brk-cancel");
    r.setState(OrderIntentResult.State.CANCELLED);
    r.setLastStateAt(OffsetDateTime.now());
    return r;
  }
}
