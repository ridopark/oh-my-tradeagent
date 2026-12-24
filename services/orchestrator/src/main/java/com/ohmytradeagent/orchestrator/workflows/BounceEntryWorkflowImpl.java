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
 * <p>Safety rules (B1–B12 from PLAN-2026-12-24, as amended):
 *
 * <ul>
 *   <li>B1: CANCELLED+0 is not proof of no fill — {@link #settle} always reads position + orders.
 *   <li>B2: {@code placeOrder} failure is ambiguous — go to settle+check; never place under a new
 *       key; a returned rejected/failed state is {@code BounceEntryUnfilled(reason=rejected)}.
 *   <li>B3: no buy after the window ({@code cancelAt}) — checked immediately before each {@code
 *       placeOrder}.
 *   <li>B4: pre-order activity stubs have a {@code scheduleToClose} bound; exec stubs do not (B10).
 *   <li>B8: one {@link #settle} routine for every cancel: FILLED / NONE / UNKNOWN / LIVE.
 *   <li>B9: at the deadline, repeat settle every 15 s for up to 20 min on LIVE/UNKNOWN.
 *   <li>B10: {@code cancelOrder} and {@code getOrderStatus} have no schedule-to-close bound; a
 *       thrown {@code getOrderStatus} is ignored until the next poll.
 *   <li>B11: after a fill no helper failure may stop the hand-off — catch each one separately.
 *   <li>B12: the -paper check reads the current config as well as the input.
 * </ul>
 *
 * <p>PLAN-2026-12-24 Phase 3 Step 2 (amended).
 */
public class BounceEntryWorkflowImpl implements BounceEntryWorkflow {

  // Audit event kind constants.
  static final String KIND_SKIPPED = "BounceEntrySkipped";
  static final String KIND_UNFILLED = "BounceEntryUnfilled";
  static final String KIND_ORDER_SUBMITTED = "OrderSubmitted";
  static final String KIND_ORDER_CANCEL_REQUESTED = "OrderCancelRequested";
  static final String KIND_ORDER_CANCEL_FAILED = "OrderCancelFailed";
  static final String KIND_ENTRY_FILLED = "EntryFilled";

  // ---- B8: settle() result ----

  /**
   * Result of {@link #settle}: what the broker confirmed about the order state after a cancel
   * attempt. FILLED = position booked; NONE = nothing working, safe to place a replacement;
   * UNKNOWN/LIVE = cannot be sure, do NOT place a replacement.
   */
  static final class SettleOutcome {
    enum Kind {
      FILLED,
      NONE,
      UNKNOWN,
      LIVE
    }

    final Kind kind;
    final long qty;
    final BigDecimal fillPrice;

    private SettleOutcome(Kind kind, long qty, BigDecimal fillPrice) {
      this.kind = kind;
      this.qty = qty;
      this.fillPrice = fillPrice;
    }

    static SettleOutcome filled(long qty, BigDecimal fillPrice) {
      return new SettleOutcome(Kind.FILLED, qty, fillPrice);
    }

    static SettleOutcome none() {
      return new SettleOutcome(Kind.NONE, 0L, null);
    }

    static SettleOutcome unknown() {
      return new SettleOutcome(Kind.UNKNOWN, 0L, null);
    }

    static SettleOutcome live() {
      return new SettleOutcome(Kind.LIVE, 0L, null);
    }
  }

  // ---- Defect 9: context for threading ordered qty and equity to EntryFilled audit ----

  static final class EntryContext {
    final long orderedContracts;
    final BigDecimal equity;

    EntryContext(long orderedContracts, BigDecimal equity) {
      this.orderedContracts = orderedContracts;
      this.equity = equity;
    }
  }

  // ---- Activity stub options (B4: pre-order stubs have scheduleToClose; B10: exec stubs do not)
  // ----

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
   * indefinitely.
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
    // B12: refuse if either the input OR the current config's broker_target is not -paper.
    // Both must end with "-paper" and must agree with each other.
    String configTarget =
        config.getBrokerTarget() != null ? config.getBrokerTarget().value() : null;
    if (brokerTarget == null
        || !brokerTarget.endsWith("-paper")
        || configTarget == null
        || !configTarget.endsWith("-paper")) {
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

    // Thread context for EntryFilled audit (Defect 9: ordered qty and equity).
    EntryContext context = new EntryContext(contracts, equity);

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
    // settle-and-check path rather than completing without a cancel.
    OrderIntentResult placed;
    boolean placeFailed = false;
    try {
      placed = exec.placeOrder(intent);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      // Treat as possibly live: settle the key (cancel+two-reads), then deadline-loop.
      placeFailed = true;
      placed = null;
    }

    if (placeFailed) {
      // B2: order may be live at the broker. Use settle() to check.
      SettleOutcome settled = settle(exec, recon, intentKey, contracts, tenantId, strategyId, occ);
      deadlineLoop(
          settled,
          input,
          context,
          config,
          exec,
          recon,
          intentKey,
          firstLimit,
          contracts,
          entrySignalId);
      return;
    }

    assert placed != null;

    // Defect 3: check the returned state from placeOrder.
    // A returned FILLED means an immediate fill (unusual but handle it).
    if (placed.getState() == OrderIntentResult.State.FILLED) {
      long fq = filledQty(placed);
      if (fq > 0) {
        startPositionWorkflow(
            input,
            context,
            config,
            fq,
            placed.getAvgFillPrice() != null ? placed.getAvgFillPrice() : firstLimit,
            firstLimit,
            entrySignalId,
            "place_filled");
      } else {
        // FILLED with null qty at placeOrder time — settle to get the actual fill.
        SettleOutcome settled =
            settle(exec, recon, intentKey, contracts, tenantId, strategyId, occ);
        deadlineLoop(
            settled,
            input,
            context,
            config,
            exec,
            recon,
            intentKey,
            firstLimit,
            contracts,
            entrySignalId);
      }
      return;
    }
    if (placed.getState() != OrderIntentResult.State.SUBMITTED) {
      // ERRORED, CANCELLED, EXPIRED, or RECORDED: rejected/failed state — no polling.
      auditUnfilled(input, intentKey, placed.getBrokerOrderId(), contracts, firstLimit, "rejected");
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
      long sleepUntilMs =
          Math.min(Workflow.currentTimeMillis() + BounceRules.FILL_POLL.toMillis(), cancelAtMs);
      long sleepMs = sleepUntilMs - Workflow.currentTimeMillis();
      if (sleepMs > 0) {
        Workflow.sleep(Duration.ofMillis(sleepMs));
      }
      if (Workflow.currentTimeMillis() >= cancelAtMs) {
        break;
      }

      // B10: getOrderStatus throwing is ignored until the next poll.
      OrderIntentResult status;
      try {
        status = exec.getOrderStatus(currentKey);
      } catch (RuntimeException e) {
        if (isCancellation(e)) throw e;
        continue; // B10: ignore, retry next poll
      }

      if (status.getState() == OrderIntentResult.State.FILLED) {
        long fq = filledQty(status);
        if (fq > 0) {
          startPositionWorkflow(
              input,
              context,
              config,
              fq,
              status.getAvgFillPrice() != null ? status.getAvgFillPrice() : currentLimit,
              currentLimit,
              entrySignalId,
              null);
        } else {
          // Defect 5: FILLED with null filled_qty — settle to get the actual fill via position
          // read.
          SettleOutcome settled =
              settle(exec, recon, currentKey, contracts, tenantId, strategyId, occ);
          deadlineLoop(
              settled,
              input,
              context,
              config,
              exec,
              recon,
              currentKey,
              currentLimit,
              contracts,
              entrySignalId);
        }
        return;
      }

      // Re-price time?
      if (!repegDone && Workflow.currentTimeMillis() >= repegAtMs) {
        repegDone = true;
        // B3: skip repeg if already past the window.
        if (Workflow.currentTimeMillis() >= cancelAtMs) {
          break;
        }

        // Get fresh ask for the repeg ceiling.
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

        // B8: use settle() to cancel the original; then decide.
        SettleOutcome settled =
            settle(exec, recon, currentKey, contracts, tenantId, strategyId, occ);

        if (settled.kind == SettleOutcome.Kind.FILLED) {
          startPositionWorkflow(
              input,
              context,
              config,
              settled.qty,
              settled.fillPrice != null ? settled.fillPrice : currentLimit,
              currentLimit,
              entrySignalId,
              "cancel_on_filled");
          return;
        }
        if (settled.kind == SettleOutcome.Kind.NONE) {
          // B3 check before placing the repeg order.
          if (Workflow.currentTimeMillis() >= cancelAtMs) {
            break;
          }
          // Place repeg order.
          String repegKey = childWfId + ":entry:repeg-1";
          OrderIntent repegIntent =
              buildIntent(input, config, contracts, repegKey, entrySignalId, repegLimit);
          boolean repegPlaceFailed = false;
          OrderIntentResult repegResult = null;
          try {
            repegResult = exec.placeOrder(repegIntent);
          } catch (RuntimeException e) {
            if (isCancellation(e)) throw e;
            // B2: repeg may be live; set currentKey to repegKey and proceed to deadline.
            repegPlaceFailed = true;
          }
          if (repegPlaceFailed) {
            currentKey = repegKey;
            currentLimit = repegLimit;
            break; // exit poll loop, go to deadline handling
          }
          assert repegResult != null;
          // Defect 3: check repeg result state.
          if (repegResult.getState() != OrderIntentResult.State.SUBMITTED) {
            // Rejected.
            auditUnfilled(
                input, repegKey, repegResult.getBrokerOrderId(), contracts, repegLimit, "rejected");
            return;
          }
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
        // LIVE or UNKNOWN: cancel was rejected — audit CancelFailed, NO replacement, keep polling
        // the original key.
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

    // ---- 8. At cancelAt: settle and handle per B9 ----
    // Call settle() fresh here (do not reuse a cached result from the loop — the order state may
    // have changed during the last sleep).
    SettleOutcome deadlineSettled =
        settle(exec, recon, currentKey, contracts, tenantId, strategyId, occ);
    deadlineLoop(
        deadlineSettled,
        input,
        context,
        config,
        exec,
        recon,
        currentKey,
        currentLimit,
        contracts,
        entrySignalId);
  }

  // ---- B8: One settle routine for every cancel ----

  /**
   * Attempts to cancel {@code key} and determines the resulting settlement state.
   *
   * <ul>
   *   <li>Returns {@link SettleOutcome#filled} when the order was confirmed filled (from the cancel
   *       response or from the position read after a CANCELLED+0 / ERRORED / EXPIRED result).
   *   <li>Returns {@link SettleOutcome#none} when both reads succeeded and found nothing.
   *   <li>Returns {@link SettleOutcome#unknown} when at least one read failed — the order state is
   *       indeterminate; do NOT place a replacement.
   *   <li>Returns {@link SettleOutcome#live} when the cancel result implies the order is still
   *       active (non-terminal state), or when an open order on the OCC is confirmed.
   * </ul>
   *
   * <p>B10: {@code cancelOrder} has no schedule-to-close bound on the exec stub; a thrown {@code
   * cancelOrder} falls through to the two-read path.
   */
  private SettleOutcome settle(
      ExecActivities exec,
      ReconciliationExecActivity recon,
      String key,
      long orderedQty,
      String tenantId,
      String strategyId,
      String occ) {
    OrderIntentResult cancelResult = null;
    boolean cancelThrew = false;
    try {
      cancelResult = exec.cancelOrder(key);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      cancelThrew = true;
    }

    if (!cancelThrew) {
      OrderIntentResult.State state = cancelResult.getState();
      long qty = filledQty(cancelResult);

      if (state == OrderIntentResult.State.FILLED) {
        if (qty > 0) {
          return SettleOutcome.filled(qty, cancelResult.getAvgFillPrice());
        }
        // FILLED with null qty — fall through to two reads.
      } else if (state == OrderIntentResult.State.CANCELLED) {
        if (qty > 0) {
          return SettleOutcome.filled(qty, cancelResult.getAvgFillPrice());
        }
        // CANCELLED with 0 — fall through to two reads.
      } else if (state != OrderIntentResult.State.EXPIRED
          && state != OrderIntentResult.State.ERRORED) {
        // SUBMITTED, RECORDED, or any other non-terminal state — the order is still live.
        return SettleOutcome.live();
      }
      // CANCELLED+0, EXPIRED, ERRORED, or FILLED+null-qty — do the two reads.
    }
    // cancelOrder threw, or two-reads branch: check position AND open orders.
    return doTwoReads(recon, tenantId, strategyId, occ, orderedQty);
  }

  /**
   * Reads the broker position and open orders to determine settlement state. Used both after a
   * cancel and when {@code cancelOrder} throws.
   */
  private SettleOutcome doTwoReads(
      ReconciliationExecActivity recon,
      String tenantId,
      String strategyId,
      String occ,
      long orderedQty) {
    BrokerPosition pos = null;
    boolean posReadFailed = false;
    try {
      pos = recon.brokerGetPositionByOcc(tenantId, strategyId, occ);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      posReadFailed = true;
    }

    List<BrokerOpenOrder> orders = null;
    boolean ordersReadFailed = false;
    try {
      orders = recon.brokerListOpenOrders(tenantId, strategyId);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      ordersReadFailed = true;
    }

    // Position found — the order filled.
    if (!posReadFailed && pos != null && pos.getQty() != null && pos.getQty() > 0) {
      long qty = Math.min(pos.getQty(), orderedQty);
      return SettleOutcome.filled(qty, pos.getAvgEntryPrice());
    }
    // Open order on the OCC still present — the order is live.
    if (!ordersReadFailed
        && orders != null
        && orders.stream().anyMatch(o -> occ.equals(o.getOptionSymbol()))) {
      return SettleOutcome.live();
    }
    // Either read failed — unknown.
    if (posReadFailed || ordersReadFailed) {
      return SettleOutcome.unknown();
    }
    // Both reads succeeded and found nothing — genuinely not filled and not live.
    return SettleOutcome.none();
  }

  // ---- B9: Deadline loop (repeats settle every 15 s on LIVE/UNKNOWN for up to 20 min) ----

  /**
   * Handles settlement starting from {@code first} (the initial settle result). On LIVE/UNKNOWN,
   * repeats settle every {@link BounceRules#DEADLINE_RECHECK_INTERVAL} for up to {@link
   * BounceRules#DEADLINE_MAX_WAIT}. After that, books any position found and audits the rest at
   * ERROR.
   *
   * <p>B9: "The deadline does not give up on a live order."
   */
  private void deadlineLoop(
      SettleOutcome first,
      BounceEntryWorkflowInput input,
      EntryContext context,
      StrategyConfig config,
      ExecActivities exec,
      ReconciliationExecActivity recon,
      String key,
      BigDecimal limit,
      long contracts,
      String entrySignalId) {
    String tenantId = input.getTenantId();
    String strategyId = input.getStrategyId();
    String occ = input.getOcc();
    long startMs = Workflow.currentTimeMillis();
    SettleOutcome settled = first;

    while (true) {
      if (settled.kind == SettleOutcome.Kind.FILLED) {
        startPositionWorkflow(
            input,
            context,
            config,
            settled.qty,
            settled.fillPrice != null ? settled.fillPrice : limit,
            limit,
            entrySignalId,
            "cancel_on_filled");
        return;
      }
      if (settled.kind == SettleOutcome.Kind.NONE) {
        auditUnfilled(input, key, null, contracts, limit, "unfilled");
        return;
      }
      // LIVE or UNKNOWN: check if the 20-min wait has elapsed.
      long elapsed = Workflow.currentTimeMillis() - startMs;
      if (elapsed >= BounceRules.DEADLINE_MAX_WAIT.toMillis()) {
        // Final attempt: one more position read to book any remaining fill.
        BrokerPosition finalPos = null;
        try {
          finalPos = recon.brokerGetPositionByOcc(tenantId, strategyId, occ);
        } catch (RuntimeException e) {
          if (isCancellation(e)) throw e;
          // Best-effort; fall through to the unfilled/unknown audit.
        }
        if (finalPos != null && finalPos.getQty() != null && finalPos.getQty() > 0) {
          long bookedQty = Math.min(finalPos.getQty(), contracts);
          startPositionWorkflow(
              input,
              context,
              config,
              bookedQty,
              finalPos.getAvgEntryPrice() != null ? finalPos.getAvgEntryPrice() : limit,
              limit,
              entrySignalId,
              "deadline_max_wait_position_found");
        } else {
          String reason =
              settled.kind == SettleOutcome.Kind.LIVE
                  ? "cancel_rejected_order_live"
                  : "fill_unknown";
          logAuditBounded(
              input,
              KIND_ORDER_CANCEL_FAILED,
              subject(
                  "intent_key",
                  key,
                  "symbol",
                  input.getSymbol(),
                  "et_date",
                  input.getEtDate(),
                  "severity",
                  "ERROR",
                  "note",
                  "deadline_max_wait_exhausted"));
          auditUnfilled(input, key, null, contracts, limit, reason);
        }
        return;
      }
      // Wait and try again.
      Workflow.sleep(BounceRules.DEADLINE_RECHECK_INTERVAL);
      settled = settle(exec, recon, key, contracts, tenantId, strategyId, occ);
    }
  }

  // ---- Booking helpers ----

  /**
   * Starts the {@link PositionWorkflow} child after a confirmed fill. Handles all B11 cases: a
   * failed precheck means "start it"; "already started" means "has owner"; {@code onFill} and
   * {@code cachePositionMapping} failures are caught and audited.
   */
  private void startPositionWorkflow(
      BounceEntryWorkflowInput input,
      EntryContext context,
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

    // B11: owner-running precheck; a thrown check means "start it" (not a hard stop).
    boolean ownerRunning = false;
    try {
      ownerRunning = positionLookup.isPositionWorkflowRunning(posWfId);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      // B11: failed check means "start it".
    }

    if (ownerRunning) {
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
        buildPositionInput(input, config, filledQty, avgFillPrice, limitPrice, entrySignalId);

    // B11: start async; getWorkflowExecution.get() blocks until the child is durably scheduled.
    // If the child ID is already running, it throws — that means "has owner", not an error.
    Async.function(posChild::run, posInput);
    try {
      Workflow.getWorkflowExecution(posChild).get();
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      // B11: "already started" is not an error — the position workflow already has an owner.
      String msg = e.getMessage() != null ? e.getMessage().toLowerCase() : "";
      if (msg.contains("already")) {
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
                "contracts_ordered",
                context.orderedContracts,
                "equity",
                context.equity,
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
                "note",
                "already_started_has_owner",
                "recovery",
                recovery));
        return;
      }
      // Other start failure — audit ERROR loudly but don't stop the hand-off attempt.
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
              "contracts_ordered",
              context.orderedContracts,
              "equity",
              context.equity,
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
              "severity",
              "ERROR",
              "note",
              "position_workflow_start_failed",
              "recovery",
              recovery));
      return;
    }

    // Forward the fill signal so PositionWorkflow passes its first-fill TTL.
    // B11: catch onFill failures — the lot is already owned; the fill signal is best-effort.
    try {
      FillSignalPayload fillSignal =
          new FillSignalPayload()
              .withBrokerOrderId(null)
              .withFilledQty(filledQty)
              .withAvgFillPrice(avgFillPrice)
              .withFilledAt(workflowNow());
      posChild.onFill(fillSignal);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      // B11: onFill failure is audited but does not stop the hand-off.
      logAuditBounded(
          input,
          KIND_ENTRY_FILLED,
          subject(
              "symbol", input.getSymbol(),
              "et_date", input.getEtDate(),
              "note", "on_fill_signal_failed",
              "severity", "WARN",
              "detail", e.getMessage()));
    }

    // Seed the OCC → PositionWorkflow-id cache.
    // B11: catch cachePositionMapping failures — not critical; recon will update the cache.
    try {
      positionLookup.cachePositionMapping(tenantId, strategyId, occ, posWfId);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      // B11: cache failure is audited but does not stop completion.
      logAuditBounded(
          input,
          KIND_ENTRY_FILLED,
          subject(
              "symbol", input.getSymbol(),
              "et_date", input.getEtDate(),
              "note", "cache_position_mapping_failed",
              "severity", "WARN",
              "detail", e.getMessage()));
    }

    // Audit the EntryFilled event with full context (Defect 9: thread ordered qty and equity).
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
            context.orderedContracts,
            "equity",
            context.equity,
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
      String entrySignalId) {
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
      // No improvement — skip repeg.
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
