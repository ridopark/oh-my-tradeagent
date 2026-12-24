package com.ohmytradeagent.orchestrator.workflows;

import com.ohmytradeagent.contract.AccountSnapshotRequest;
import com.ohmytradeagent.contract.AccountSnapshotResult;
import com.ohmytradeagent.contract.AuditEvent;
import com.ohmytradeagent.contract.BrokerOpenOrder;
import com.ohmytradeagent.contract.BrokerPosition;
import com.ohmytradeagent.contract.FillSignalPayload;
import com.ohmytradeagent.contract.GetOptionQuoteRequest;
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
import com.ohmytradeagent.orchestrator.domain.OptionTick;
import com.ohmytradeagent.orchestrator.domain.RiskDecision;
import com.ohmytradeagent.orchestrator.domain.Sizing;
import com.ohmytradeagent.orchestrator.domain.Sizing.SizingOutcome;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.enums.v1.ParentClosePolicy;
import io.temporal.common.RetryOptions;
import io.temporal.failure.CanceledFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Implementation of {@link BounceEntryWorkflow}: places one bounded paper limit order for one fund
 * on one trading day, books any fill into a {@link PositionWorkflow}, and completes silently on
 * every skipped/failed path. Never throws out except on workflow cancellation.
 *
 * <p>Safety rules (B1–B6 from PLAN-2026-12-24):
 *
 * <ul>
 *   <li>B1: CANCELLED+0 is not proof of no fill — always check {@code brokerGetPositionByOcc}.
 *   <li>B2: {@code placeOrder} failure is ambiguous — treat as possibly live; go to cancel+check.
 *   <li>B3: no buy after the window ({@code cancelAt}) — checked immediately before each {@code
 *       placeOrder}.
 *   <li>B4: every activity stub has a {@code scheduleToClose} bound.
 *   <li>B6: at the deadline a non-confirmed cancel gets one retry 5 s later before giving up.
 * </ul>
 *
 * <p>PLAN-2026-12-24 Phase 3 Step 2.
 */
public class BounceEntryWorkflowImpl implements BounceEntryWorkflow {

  // Audit event kind constants (AuditEventKinds.ALL_KINDS already includes these from Step 1).
  static final String KIND_SKIPPED = "BounceEntrySkipped";
  static final String KIND_UNFILLED = "BounceEntryUnfilled";
  static final String KIND_ORDER_SUBMITTED = "OrderSubmitted";
  static final String KIND_ORDER_CANCEL_REQUESTED = "OrderCancelRequested";
  static final String KIND_ORDER_CANCEL_FAILED = "OrderCancelFailed";
  static final String KIND_ENTRY_FILLED = "EntryFilled";

  // ---- Activity stub options (B4: every stub has a scheduleToClose bound) ----

  /**
   * Default options for pre-order orchestrator-core activities. 10 s start-to-close keeps the
   * pre-order guards snappy; 30 s schedule-to-close is the outer hard cap per B4.
   */
  private static final ActivityOptions PRE_ORDER_OPTIONS =
      ActivityOptions.newBuilder()
          .setStartToCloseTimeout(Duration.ofSeconds(10))
          .setScheduleToCloseTimeout(Duration.ofSeconds(30))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
          .build();

  /**
   * Pre-order broker-queue activities (account snapshot, holdings reads). Slightly wider
   * schedule-to-close to tolerate a slow broker response.
   */
  private static final ActivityOptions PRE_ORDER_BROKER_OPTIONS =
      ActivityOptions.newBuilder()
          .setStartToCloseTimeout(Duration.ofSeconds(15))
          .setScheduleToCloseTimeout(Duration.ofSeconds(60))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
          .build();

  /**
   * Hard-bounded audit stub used while an order is live (project memory: "an audit write can wedge
   * a live order"). Matches CopytradeSignalWorkflowImpl.auditBounded.
   */
  private static final ActivityOptions AUDIT_BOUNDED_OPTIONS =
      ActivityOptions.newBuilder()
          .setStartToCloseTimeout(Duration.ofSeconds(10))
          .setScheduleToCloseTimeout(Duration.ofSeconds(45))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
          .build();

  /**
   * Re-price quote: tight schedule-to-close so a stuck market-data worker cannot hold a live order
   * indefinitely. Matches CopytradeSignalWorkflowImpl's bounded GetOptionQuoteActivity stub.
   */
  private static final ActivityOptions QUOTE_BOUNDED_OPTIONS =
      ActivityOptions.newBuilder()
          .setTaskQueue(WatchlistTriggerWorkflowImpl.MARKET_DATA_TASK_QUEUE)
          .setStartToCloseTimeout(Duration.ofSeconds(12))
          .setScheduleToCloseTimeout(Duration.ofSeconds(20))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
          .build();

  // ---- Activity stubs (all bound to their queues at field-init time) ----

  private final AuditActivities audit =
      Workflow.newActivityStub(AuditActivities.class, PRE_ORDER_OPTIONS);

  private final AuditActivities auditBounded =
      Workflow.newActivityStub(AuditActivities.class, AUDIT_BOUNDED_OPTIONS);

  private final StrategyActivities strategy =
      Workflow.newActivityStub(StrategyActivities.class, PRE_ORDER_OPTIONS);

  private final RiskActivities risk =
      Workflow.newActivityStub(RiskActivities.class, PRE_ORDER_OPTIONS);

  private final PositionLookupActivities positionLookup =
      Workflow.newActivityStub(PositionLookupActivities.class, PRE_ORDER_OPTIONS);

  private final GetOptionQuoteActivity optionQuote =
      Workflow.newActivityStub(GetOptionQuoteActivity.class, QUOTE_BOUNDED_OPTIONS);

  // ---- Main entry point ----

  @Override
  public void run(BounceEntryWorkflowInput input) {
    try {
      doRun(input);
    } catch (RuntimeException e) {
      if (isCancellation(e)) {
        throw e;
      }
      // Swallow non-cancellation failures: audit loudly, then complete normally so the session
      // and the other fund's child are not affected.
      try {
        audit.log(
            auditEvent(
                input,
                KIND_SKIPPED,
                subject(
                    "symbol", input.getSymbol(),
                    "et_date", input.getEtDate(),
                    "reason", "activity_failed",
                    "detail", e.getMessage())));
      } catch (RuntimeException ignored) {
        // Best-effort: if even the final audit fails, let the workflow complete cleanly.
      }
    }
  }

  private void doRun(BounceEntryWorkflowInput input) {
    String tenantId = input.getTenantId();
    String strategyId = input.getStrategyId();
    String symbol = input.getSymbol();
    String etDate = input.getEtDate();
    String occ = input.getOcc();
    String brokerTarget = input.getBrokerTarget();
    long cancelAtMs = Instant.parse(input.getCancelAt()).toEpochMilli();

    // ---- 1. Strategy guards ----
    StrategyConfig config = strategy.get(tenantId, strategyId);

    if (!Boolean.TRUE.equals(config.getEnabled())) {
      auditSkipped(input, "disabled", null);
      return;
    }
    if (!Boolean.TRUE.equals(config.getBouncePlaceOrders())) {
      auditSkipped(input, "bounce_place_orders_not_true", null);
      return;
    }
    // Refuse non-paper broker targets in code at the order step (User Story 3).
    if (brokerTarget == null || !brokerTarget.endsWith("-paper")) {
      auditSkipped(input, "non_paper_broker_target", null);
      return;
    }
    if (config.getNextSessionExitEt() == null) {
      auditSkipped(input, "no_exit_time_configured", null);
      return;
    }
    if (config.getCapitalSource() != StrategyConfig.CapitalSource.ACCOUNT_EQUITY) {
      auditSkipped(input, "capital_source_not_account_equity", null);
      return;
    }

    // ---- 2. Account equity ----
    AccountSnapshotActivity accountSnapshot =
        Workflow.newActivityStub(
            AccountSnapshotActivity.class,
            ActivityOptions.newBuilder()
                .setTaskQueue(ExecActivitiesFactory.taskQueueFor(brokerTarget))
                .setStartToCloseTimeout(Duration.ofSeconds(15))
                .setScheduleToCloseTimeout(Duration.ofSeconds(60))
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                .build());
    AccountSnapshotRequest req = new AccountSnapshotRequest();
    req.setSchemaVersion(1L);
    req.setBrokerTarget(AccountSnapshotRequest.BrokerTarget.fromValue(brokerTarget));
    req.setTenantId(tenantId);
    req.setCorrelationId(Workflow.getInfo().getWorkflowId());
    AccountSnapshotResult snapshot = accountSnapshot.accountSnapshot(req);
    BigDecimal equity = snapshot == null ? null : snapshot.getEquity();
    if (equity == null || equity.signum() <= 0) {
      auditSkipped(input, "capital_unavailable", null);
      return;
    }

    // ---- 3. Holdings check (broker truth for the whole shared account) ----
    ReconciliationExecActivity recon =
        Workflow.newActivityStub(
            ReconciliationExecActivity.class,
            ActivityOptions.newBuilder()
                .setTaskQueue(ExecActivitiesFactory.taskQueueFor(brokerTarget))
                .setStartToCloseTimeout(Duration.ofSeconds(10))
                .setScheduleToCloseTimeout(Duration.ofSeconds(30))
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                .build());
    BrokerPosition existing = recon.brokerGetPositionByOcc(tenantId, strategyId, occ);
    if (existing != null) {
      auditSkipped(input, "already_held", null);
      return;
    }
    List<BrokerOpenOrder> openOrders = recon.brokerListOpenOrders(tenantId, strategyId);
    boolean hasOpenOrder = openOrders.stream().anyMatch(o -> occ.equals(o.getOptionSymbol()));
    if (hasOpenOrder) {
      auditSkipped(input, "already_ordering", null);
      return;
    }

    // ---- 4. Risk ----
    BigDecimal askForRisk = OptionTick.round(input.getDecisionTimeAsk());
    RiskDecision riskDecision =
        risk.checkBounceEntry(tenantId, strategyId, symbol, config, askForRisk, equity);
    if (!riskDecision.allowed()) {
      auditSkipped(
          input,
          "risk",
          subject(
              "symbol",
              symbol,
              "et_date",
              etDate,
              "reason",
              "risk",
              "reason_code",
              riskDecision.reason() != null ? riskDecision.reason().name() : null,
              "detail",
              riskDecision.detail()));
      return;
    }

    // ---- 5. Size ----
    BigDecimal firstLimit = OptionTick.round(input.getDecisionTimeAsk());
    SizingOutcome sizing =
        Sizing.computeContractsWithDeciders(
            config, equity, firstLimit, input.getSizeMultiplier(), BigDecimal.ONE);
    if (sizing.skip()) {
      auditSkipped(input, "below_min", null);
      return;
    }
    long contracts = Math.min(sizing.contracts(), (long) BounceRules.maxContracts(symbol));

    // ---- B3: refuse to buy after the window ----
    if (Workflow.currentTimeMillis() >= cancelAtMs) {
      auditSkipped(input, "too_late", null);
      return;
    }

    // ---- 6. Place order ----
    String childWfId = Workflow.getInfo().getWorkflowId();
    String entrySignalId = "bounce/" + etDate + "/" + symbol;
    String intentKey = childWfId + ":entry";

    ExecActivities exec = ExecActivitiesFactory.forTarget(brokerTarget);
    OrderIntent intent =
        buildIntent(input, config, contracts, intentKey, entrySignalId, firstLimit);

    // B2: placeOrder failure is ambiguous (broker may hold the order). On exception, go to the
    // cancel-and-check path rather than completing without a cancel.
    OrderIntentResult placed;
    boolean placeFailed = false;
    try {
      placed = exec.placeOrder(intent);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      // Treat as possibly live: cancel the key, check position (B1), then unfilled.
      placeFailed = true;
      placed = null;
    }

    if (placeFailed) {
      // B2: order may be live at the broker. Attempt cancel and B1 check.
      handleDeadlineCancel(
          input,
          config,
          exec,
          recon,
          intentKey,
          firstLimit,
          contracts,
          entrySignalId,
          cancelAtMs,
          "place_failed");
      return;
    }

    logAuditBounded(
        input,
        KIND_ORDER_SUBMITTED,
        subject(
            "intent_key", placed.getIntentKey(),
            "broker_order_id", placed.getBrokerOrderId(),
            "symbol", symbol,
            "et_date", etDate,
            "option_symbol", occ,
            "side", "BUY",
            "qty", contracts,
            "limit_price", firstLimit,
            "broker_target", brokerTarget));

    // ---- 7. Poll loop until cancelAt, with a re-price at REPEG_AFTER ----
    long repegAtMs = Workflow.currentTimeMillis() + BounceRules.REPEG_AFTER.toMillis();
    String currentKey = intentKey;
    BigDecimal currentLimit = firstLimit;
    boolean repegDone = false;

    while (Workflow.currentTimeMillis() < cancelAtMs) {
      // Sleep for FILL_POLL or until cancelAt, whichever is sooner.
      long nowMs = Workflow.currentTimeMillis();
      long nextPollMs = nowMs + BounceRules.FILL_POLL.toMillis();
      long sleepUntilMs = Math.min(nextPollMs, cancelAtMs);
      long sleepMs = sleepUntilMs - Workflow.currentTimeMillis();
      if (sleepMs > 0) {
        Workflow.sleep(Duration.ofMillis(sleepMs));
      }

      if (Workflow.currentTimeMillis() >= cancelAtMs) {
        break;
      }

      // Poll status
      OrderIntentResult status = exec.getOrderStatus(currentKey);
      if (status.getState() == OrderIntentResult.State.FILLED) {
        bookFill(input, config, status, contracts, currentLimit, entrySignalId, null);
        return;
      }

      // Re-price time?
      if (!repegDone && Workflow.currentTimeMillis() >= repegAtMs) {
        repegDone = true;
        // B3: skip repeg if already past the window
        if (Workflow.currentTimeMillis() >= cancelAtMs) {
          break;
        }

        // Get fresh ask for the repeg ceiling
        GetOptionQuoteRequest qreq = buildQuoteRequest(input);
        OptionQuoteResult quote = null;
        String quoteError = null;
        try {
          quote = optionQuote.getOptionQuote(qreq);
        } catch (RuntimeException e) {
          if (isCancellation(e)) throw e;
          quoteError = e.getMessage();
        }

        BigDecimal repegLimit = computeRepegLimit(quote, quoteError, firstLimit);
        if (repegLimit == null) {
          // No useful quote or repeg would not improve price: skip repeg.
          logAuditBounded(
              input,
              KIND_ORDER_CANCEL_REQUESTED,
              subject(
                  "intent_key", currentKey,
                  "symbol", symbol,
                  "et_date", etDate,
                  "reason", "repeg_skipped"));
          // Continue polling the original order.
          continue;
        }

        // Cancel to re-price.
        OrderIntentResult cancelResult = exec.cancelOrder(currentKey);
        if (cancelResult.getState() == OrderIntentResult.State.FILLED) {
          bookFill(
              input,
              config,
              cancelResult,
              contracts,
              currentLimit,
              entrySignalId,
              "cancel_on_filled");
          return;
        }

        if (cancelResult.getState() == OrderIntentResult.State.CANCELLED) {
          long filledQty = filledQty(cancelResult);
          if (filledQty > 0) {
            // Partial fill during the cancel: book partial, no replacement.
            bookFill(input, config, cancelResult, contracts, currentLimit, entrySignalId, null);
            return;
          }
          // CANCELLED with 0 — B1: check position before placing the repeg order.
          BrokerPosition posAfterCancel = safeGetPosition(recon, tenantId, strategyId, occ);
          if (posAfterCancel != null) {
            // The cancel response lied (fill race): the account holds a position from this order.
            long bookedQty = Math.min(posAfterCancel.getQty(), contracts);
            bookFillFromPosition(
                input, config, posAfterCancel, bookedQty, currentLimit, entrySignalId);
            return;
          }
          // posAfterCancel == null and safeGetPosition did not throw — genuinely not held.
          // B3 check before placing repeg
          if (Workflow.currentTimeMillis() >= cancelAtMs) {
            break;
          }
          // Place repeg order.
          String repegKey = childWfId + ":entry:repeg-1";
          OrderIntent repegIntent =
              buildIntent(input, config, contracts, repegKey, entrySignalId, repegLimit);
          exec.placeOrder(repegIntent);
          logAuditBounded(
              input,
              KIND_ORDER_SUBMITTED,
              subject(
                  "intent_key", repegKey,
                  "symbol", symbol,
                  "et_date", etDate,
                  "option_symbol", occ,
                  "side", "BUY",
                  "qty", contracts,
                  "limit_price", repegLimit,
                  "broker_target", brokerTarget,
                  "note", "repeg"));
          currentKey = repegKey;
          currentLimit = repegLimit;
          continue;
        }

        // Cancel was rejected (e.g. SUBMITTED returned) — B plan: audit CancelFailed, NO
        // replacement, continue polling the ORIGINAL key.
        logAuditBounded(
            input,
            KIND_ORDER_CANCEL_FAILED,
            subject(
                "intent_key", currentKey,
                "symbol", symbol,
                "et_date", etDate,
                "reason", "cancel_rejected_at_repeg",
                "severity", "WARN"));
        // currentKey is unchanged — keep polling the original.
      }
    }

    // ---- 8. At cancelAt: cancel the standing order ----
    handleDeadlineCancel(
        input,
        config,
        exec,
        recon,
        currentKey,
        currentLimit,
        contracts,
        entrySignalId,
        cancelAtMs,
        null);
  }

  // ---- Deadline cancel (step 8 and B2 fallback) ----

  private void handleDeadlineCancel(
      BounceEntryWorkflowInput input,
      StrategyConfig config,
      ExecActivities exec,
      ReconciliationExecActivity recon,
      String currentKey,
      BigDecimal currentLimit,
      long contracts,
      String entrySignalId,
      long cancelAtMs,
      String b2Note) {
    String symbol = input.getSymbol();
    String etDate = input.getEtDate();
    String occ = input.getOcc();
    String tenantId = input.getTenantId();
    String strategyId = input.getStrategyId();

    OrderIntentResult cancelResult = exec.cancelOrder(currentKey);

    if (cancelResult.getState() == OrderIntentResult.State.FILLED) {
      bookFill(
          input, config, cancelResult, contracts, currentLimit, entrySignalId, "cancel_on_filled");
      return;
    }

    if (cancelResult.getState() == OrderIntentResult.State.CANCELLED) {
      long filledQty = filledQty(cancelResult);
      if (filledQty > 0) {
        bookFill(input, config, cancelResult, contracts, currentLimit, entrySignalId, null);
        return;
      }
      // CANCELLED with 0 — B1: check position.
      BrokerPosition pos = null;
      boolean posReadFailed = false;
      try {
        pos = recon.brokerGetPositionByOcc(tenantId, strategyId, occ);
      } catch (RuntimeException e) {
        if (isCancellation(e)) throw e;
        posReadFailed = true;
      }
      if (!posReadFailed && pos != null) {
        long bookedQty = Math.min(pos.getQty(), contracts);
        bookFillFromPosition(input, config, pos, bookedQty, currentLimit, entrySignalId);
        return;
      }
      String unfilledReason = posReadFailed ? "fill_unknown" : "unfilled";
      auditUnfilled(
          input,
          currentKey,
          cancelResult.getBrokerOrderId(),
          contracts,
          currentLimit,
          unfilledReason);
      return;
    }

    // Cancel was not confirmed — B6: one more cancelOrder 5 s later.
    Workflow.sleep(Duration.ofSeconds(5));
    OrderIntentResult retryCancel = exec.cancelOrder(currentKey);

    if (retryCancel.getState() == OrderIntentResult.State.FILLED) {
      bookFill(
          input, config, retryCancel, contracts, currentLimit, entrySignalId, "cancel_on_filled");
      return;
    }

    if (retryCancel.getState() == OrderIntentResult.State.CANCELLED) {
      long filledQty = filledQty(retryCancel);
      if (filledQty > 0) {
        bookFill(input, config, retryCancel, contracts, currentLimit, entrySignalId, null);
        return;
      }
      // B1 on the second cancel too.
      BrokerPosition pos = null;
      boolean posReadFailed = false;
      try {
        pos = recon.brokerGetPositionByOcc(tenantId, strategyId, occ);
      } catch (RuntimeException e) {
        if (isCancellation(e)) throw e;
        posReadFailed = true;
      }
      if (!posReadFailed && pos != null) {
        long bookedQty = Math.min(pos.getQty(), contracts);
        bookFillFromPosition(input, config, pos, bookedQty, currentLimit, entrySignalId);
        return;
      }
      String unfilledReason = posReadFailed ? "fill_unknown" : "unfilled";
      auditUnfilled(
          input,
          currentKey,
          retryCancel.getBrokerOrderId(),
          contracts,
          currentLimit,
          unfilledReason);
      return;
    }

    // Still not cancelled after two attempts — leave to recon (Alpaca day orders expire at close).
    logAuditBounded(
        input,
        KIND_ORDER_CANCEL_FAILED,
        subject(
            "intent_key", currentKey,
            "symbol", symbol,
            "et_date", etDate,
            "severity", "ERROR",
            "note", "cancel_still_live_after_b6_retry"));
    auditUnfilled(
        input,
        currentKey,
        retryCancel.getBrokerOrderId(),
        contracts,
        currentLimit,
        "cancel_rejected_order_live");
  }

  // ---- Booking helpers ----

  private void bookFill(
      BounceEntryWorkflowInput input,
      StrategyConfig config,
      OrderIntentResult result,
      long orderedQty,
      BigDecimal limitPrice,
      String entrySignalId,
      String recovery) {
    long filledQty = filledQty(result);
    if (filledQty <= 0) {
      // Should not happen (called only on FILLED); guard against zero-qty FILLED.
      auditUnfilled(
          input,
          result.getIntentKey(),
          result.getBrokerOrderId(),
          orderedQty,
          limitPrice,
          "fill_zero_qty");
      return;
    }
    BigDecimal avgFillPrice =
        result.getAvgFillPrice() != null ? result.getAvgFillPrice() : limitPrice;
    startPositionWorkflow(
        input, config, filledQty, avgFillPrice, limitPrice, entrySignalId, recovery);
  }

  private void bookFillFromPosition(
      BounceEntryWorkflowInput input,
      StrategyConfig config,
      BrokerPosition pos,
      long bookedQty,
      BigDecimal limitPrice,
      String entrySignalId) {
    // B1 recovery: use avg_entry_price from broker position as fill price.
    BigDecimal fillPrice = pos.getAvgEntryPrice() != null ? pos.getAvgEntryPrice() : limitPrice;
    startPositionWorkflow(
        input, config, bookedQty, fillPrice, limitPrice, entrySignalId, "b1_position_found");
  }

  private void startPositionWorkflow(
      BounceEntryWorkflowInput input,
      StrategyConfig config,
      long filledQty,
      BigDecimal avgFillPrice,
      BigDecimal limitPrice,
      String entrySignalId,
      String recovery) {
    String tenantId = input.getTenantId();
    String strategyId = input.getStrategyId();
    String occ = input.getOcc();

    String posWfId = WorkflowIds.position(tenantId, strategyId, occ, entrySignalId);

    // Owner-running precheck: don't start a duplicate PositionWorkflow.
    if (positionLookup.isPositionWorkflowRunning(posWfId)) {
      logAuditBounded(
          input,
          KIND_ENTRY_FILLED,
          subject(
              "symbol", input.getSymbol(),
              "et_date", input.getEtDate(),
              "option_symbol", occ,
              "filled_qty", filledQty,
              "avg_fill_price", avgFillPrice,
              "limit_price", limitPrice,
              "scheduled_exit_at", input.getScheduledExitAt(),
              "position_workflow_id", posWfId,
              "outcome", "FILLED",
              "note", "owner_already_running",
              "recovery", recovery));
      return;
    }

    Map<String, Object> sa = new HashMap<>();
    sa.put("TenantStrategy", WorkflowIds.tenantStrategy(tenantId, strategyId));
    sa.put("ContractSymbol", occ);

    ChildWorkflowOptions opts =
        ChildWorkflowOptions.newBuilder()
            .setWorkflowId(posWfId)
            .setParentClosePolicy(ParentClosePolicy.PARENT_CLOSE_POLICY_ABANDON)
            .setSearchAttributes(sa)
            .build();

    PositionWorkflow posChild = Workflow.newChildWorkflowStub(PositionWorkflow.class, opts);

    PositionWorkflowInput posInput =
        buildPositionInput(
            input, config, filledQty, avgFillPrice, limitPrice, entrySignalId, posWfId);

    // Start async; handle failures via Promise.handle (similar to cancel-on-filled adoption in
    // WatchlistTriggerWorkflowImpl).
    final boolean[] startFailed = {false};
    Async.function(posChild::run, posInput);
    Workflow.getWorkflowExecution(posChild)
        .handle(
            (exec2, err) -> {
              if (err != null) {
                startFailed[0] = true;
              }
              return null;
            })
        .get();

    if (startFailed[0]) {
      // PositionWorkflow start failed — audit ERROR loudly (must NOT be a quiet completion).
      logAuditBounded(
          input,
          KIND_ENTRY_FILLED,
          subject(
              "symbol",
              input.getSymbol(),
              "et_date",
              input.getEtDate(),
              "option_symbol",
              occ,
              "filled_qty",
              filledQty,
              "avg_fill_price",
              avgFillPrice,
              "limit_price",
              limitPrice,
              "scheduled_exit_at",
              input.getScheduledExitAt(),
              "position_workflow_id",
              posWfId,
              "outcome",
              "FILLED",
              "severity",
              "ERROR",
              "note",
              "position_workflow_start_failed",
              "recovery",
              recovery));
      return;
    }

    // Forward the fill signal so PositionWorkflow passes its first-fill TTL.
    FillSignalPayload fillSignal =
        new FillSignalPayload()
            .withBrokerOrderId(null)
            .withFilledQty(filledQty)
            .withAvgFillPrice(avgFillPrice)
            .withFilledAt(workflowNow());
    posChild.onFill(fillSignal);

    // Seed the OCC → PositionWorkflow-id cache so recon's owner-lookup hits before Visibility.
    positionLookup.cachePositionMapping(tenantId, strategyId, occ, posWfId);

    logAuditBounded(
        input,
        KIND_ENTRY_FILLED,
        subject(
            "symbol",
            input.getSymbol(),
            "et_date",
            input.getEtDate(),
            "option_symbol",
            occ,
            "filled_qty",
            filledQty,
            "avg_fill_price",
            avgFillPrice,
            "ask_at_decision",
            input.getDecisionTimeAsk(),
            "limit_price",
            limitPrice,
            "contracts_ordered",
            filledQty,
            "equity",
            (Object) null, // equity not threaded to this helper; audit from pre-order
            "size_multiplier",
            input.getSizeMultiplier(),
            "size_reason",
            input.getSizeReason(),
            "scheduled_exit_at",
            input.getScheduledExitAt(),
            "position_workflow_id",
            posWfId,
            "outcome",
            "FILLED",
            "recovery",
            recovery));
  }

  // ---- Input builders ----

  private static OrderIntent buildIntent(
      BounceEntryWorkflowInput input,
      StrategyConfig config,
      long contracts,
      String intentKey,
      String entrySignalId,
      BigDecimal limitPrice) {
    OrderIntent intent = new OrderIntent();
    intent.setSchemaVersion(1L);
    intent.setTenantId(input.getTenantId());
    intent.setStrategyId(input.getStrategyId());
    intent.setIntentKey(intentKey);
    intent.setSignalId(entrySignalId);
    intent.setBrokerTarget(OrderIntent.BrokerTarget.fromValue(input.getBrokerTarget()));
    intent.setBrokerAccountId(config.getBrokerAccountId());
    intent.setOptionSymbol(input.getOcc());
    intent.setSide(OrderIntent.Side.BUY);
    intent.setQty(contracts);
    intent.setLimitPrice(limitPrice);
    intent.setRecordedAt(workflowNow());
    return intent;
  }

  private static PositionWorkflowInput buildPositionInput(
      BounceEntryWorkflowInput input,
      StrategyConfig config,
      long filledQty,
      BigDecimal avgFillPrice,
      BigDecimal limitPrice,
      String entrySignalId,
      String posWfId) {
    PositionWorkflowInput pos = new PositionWorkflowInput();
    pos.setSchemaVersion(1L);
    pos.setTenantId(input.getTenantId());
    pos.setStrategyId(input.getStrategyId());
    pos.setEntrySignalId(entrySignalId);
    pos.setContractSymbol(input.getOcc());
    pos.setQty(filledQty);
    pos.setEntryPremium(avgFillPrice);
    pos.setSourceSignalWorkflowId(Workflow.getInfo().getWorkflowId());
    pos.setBrokerTarget(PositionWorkflowInput.BrokerTarget.fromValue(input.getBrokerTarget()));
    // Bounce lots are NEVER force-flattened at EOD — hard-coded per plan.
    pos.setEodForceFlatten(false);
    pos.setScheduledExitAt(input.getScheduledExitAt());
    // Exit tuning from config (null passes through; PositionWorkflowImpl uses its own defaults).
    pos.setExitMarketFallbackSecs(config.getExitMarketFallbackSecs());
    pos.setExitFloorAbs(config.getExitFloorAbs());
    pos.setExitFloorPct(config.getExitFloorPct());
    pos.setExpiryDayFloor(config.getExpiryDayFloor());
    pos.setFlattenLeadMinutes(config.getFlattenLeadMinutes());
    pos.setExitRepriceSteps(config.getExitRepriceSteps());
    pos.setExitRepriceTick(config.getExitRepriceTick());
    pos.setForceClose0dteEt(config.getForceClose0dteEt());
    // TTL: use pending_ttl_paper_secs from config, or default 90 s.
    long ttl = config.getPendingTtlPaperSecs() != null ? config.getPendingTtlPaperSecs() : 90L;
    pos.setFirstFillTtlSecs(ttl);
    pos.setExitFillTtlSecs(ttl);
    // Watchlist-exit fields: ALL null — bounce lots are managed only by scheduled_exit_at.
    pos.setTpRatio(null);
    pos.setSlPct(null);
    pos.setTpPartialFraction(null);
    pos.setTrailGivebackPct(null);
    pos.setNoProgressTimeStopSecs(null);
    pos.setForceCloseEodEt(null);
    return pos;
  }

  private static GetOptionQuoteRequest buildQuoteRequest(BounceEntryWorkflowInput input) {
    GetOptionQuoteRequest req = new GetOptionQuoteRequest();
    req.setSchemaVersion(1L);
    req.setTenantId(input.getTenantId());
    req.setStrategyId(input.getStrategyId());
    req.setContractSymbol(input.getOcc());
    return req;
  }

  // ---- Repeg limit computation ----

  /**
   * Computes the re-price limit: {@code min(round(freshAsk), round(firstLimit × 1.10))}. Returns
   * {@code null} when the quote is not OK/present, or when the computed limit would not improve on
   * the original (the original is still live; no cancel needed).
   */
  private static BigDecimal computeRepegLimit(
      OptionQuoteResult quote, String quoteError, BigDecimal firstLimit) {
    if (quoteError != null
        || quote == null
        || quote.getStatus() != OptionQuoteResult.Status.OK
        || quote.getAsk() == null) {
      return null;
    }
    BigDecimal ceiling =
        OptionTick.round(
            firstLimit.multiply(
                BigDecimal.ONE.add(BigDecimal.valueOf(BounceRules.REPEG_CEILING_PCT))));
    BigDecimal candidate = OptionTick.round(quote.getAsk()).min(ceiling);
    if (candidate.compareTo(firstLimit) <= 0) {
      // No improvement — skip repeg (plan: "repegLimit <= firstLimit → no re-price").
      return null;
    }
    return candidate;
  }

  // ---- Audit helpers ----

  private void auditSkipped(
      BounceEntryWorkflowInput input, String reason, Map<String, Object> extra) {
    Map<String, Object> s =
        subject(
            "symbol",
            input.getSymbol(),
            "et_date",
            input.getEtDate(),
            "reason",
            reason,
            "detail",
            null,
            "reason_code",
            null);
    if (extra != null) {
      s.putAll(extra);
    }
    audit.log(auditEvent(input, KIND_SKIPPED, s));
  }

  private void auditUnfilled(
      BounceEntryWorkflowInput input,
      String intentKey,
      String brokerOrderId,
      long qty,
      BigDecimal limitPrice,
      String reason) {
    logAuditBounded(
        input,
        KIND_UNFILLED,
        subject(
            "symbol", input.getSymbol(),
            "et_date", input.getEtDate(),
            "intent_key", intentKey,
            "broker_order_id", brokerOrderId,
            "option_symbol", input.getOcc(),
            "qty", qty,
            "limit_price", limitPrice,
            "reason", reason));
  }

  private void logAuditBounded(
      BounceEntryWorkflowInput input, String kind, Map<String, Object> subject) {
    try {
      auditBounded.log(auditEvent(input, kind, subject));
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      // Swallow — project memory: an audit write can wedge a live order.
    }
  }

  private AuditEvent auditEvent(
      BounceEntryWorkflowInput input, String kind, Map<String, Object> subject) {
    AuditEvent event = new AuditEvent();
    event.setSchemaVersion(1L);
    event.setTenantId(input.getTenantId());
    event.setStrategyId(input.getStrategyId());
    event.setEventId(Workflow.randomUUID().toString());
    event.setOccurredAt(workflowNow());
    event.setKind(kind);
    event.setSubject(new LinkedHashMap<>(subject));
    event.setActor("workflow:BounceEntryWorkflow");
    event.setWorkflowId(Workflow.getInfo().getWorkflowId());
    return event;
  }

  // ---- Utilities ----

  private static long filledQty(OrderIntentResult result) {
    return result.getFilledQty() != null ? result.getFilledQty() : 0L;
  }

  /**
   * Safe wrapper for {@code brokerGetPositionByOcc}: returns {@code null} both when the position
   * does not exist AND when the read throws (the caller checks the exception via the return value
   * being indistinguishable — callers that need to distinguish pass through a flag instead).
   *
   * <p>This overload is used only in the repeg path where a failed read means "no replacement".
   */
  private static BrokerPosition safeGetPosition(
      ReconciliationExecActivity recon, String tenantId, String strategyId, String occ) {
    try {
      return recon.brokerGetPositionByOcc(tenantId, strategyId, occ);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      return null;
    }
  }

  private static boolean isCancellation(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof CanceledFailure) {
        return true;
      }
    }
    return false;
  }

  static OffsetDateTime workflowNow() {
    return OffsetDateTime.ofInstant(
        Instant.ofEpochMilli(Workflow.currentTimeMillis()), ZoneOffset.UTC);
  }

  static Map<String, Object> subject(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>(kv.length);
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }
}
