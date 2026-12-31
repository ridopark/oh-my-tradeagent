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
import io.temporal.client.WorkflowExecutionAlreadyStarted;
import io.temporal.common.RetryOptions;
import io.temporal.failure.CanceledFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.math.RoundingMode;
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

  private final PositionLookupActivities positionLookup =
      Workflow.newActivityStub(PositionLookupActivities.class, PRE_ORDER_OPTIONS);

  private final GetOptionQuoteActivity optionQuote =
      Workflow.newActivityStub(GetOptionQuoteActivity.class, QUOTE_BOUNDED_OPTIONS);

  private static final int POSITION_START_ATTEMPTS = 3;
  private static final Duration POSITION_START_RETRY = Duration.ofSeconds(5);

  /** True from just before the first {@code placeOrder}: from then on an order may exist. */
  private boolean orderAttempted;

  /**
   * Broker id of the order being watched, or null when unknown. The position needs it to tell a
   * late report of this purchase from a report of its own sale.
   */
  private String brokerOrderId;

  // ---- Main entry point ----

  @Override
  public void run(BounceEntryWorkflowInput input) {
    try {
      doRun(input);
    } catch (RuntimeException e) {
      if (isCancellation(e)) {
        throw e;
      }
      // Swallow the failure so the session and the other fund are not affected. Once an order may
      // exist this must never read as "skipped".
      if (orderAttempted) {
        logAuditBounded(
            input,
            KIND_UNFILLED,
            subject(
                "symbol", input.getSymbol(),
                "et_date", input.getEtDate(),
                "option_symbol", input.getOcc(),
                "reason", "fill_unknown",
                "severity", "ERROR",
                "detail", e.getMessage()));
        return;
      }
      logAuditBounded(
          input,
          KIND_SKIPPED,
          subject(
              "symbol", input.getSymbol(),
              "et_date", input.getEtDate(),
              "reason", "activity_failed",
              "detail", e.getMessage()));
    }
  }

  /**
   * The risk check, retried until the buy window ends. It counts open positions through Temporal's
   * rate-limited search, and three attempts in 3 s lost the 2026-12-30 SPY buy to "namespace rate
   * limit exceeded". Still fails closed: no answer by {@code cancelAt} means no order.
   */
  private static RiskActivities riskUntil(long cancelAtMs) {
    long leftMs = Math.max(1_000L, cancelAtMs - Workflow.currentTimeMillis());
    return Workflow.newActivityStub(
        RiskActivities.class,
        ActivityOptions.newBuilder()
            .setStartToCloseTimeout(Duration.ofSeconds(10))
            .setScheduleToCloseTimeout(Duration.ofMillis(leftMs))
            .setRetryOptions(
                RetryOptions.newBuilder().setMaximumInterval(Duration.ofSeconds(5)).build())
            .build());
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

    if (Boolean.FALSE.equals(config.getEnabled())) {
      auditSkipped(input, "disabled", null);
      return;
    }
    if (!Boolean.TRUE.equals(config.getBouncePlaceOrders())) {
      auditSkipped(input, "bounce_place_orders_not_true", null);
      return;
    }
    // B12: paper only, and the current config must agree with what the session was started with.
    String configTarget =
        config.getBrokerTarget() != null ? config.getBrokerTarget().value() : null;
    if (brokerTarget == null
        || !brokerTarget.endsWith("-paper")
        || !brokerTarget.equals(configTarget)) {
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
    // The Alpaca broker does not list open orders yet (OptionsBroker's default answers "none"), so
    // today only the held-position check above can fire. Kept for when it does.
    List<BrokerOpenOrder> openOrders = recon.brokerListOpenOrders(tenantId, strategyId);
    boolean hasOpenOrder = openOrders.stream().anyMatch(o -> occ.equals(o.getOptionSymbol()));
    if (hasOpenOrder) {
      auditSkipped(input, "already_ordering", null);
      return;
    }

    // ---- 4. Risk ----
    BigDecimal askForRisk = OptionTick.round(input.getDecisionTimeAsk());
    RiskDecision riskDecision =
        riskUntil(cancelAtMs)
            .checkBounceEntry(tenantId, strategyId, symbol, config, askForRisk, equity);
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
    BounceRules.EntryPricing pricing = entryPricing();
    BigDecimal askLimit = withRoom(input.getDecisionTimeAsk(), pricing);
    BigDecimal firstLimit = firstLimit(input, pricing, askLimit);
    BigDecimal maxLimit =
        askForRisk.multiply(BigDecimal.ONE.add(pricing.cap())).setScale(2, RoundingMode.DOWN);
    // Sized on the ask, not the midpoint: the same count is re-ordered when the midpoint misses.
    SizingOutcome sizing =
        Sizing.computeContractsWithDeciders(
            config, equity, askLimit, input.getSizeMultiplier(), BigDecimal.ONE);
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

    orderAttempted = true;
    OrderIntentResult placed = placeOrNull(exec, intent);
    if (!isWorking(placed)) {
      finishNotWorking(
          placed, input, context, config, exec, recon, intentKey, firstLimit, entrySignalId);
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

    // ---- 7. Poll loop until cancelAt, re-pricing whenever the ask has passed our limit ----
    long repegAtMs = Workflow.currentTimeMillis() + pricing.repriceAfter().toMillis();
    String currentKey = intentKey;
    BigDecimal currentLimit = firstLimit;
    int repegs = 0;
    boolean repricing = true;
    boolean skipAudited = false;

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
        status = remember(exec.getOrderStatus(currentKey));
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
          deadlineLoop(
              false, input, context, config, exec, recon, currentKey, currentLimit, entrySignalId);
        }
        return;
      }

      // Re-price time?
      if (repricing && Workflow.currentTimeMillis() >= repegAtMs) {
        repricing = pricing.repeat();
        repegAtMs = Workflow.currentTimeMillis() + pricing.repriceAfter().toMillis();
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

        BigDecimal ask = usableAsk(quote, quoteError);
        if (ask == null && pricing.midpointFirst() && repegs == 0) {
          // Without a quote, do not wait the window out at the midpoint.
          ask = input.getDecisionTimeAsk();
        }
        BigDecimal repegLimit = computeRepegLimit(ask, currentLimit, maxLimit, pricing);
        if (repegLimit == null) {
          // No useful quote, the ask is still within our limit, or we are at the cap.
          if (!skipAudited) {
            skipAudited = true;
            logAuditBounded(
                input,
                KIND_ORDER_CANCEL_REQUESTED,
                subject(
                    "intent_key", currentKey,
                    "symbol", symbol,
                    "et_date", etDate,
                    "reason", "repeg_skipped"));
          }
          // Continue polling the current order.
          continue;
        }

        // B8: use settle() to cancel the current order; then decide.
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
          repegs++;
          String repegKey = childWfId + ":entry:repeg-" + repegs;
          OrderIntent repegIntent =
              buildIntent(input, config, contracts, repegKey, entrySignalId, repegLimit);
          OrderIntentResult repegResult = placeOrNull(exec, repegIntent);
          if (!isWorking(repegResult)) {
            finishNotWorking(
                repegResult,
                input,
                context,
                config,
                exec,
                recon,
                repegKey,
                repegLimit,
                entrySignalId);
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
                  "ask", ask,
                  "broker_target", brokerTarget,
                  "note", "repeg"));
          currentKey = repegKey;
          currentLimit = repegLimit;
          repegAtMs = Workflow.currentTimeMillis() + pricing.repriceAfter().toMillis();
          continue;
        }
        // LIVE (still working) or UNKNOWN (not proven gone): NO replacement now or later, keep
        // polling the current key. Two working orders could both fill.
        repricing = false;
        logAuditBounded(
            input,
            KIND_ORDER_CANCEL_FAILED,
            subject(
                "intent_key", currentKey,
                "symbol", symbol,
                "et_date", etDate,
                "reason",
                    settled.kind == SettleOutcome.Kind.LIVE
                        ? "cancel_rejected_at_repeg"
                        : "cancel_unconfirmed_at_repeg",
                "severity", "WARN"));
        // currentKey is unchanged — keep polling it.
      }
    }

    // ---- 8. At cancelAt: settle and handle per B9 ----
    deadlineLoop(
        false, input, context, config, exec, recon, currentKey, currentLimit, entrySignalId);
  }

  // ---- Placement results ----

  /** Places the order; null means the call failed and the broker may or may not hold the order. */
  private OrderIntentResult placeOrNull(ExecActivities exec, OrderIntent intent) {
    brokerOrderId = null;
    try {
      return remember(exec.placeOrder(intent));
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      return null;
    }
  }

  private OrderIntentResult remember(OrderIntentResult result) {
    if (result.getBrokerOrderId() != null) {
      brokerOrderId = result.getBrokerOrderId();
    }
    return result;
  }

  private static boolean isWorking(OrderIntentResult placed) {
    return placed != null && placed.getState() == OrderIntentResult.State.SUBMITTED;
  }

  /**
   * Ends the entry when a placement did not come back as a working order. A placement that failed
   * is looked up in the journal: ERRORED means the broker refused it. When the journal has no
   * broker order id, a cancel cannot reach the broker, so finding nothing is not proof that nothing
   * exists and the position is watched until {@link BounceRules#DEADLINE_MAX_WAIT}.
   */
  private void finishNotWorking(
      OrderIntentResult placed,
      BounceEntryWorkflowInput input,
      EntryContext context,
      StrategyConfig config,
      ExecActivities exec,
      ReconciliationExecActivity recon,
      String key,
      BigDecimal limit,
      String entrySignalId) {
    OrderIntentResult known = placed;
    if (known == null) {
      try {
        known = remember(exec.getOrderStatus(key));
      } catch (RuntimeException e) {
        if (isCancellation(e)) throw e;
      }
    }
    if (known != null && known.getState() == OrderIntentResult.State.ERRORED) {
      auditUnfilled(input, key, context.orderedContracts, limit, "rejected");
      return;
    }
    boolean ambiguous = known == null || known.getBrokerOrderId() == null;
    deadlineLoop(ambiguous, input, context, config, exec, recon, key, limit, entrySignalId);
  }

  // ---- B8: One settle routine for every cancel ----

  /**
   * Attempts to cancel {@code key} and determines the resulting settlement state.
   *
   * <ul>
   *   <li>Returns {@link SettleOutcome#filled} when the order was confirmed filled (from the cancel
   *       response or from the position read after a CANCELLED+0 / ERRORED / EXPIRED result).
   *   <li>Returns {@link SettleOutcome#none} when the cancel was confirmed and both reads succeeded
   *       and found nothing.
   *   <li>Returns {@link SettleOutcome#unknown} when at least one read failed or the cancel was not
   *       confirmed — the order state is indeterminate; do NOT place a replacement.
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
      cancelResult = remember(exec.cancelOrder(key));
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
    SettleOutcome found = doTwoReads(recon, tenantId, strategyId, occ, orderedQty);
    // "Nothing found" only proves the order is gone when the cancel said so. A cancel that threw
    // may
    // have left it working (Alpaca open orders are not listed), and FILLED means a lot is coming.
    boolean confirmedGone =
        !cancelThrew && cancelResult.getState() != OrderIntentResult.State.FILLED;
    return found.kind == SettleOutcome.Kind.NONE && !confirmedGone
        ? SettleOutcome.unknown()
        : found;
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
   * Settles the order. {@code ambiguous} means its placement was never confirmed, so finding
   * nothing counts as UNKNOWN. On LIVE/UNKNOWN, repeats settle every {@link
   * BounceRules#DEADLINE_RECHECK_INTERVAL} for up to {@link BounceRules#DEADLINE_MAX_WAIT}. After
   * that, books any position found and audits the rest at ERROR.
   *
   * <p>B9: "The deadline does not give up on a live order."
   */
  private void deadlineLoop(
      boolean ambiguous,
      BounceEntryWorkflowInput input,
      EntryContext context,
      StrategyConfig config,
      ExecActivities exec,
      ReconciliationExecActivity recon,
      String key,
      BigDecimal limit,
      String entrySignalId) {
    String tenantId = input.getTenantId();
    String strategyId = input.getStrategyId();
    String occ = input.getOcc();
    long contracts = context.orderedContracts;
    long startMs = Workflow.currentTimeMillis();

    while (true) {
      SettleOutcome settled = settle(exec, recon, key, contracts, tenantId, strategyId, occ);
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
      if (settled.kind == SettleOutcome.Kind.NONE && !ambiguous) {
        auditUnfilled(input, key, contracts, limit, "unfilled");
        return;
      }
      // LIVE, UNKNOWN, or nothing found for an order whose placement was never confirmed.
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
          auditUnfilled(input, key, contracts, limit, reason);
        }
        return;
      }
      // Wait and try again.
      Workflow.sleep(BounceRules.DEADLINE_RECHECK_INTERVAL);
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
      auditEntryFilled(
          input,
          context,
          filledQty,
          avgFillPrice,
          limitPrice,
          posWfId,
          recovery,
          "owner_already_running",
          null);
      return;
    }

    PositionWorkflowInput posInput =
        buildPositionInput(input, config, filledQty, avgFillPrice, limitPrice, entrySignalId);
    PositionWorkflow posChild = null;
    for (int attempt = 1; posChild == null; attempt++) {
      PositionWorkflow candidate =
          Workflow.newChildWorkflowStub(PositionWorkflow.class, positionOptions(input, posWfId));
      Async.function(candidate::run, posInput);
      try {
        Workflow.getWorkflowExecution(candidate).get();
        posChild = candidate;
      } catch (RuntimeException e) {
        if (isCancellation(e)) throw e;
        if (isAlreadyStarted(e)) {
          auditEntryFilled(
              input,
              context,
              filledQty,
              avgFillPrice,
              limitPrice,
              posWfId,
              recovery,
              "already_started_has_owner",
              null);
          return;
        }
        if (attempt == POSITION_START_ATTEMPTS) {
          auditEntryFilled(
              input,
              context,
              filledQty,
              avgFillPrice,
              limitPrice,
              posWfId,
              recovery,
              "position_workflow_start_failed",
              "ERROR");
          return;
        }
        Workflow.sleep(POSITION_START_RETRY);
      }
    }

    // The lot has an owner now. The two calls below are best-effort: a failure is noted on the row.
    String note = null;
    try {
      posChild.onFill(
          new FillSignalPayload()
              .withBrokerOrderId(brokerOrderId)
              .withFilledQty(filledQty)
              .withAvgFillPrice(avgFillPrice)
              .withFilledAt(workflowNow()));
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      note = "on_fill_signal_failed";
    }
    try {
      positionLookup.cachePositionMapping(tenantId, strategyId, occ, posWfId);
    } catch (RuntimeException e) {
      if (isCancellation(e)) throw e;
      note =
          note == null ? "cache_position_mapping_failed" : note + ",cache_position_mapping_failed";
    }
    auditEntryFilled(
        input,
        context,
        filledQty,
        avgFillPrice,
        limitPrice,
        posWfId,
        recovery,
        note,
        note == null ? null : "WARN");
  }

  private static ChildWorkflowOptions positionOptions(
      BounceEntryWorkflowInput input, String posWfId) {
    Map<String, Object> sa = new HashMap<>();
    sa.put(
        "TenantStrategy", WorkflowIds.tenantStrategy(input.getTenantId(), input.getStrategyId()));
    sa.put("ContractSymbol", input.getOcc());
    return ChildWorkflowOptions.newBuilder()
        .setWorkflowId(posWfId)
        .setParentClosePolicy(ParentClosePolicy.PARENT_CLOSE_POLICY_ABANDON)
        .setSearchAttributes(sa)
        .build();
  }

  private static boolean isAlreadyStarted(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof WorkflowExecutionAlreadyStarted) {
        return true;
      }
    }
    return false;
  }

  private void auditEntryFilled(
      BounceEntryWorkflowInput input,
      EntryContext context,
      long filledQty,
      BigDecimal avgFillPrice,
      BigDecimal limitPrice,
      String posWfId,
      String recovery,
      String note,
      String severity) {
    Map<String, Object> s =
        subject(
            "symbol",
            input.getSymbol(),
            "et_date",
            input.getEtDate(),
            "option_symbol",
            input.getOcc(),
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
            recovery);
    if (note != null) {
      s.put("note", note);
    }
    if (severity != null) {
      s.put("severity", severity);
    }
    logAuditBounded(input, KIND_ENTRY_FILLED, s);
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

  /** An entry already waiting for a fill at a deploy keeps the pricing it started with. */
  BounceRules.EntryPricing entryPricing() {
    int version = Workflow.getVersion("bounce-entry-chase-v1", Workflow.DEFAULT_VERSION, 2);
    if (version >= 2) {
      return BounceRules.ENTRY_PRICING;
    }
    return version == 1 ? BounceRules.ENTRY_PRICING_V3 : BounceRules.ENTRY_PRICING_V2;
  }

  /** The decision-time midpoint when the pricing starts there and the bid is usable. */
  private static BigDecimal firstLimit(
      BounceEntryWorkflowInput input, BounceRules.EntryPricing pricing, BigDecimal askLimit) {
    BigDecimal bid = input.getDecisionTimeBid();
    BigDecimal ask = input.getDecisionTimeAsk();
    if (!pricing.midpointFirst() || bid == null || bid.signum() <= 0 || bid.compareTo(ask) > 0) {
      return askLimit;
    }
    return OptionTick.round(bid.add(ask).multiply(new BigDecimal("0.5")));
  }

  private static BigDecimal withRoom(BigDecimal ask, BounceRules.EntryPricing pricing) {
    return OptionTick.round(ask.multiply(BigDecimal.ONE.add(pricing.room())));
  }

  private static BigDecimal usableAsk(OptionQuoteResult quote, String quoteError) {
    return quoteError == null && quote != null && quote.getStatus() == OptionQuoteResult.Status.OK
        ? quote.getAsk()
        : null;
  }

  /**
   * The next limit, or {@code null} to leave the order alone: no usable ask, the ask is still
   * within our limit (the order can fill as it is), or the limit is already at the cap. After the
   * first order each step is more than {@code room} above the last, so the cap is reached within a
   * few.
   */
  private static BigDecimal computeRepegLimit(
      BigDecimal ask,
      BigDecimal currentLimit,
      BigDecimal maxLimit,
      BounceRules.EntryPricing pricing) {
    if (ask == null || OptionTick.round(ask).compareTo(currentLimit) <= 0) {
      return null;
    }
    BigDecimal candidate = withRoom(ask, pricing).min(maxLimit);
    return candidate.compareTo(currentLimit) > 0 ? candidate : null;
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
    event.setCorrelationId("bounce/" + input.getEtDate() + "/" + input.getSymbol());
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
