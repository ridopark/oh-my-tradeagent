package com.ohmytradeagent.orchestrator.workflows;

import com.ohmytradeagent.contract.ArmContext;
import com.ohmytradeagent.contract.AuditEvent;
import com.ohmytradeagent.contract.EquityQuoteResult;
import com.ohmytradeagent.contract.EquityTick;
import com.ohmytradeagent.contract.FillSignalPayload;
import com.ohmytradeagent.contract.FireDecision;
import com.ohmytradeagent.contract.GetEquityQuoteRequest;
import com.ohmytradeagent.contract.GetOptionQuoteRequest;
import com.ohmytradeagent.contract.OptionQuoteResult;
import com.ohmytradeagent.contract.OrderIntent;
import com.ohmytradeagent.contract.OrderIntentResult;
import com.ohmytradeagent.contract.PositionWorkflowInput;
import com.ohmytradeagent.contract.StrategyConfig;
import com.ohmytradeagent.contract.SubscribeEquityRequest;
import com.ohmytradeagent.contract.SubscribeEquityResult;
import com.ohmytradeagent.contract.WatchlistTriggerPayload;
import com.ohmytradeagent.contract.activities.EntryLiquidityActivity;
import com.ohmytradeagent.contract.activities.GetEquityQuoteActivity;
import com.ohmytradeagent.contract.activities.MarketCalendarActivity;
import com.ohmytradeagent.contract.identity.WorkflowIds;
import com.ohmytradeagent.orchestrator.activities.AuditActivities;
import com.ohmytradeagent.orchestrator.activities.ContractActivities;
import com.ohmytradeagent.orchestrator.activities.EntryUniverseActivities;
import com.ohmytradeagent.orchestrator.activities.EventDayActivities;
import com.ohmytradeagent.orchestrator.activities.ExecActivities;
import com.ohmytradeagent.orchestrator.activities.GetOptionQuoteActivity;
import com.ohmytradeagent.orchestrator.activities.MarketCalendarActivities;
import com.ohmytradeagent.orchestrator.activities.PositionLookupActivities;
import com.ohmytradeagent.orchestrator.activities.RiskActivities;
import com.ohmytradeagent.orchestrator.activities.SubscribeEquityActivity;
import com.ohmytradeagent.orchestrator.activities.TriggerFireDecider;
import com.ohmytradeagent.orchestrator.domain.ContractResolveInput;
import com.ohmytradeagent.orchestrator.domain.ContractResolveResult;
import com.ohmytradeagent.orchestrator.domain.EntryStateMachine;
import com.ohmytradeagent.orchestrator.domain.EntryStateMachine.Decision;
import com.ohmytradeagent.orchestrator.domain.ExpirySelector;
import com.ohmytradeagent.orchestrator.domain.OptionTick;
import com.ohmytradeagent.orchestrator.domain.RiskDecision;
import com.ohmytradeagent.orchestrator.domain.Sizing;
import com.ohmytradeagent.orchestrator.domain.Sizing.SizingOutcome;
import com.ohmytradeagent.orchestrator.domain.TradingCalendar;
import io.temporal.activity.ActivityOptions;
import io.temporal.api.enums.v1.ParentClosePolicy;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.ChildWorkflowOptions;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Child workflow: one watchlist-trigger leg, fires at most once.
 *
 * <p>Carries {@code Workflow.getVersion} gates ({@code watchlist-equity-resubscribe} for the
 * pre-open equity-subscribe deferral; {@code watchlist-arm-occ-resolve} for the display-only OCC
 * resolution at arm); otherwise net-new. Determinism: the body reads no wall clock and no RNG
 * except via {@code Workflow.*} helpers and Activity results.
 *
 * <p>Loop discipline mirrors {@code PositionWorkflowImpl}: the {@code equityTick}/{@code cancel}
 * signal handlers only enqueue/flag; one main loop {@code Workflow.await}s the predicate union and
 * drains the buffered ticks in a fixed order, feeding non-stale ticks to the pure {@link
 * EntryStateMachine}. History bounding mirrors {@code KillSwitchWorkflowImpl}: continue-as-new at a
 * history watermark, carrying {@code {state, prev, et_date, fired}} — never mid-fire.
 */
public class WatchlistTriggerWorkflowImpl implements WatchlistTriggerWorkflow {

  static final String MARKET_DATA_TASK_QUEUE = "market-data";

  // Backstop history bound (mirrors KillSwitchWorkflowImpl.historyLengthWatermark).
  // Package-private,
  // non-final so tests can lower it to exercise the continue-as-new path.
  static long historyLengthWatermark = 10_000L;

  private static final String KIND_TRIGGER_ARMED = "TriggerArmed";
  private static final String KIND_TRIGGER_SKIPPED = "TriggerSkipped";
  private static final String KIND_TRIGGER_CANCELLED = "TriggerCancelled";
  private static final String KIND_TRIGGER_FIRE_REJECTED = "TriggerFireRejected";
  private static final String KIND_ORDER_SUBMITTED = "OrderSubmitted";
  private static final String KIND_ENTRY_FILLED = "EntryFilled";
  private static final String KIND_ENTRY_UNFILLED = "TriggerEntryUnfilled";
  private static final String KIND_FEED_STALE = "TriggerFeedStale";

  /**
   * #848: the feed went SILENT — distinct from {@link #KIND_FEED_STALE}, which means a tick arrived
   * and was marked stale. Silence means no tick arrived at all, which is what a market-data restart
   * looks like from in here: the in-process subscription registry is gone, the activity already
   * COMPLETED so Temporal never retries it, and the leg would otherwise await until EOD and read as
   * "no trigger today" rather than "the feed was lost".
   */
  private static final String KIND_FEED_SILENT = "TriggerFeedSilent";

  private static final String KIND_TRIGGER_SUBSCRIPTION_UNAVAILABLE =
      "TriggerSubscriptionUnavailable";
  private static final String KIND_TRIGGER_SUBSCRIPTION_DEFERRED = "TriggerSubscriptionDeferred";

  // getVersion change id for the pre-open equity-subscribe deferral. In-flight/old legs replay on
  // DEFAULT_VERSION (no new timer command); new legs get the deferred re-subscribe.
  private static final String VERSION_EQUITY_RESUBSCRIBE = "watchlist-equity-resubscribe";

  /**
   * #848 feed-silence watchdog: adds a repeating timer, so in-flight legs must replay unchanged.
   */
  private static final String VERSION_EQUITY_SILENCE_WATCHDOG =
      "watchlist-equity-silence-watchdog-v1";

  /**
   * Quiet is not silent: re-attach first, and audit {@link #KIND_FEED_SILENT} only when market-data
   * reports that prices really stopped. Moves the audit after the activity, so older legs replay
   * unchanged.
   */
  private static final String VERSION_QUIET_NOT_SILENT = "watchlist-equity-quiet-not-silent-v1";

  // getVersion change id for resolving the leg's OCC at arm (display-only, for entryProximity).
  private static final String VERSION_ARM_OCC_RESOLVE = "watchlist-arm-occ-resolve";
  // Issue #165 port to the watchlist path: gate the new EntryFilled-log + child-start commands the
  // cancel-on-filled adoption emits. Pre-fix histories (DEFAULT_VERSION) replay the legacy
  // TriggerEntryUnfilled path deterministically; new legs (v>=1) inspect the cancel result and
  // adopt the lot inline when the broker filled inside the TTL/cancel race. Capturing the
  // cancelOrder result does NOT add a command (cancelOrder is already on this path); only the
  // adoption branch's audit + child start are new and thus gated.
  private static final String VERSION_TTL_FILLED_ADOPTION = "watchlist-ttl-filled-adoption-v1";
  // getVersion change id for the defense-in-depth getOrderStatus re-check on the entry TTL-expiry
  // branch (PLAN-2026-07-06 Phase 1). VERSION_TTL_FILLED_ADOPTION above only adopts when the single
  // cancelOrder call surfaces state=FILLED; the 2026-07-06 SPY incident showed the journal
  // terminalized FILLED (WS listener) at 14:39:55.992 while cancelOrder returned non-FILLED, so the
  // lot orphaned until the 5-min recon sweep adopted it ~5s later. At v>=1, when inline
  // cancel-on-filled adoption did NOT fire, the timeout branch re-reads broker truth via
  // exec.getOrderStatus(intentKey) and adopts the lot inline. A NEW change id (NOT
  // VERSION_TTL_FILLED_ADOPTION): the getOrderStatus activity call + any resulting adoption
  // commands
  // are new on the timeout path, so a pre-fix history (DEFAULT_VERSION) must replay WITHOUT them
  // via
  // the legacy TriggerEntryUnfilled path. Package-private so WatchlistTriggerWorkflowImplTest can
  // pin
  // the literal (the gate is load-bearing for in-flight-leg determinism).
  static final String VERSION_ENTRY_GETORDERSTATUS_RECONCILE =
      "watchlist-entry-getorderstatus-reconcile-v1";
  // Distinct `recovery` subject labels so the adoption evidence distinguishes the cancel-on-filled
  // path from the getOrderStatus defense-in-depth re-check (both reuse the EntryFilled audit kind).
  private static final String RECOVERY_CANCEL_ON_FILLED = "cancel_on_filled";
  private static final String RECOVERY_GETORDERSTATUS_RECONCILE = "getorderstatus_reconcile";
  // getVersion change id for seeding the Redis position-cache (OCC -> PositionWorkflow id) when a
  // child PositionWorkflow starts. Closes the recon false-orphan gap: the other two entry paths
  // (CopytradeSignalWorkflowImpl, AdoptionWorkflowImpl) already seed the cache, so recon's
  // owner-lookup hits Redis before the lagged Visibility index; the watchlist path was the only
  // gap. A new change id (NOT VERSION_TTL_FILLED_ADOPTION): a pre-fix history
  // mid-startPositionWorkflow
  // at deploy must replay WITHOUT the new cachePositionMapping command (preserving the v=0
  // byte-identical happy-path command stream).
  private static final String VERSION_POSITION_CACHE = "watchlist-position-cache-v1";
  // getVersion change id for seeding the armed-watchlist Redis set on arm (so the BFF enumerates
  // the
  // armed legs from Redis instead of a lagging listExecutions visibility query). A NEW change id: a
  // pre-fix history mid-arm at deploy must replay WITHOUT the new cacheArmedLeg command, preserving
  // the v=0 byte-identical command stream.
  // Package-private so WatchlistTriggerWorkflowImplTest can pin the literal (the gate is
  // load-bearing
  // for in-flight-leg determinism).
  static final String VERSION_ARMED_CACHE = "watchlist-armed-cache-v1";
  // getVersion change id for the EOD entry cutoff (root cause of the 2026-06-24 orphan: a leg fired
  // at 15:33 ET, 3 min after its own force_close_eod_et=15:30, and could not flatten before the
  // 16:00 close). New change id: a pre-fix history mid-fire at deploy must replay WITHOUT the new
  // guard's logAudit command, preserving the v=0 byte-identical command stream.
  static final String VERSION_EOD_ENTRY_GUARD = "watchlist-eod-entry-guard-v1";

  /**
   * PLAN-2026-12-21 Phase 2: confirm a BREAKOUT cross against the stock's quote before buying. Adds
   * an activity call (and, on a reject, an audit) between FIRE and the fire path, so a pre-change
   * history that reached FIRE must replay on DEFAULT_VERSION without them. Package-private so the
   * replay test can pin the literal.
   */
  static final String VERSION_CONFIRM_ON_FIRE = "watchlist-confirm-on-fire-v1";

  /**
   * How far the quote's mid may sit on the not-fired side of the level and still confirm: 0.1%.
   * Wide enough for a genuine cross whose mid lags the last trade by a tick; the 2026-12-21 SPY
   * print fired with the mid 0.32% above a BELOW 728 level.
   */
  static final BigDecimal CONFIRM_TOLERANCE = new BigDecimal("0.001");

  // 16:00 ET regular-session close — the cutoff reference when force_close_eod_et is unset. Mirrors
  // MarketCalendarActivitiesImpl.MARKET_CLOSE_TIME (which is package-private to that class).
  private static final LocalTime MARKET_CLOSE_TIME = LocalTime.of(16, 0);

  private static final ActivityOptions DEFAULT_OPTIONS =
      ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build();

  // Dedicated short-timeout stub for the best-effort armed-cache seed. A 5s StartToCloseTimeout and
  // minimal retries mean a Redis outage can never block the live arm: the impl already swallows
  // Redis errors (returns fast), and even a hung Redis cannot stall the trigger past 5s.
  private static final ActivityOptions ARMED_CACHE_OPTIONS =
      ActivityOptions.newBuilder()
          .setStartToCloseTimeout(Duration.ofSeconds(5))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
          .build();

  private static final ActivityOptions MARKET_DATA_OPTIONS =
      ActivityOptions.newBuilder()
          .setTaskQueue(MARKET_DATA_TASK_QUEUE)
          .setStartToCloseTimeout(Duration.ofSeconds(10))
          .build();

  /**
   * Liquidity reads for the entry filters: bounded (two attempts, 8s overall) so a market-data
   * outage rejects the entry as "unavailable" instead of holding the trigger in retry.
   */
  private static final ActivityOptions LIQUIDITY_OPTIONS =
      ActivityOptions.newBuilder()
          .setTaskQueue(MARKET_DATA_TASK_QUEUE)
          .setStartToCloseTimeout(Duration.ofSeconds(3))
          .setScheduleToCloseTimeout(Duration.ofSeconds(8))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
          .build();

  /**
   * The confirm-on-fire quote read: two attempts, 20s overall, so a slow or missing market-data
   * worker rejects the fire as {@code confirm_unavailable} instead of holding the leg. The
   * schedule-to-close bound matters: start-to-close never starts counting while no worker polls.
   */
  private static final ActivityOptions CONFIRM_QUOTE_OPTIONS =
      ActivityOptions.newBuilder()
          .setTaskQueue(MARKET_DATA_TASK_QUEUE)
          .setStartToCloseTimeout(Duration.ofSeconds(10))
          .setScheduleToCloseTimeout(Duration.ofSeconds(20))
          .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(2).build())
          .build();

  private final AuditActivities audit =
      Workflow.newActivityStub(AuditActivities.class, DEFAULT_OPTIONS);
  private final EntryUniverseActivities entryUniverse =
      Workflow.newActivityStub(EntryUniverseActivities.class, DEFAULT_OPTIONS);
  private final EntryLiquidityActivity entryLiquidity =
      Workflow.newActivityStub(EntryLiquidityActivity.class, LIQUIDITY_OPTIONS);
  private final MarketCalendarActivities calendar =
      Workflow.newActivityStub(MarketCalendarActivities.class, DEFAULT_OPTIONS);
  private final RiskActivities risk =
      Workflow.newActivityStub(RiskActivities.class, DEFAULT_OPTIONS);
  private final EventDayActivities eventDay =
      Workflow.newActivityStub(EventDayActivities.class, DEFAULT_OPTIONS);
  private final ContractActivities contract =
      Workflow.newActivityStub(ContractActivities.class, DEFAULT_OPTIONS);
  private final TriggerFireDecider fireDecider =
      Workflow.newActivityStub(TriggerFireDecider.class, DEFAULT_OPTIONS);
  private final SubscribeEquityActivity subscribeEquity =
      Workflow.newActivityStub(SubscribeEquityActivity.class, MARKET_DATA_OPTIONS);
  private final GetOptionQuoteActivity optionQuote =
      Workflow.newActivityStub(GetOptionQuoteActivity.class, MARKET_DATA_OPTIONS);
  private final GetEquityQuoteActivity equityQuote =
      Workflow.newActivityStub(GetEquityQuoteActivity.class, CONFIRM_QUOTE_OPTIONS);
  private final PositionLookupActivities positionLookup =
      Workflow.newActivityStub(PositionLookupActivities.class, DEFAULT_OPTIONS);
  // Best-effort armed-cache seed on a short-timeout stub: a Redis outage must not stall the live
  // arm
  // (see ARMED_CACHE_OPTIONS). Separate from positionLookup so isPositionWorkflowRunning keeps its
  // own 10s budget.
  private final PositionLookupActivities armedCacheLookup =
      Workflow.newActivityStub(PositionLookupActivities.class, ARMED_CACHE_OPTIONS);

  // Lazily built from config.broker_target (mirrors CopytradeSignalWorkflowImpl.exec): the order
  // path and the Alpaca trading-calendar lookup both route to broker-<broker_target>.
  private ExecActivities exec;
  private MarketCalendarActivity tradingCalendar;

  // Signal-buffered state: handlers only enqueue/flag.
  private final ArrayDeque<EquityTick> pendingTicks = new ArrayDeque<>();
  private boolean cancelRequested;

  /**
   * How long the leg tolerates feed silence before re-attaching. Deliberately a constant, not
   * config: {@code equity_emit_delta_pct} defaults to 0.0005 (0.05%), and a quiet name can stay
   * inside that band for longer than this, so the re-subscribe also asks market-data whether prices
   * are still arriving ({@link #FEED_STOPPED_AGE}). A re-subscribe is idempotent per (ticker,
   * workflowId) since #848 Phase 1, so a spurious fire costs ONE activity call that returns the
   * existing subscription — which is what lets this be short rather than cautious.
   *
   * <p>The watchdog sleeps the time REMAINING in the window rather than polling on a fixed cadence,
   * so silence is detected within ONE window of the last tick. A fixed cadence would have made the
   * real worst case ~2x this value, which {@code feedSilence_isDetectedWithinOneWindow_notTwo}
   * pins.
   */
  static final Duration FEED_SILENCE_WINDOW = Duration.ofMinutes(5);

  /**
   * A price older than this at market-data means the feed stopped rather than the ticker resting.
   */
  static final Duration FEED_STOPPED_AGE = Duration.ofMinutes(1);

  /** Workflow-clock millis of the last evidence the feed was alive. Never a wall-clock read. */
  private long lastFeedActivityMillis;

  /**
   * True once a subscribe has reported SUBSCRIBED (or a resumed run inherited a live subscription).
   * The watchdog only acts when the feed was believed live and then went quiet; a never-established
   * feed is already covered loudly by the deferred / unavailable audits.
   */
  private boolean feedLive;

  private FillSignalPayload fillEvent;

  // Hoisted from run() so entryProximity() can read live entry state. Rebuilt + re-seeded from
  // carried state on every run (incl. each continue-as-new), so the query stays correct after a
  // resume. Null only in the window before run() assigns them; the query is null-safe.
  private EntryStateMachine machine;
  private WatchlistTriggerPayload activePayload;
  // OCC the leg would buy, resolved at arm (display-only, for entryProximity's indicative option
  // premium). Null until resolved / on a resolution failure. Re-derived on each run from the same
  // deterministic inputs, so it stays correct across continue-as-new.
  private String resolvedOcc;

  @Override
  public void equityTick(EquityTick tick) {
    pendingTicks.add(tick);
    // Signal handlers may run before run() gets the CPU; currentTimeMillis() is
    // replay-deterministic.
    lastFeedActivityMillis = Workflow.currentTimeMillis();
  }

  @Override
  public void cancel() {
    cancelRequested = true;
  }

  @Override
  public void onFill(FillSignalPayload event) {
    this.fillEvent = event;
  }

  @Override
  public EntryProximityView entryProximity() {
    // Null window: query raced run() before it assigned the machine/payload. Same guard pattern as
    // PositionWorkflowImpl.positionState().
    if (machine == null || activePayload == null) {
      return new EntryProximityView("", "", null, null, null, null, "INITIALIZING", null);
    }
    return new EntryProximityView(
        activePayload.getTicker(),
        machine.direction().name(),
        machine.level(),
        machine.bandLow(),
        machine.bandHigh(),
        machine.prev(),
        machine.state().name(),
        resolvedOcc);
  }

  @Override
  public String run(WatchlistTriggerWorkflowInput input) {
    WatchlistTriggerPayload payload = input.getPayload();
    this.activePayload = payload;
    StrategyConfig config = input.getConfig();
    this.exec = ExecActivitiesFactory.forTarget(config.getBrokerTarget().value());
    this.tradingCalendar =
        Workflow.newActivityStub(
            MarketCalendarActivity.class,
            ActivityOptions.newBuilder()
                .setTaskQueue(ExecActivitiesFactory.taskQueueFor(config.getBrokerTarget().value()))
                .setStartToCloseTimeout(Duration.ofSeconds(15))
                .build());

    machine =
        new EntryStateMachine(
            entryMode(config),
            EntryStateMachine.directionOf(payload.getDirection()),
            payload.getTrigger(),
            gapTolerance(config));
    machine.seed(input.getCarriedState(), input.getCarriedPrev());

    // Resolve the OCC the leg would buy (the same resolution fire() uses) so entryProximity can
    // show
    // an indicative option premium for the un-fired leg. Display-only and best-effort: a resolution
    // failure leaves resolvedOcc null (the dashboard shows "-"); it never blocks arming or changes
    // the fire path (which re-resolves independently). Runs every run (incl. continue-as-new) from
    // the same deterministic inputs. getVersion-gated so in-flight/old legs replay unchanged.
    if (Workflow.getVersion(VERSION_ARM_OCC_RESOLVE, Workflow.DEFAULT_VERSION, 1) >= 1) {
      try {
        LocalDate expiry = resolveExpiry(payload, config);
        ContractResolveResult resolved =
            contract.resolve(
                new ContractResolveInput(
                    payload.getTenantId(),
                    payload.getTicker(),
                    expiry,
                    payload.getStrike(),
                    payload.getRight().value()));
        resolvedOcc = resolved.optionSymbol();
      } catch (RuntimeException e) {
        // Best-effort display resolution: leave resolvedOcc null on any failure.
        resolvedOcc = null;
      }
    }

    // Only audit + (re)subscribe on the first run, not on each continue-as-new resumption. On a
    // resumed run the existing subscription (keyed to the SAME workflow id) keeps signalling ticks
    // into the new run, so re-subscribing here would stack a duplicate listener per resume.
    boolean firstRun = input.getEtDate() == null;
    if (!firstRun) {
      // A continue-as-new resumption deliberately does NOT re-subscribe: the existing subscription
      // is keyed to the SAME workflow id and keeps signalling into the new run. So the feed is
      // believed live here for exactly the reason the re-subscribe is skipped, and the silence
      // watchdog must carry over — otherwise a resumed leg loses its protection.
      markFeedLive();
    }
    if (firstRun) {
      logAudit(
          payload,
          KIND_TRIGGER_ARMED,
          subject(
              "ticker", payload.getTicker(),
              "direction", payload.getDirection().value(),
              "trigger", payload.getTrigger(),
              "entry_mode", entryMode(config).value(),
              "size_multiplier", input.getSizeMultiplier()));

      // Seed the armed-watchlist Redis set so the BFF enumerates this armed leg from Redis instead
      // of a lagging listExecutions visibility query. Best-effort + version-gated: the activity
      // impl
      // swallows Redis errors and runs on a short-timeout stub, so a Redis outage can never fail or
      // stall arming. getVersion read in a deterministic position; a pre-fix (v=0) replay takes no
      // new command. The workflow id is stable across continue-as-new and SADD is idempotent, so a
      // re-arm/replay is a safe no-op (no eviction from the workflow; the key's 2-day TTL reaps
      // it).
      if (Workflow.getVersion(VERSION_ARMED_CACHE, Workflow.DEFAULT_VERSION, 1) >= 1) {
        try {
          armedCacheLookup.cacheArmedLeg(
              payload.getTenantId(),
              payload.getStrategyId(),
              payload.getEtDate(),
              Workflow.getInfo().getWorkflowId());
        } catch (RuntimeException e) {
          // Best-effort cache seed: the impl swallows a fast Redis-down RuntimeException, but a
          // HUNG Redis blocks until the 5s StartToClose fires SERVER-SIDE, raising an
          // ActivityFailure (a RuntimeException) here. Swallow it so the arm continues — the cache
          // is a display hint, never a gate (DestroyWorkflowThreadError is an Error, not caught, so
          // replay stays safe). Mirrors the best-effort OCC-resolve block above.
        }
      }

      // Start the streaming equity subscription (async); it signals equityTick back into this id.
      // The activity does NOT throw on GATED/FAILED — it returns the disposition — so inspect the
      // Promise synchronously (it resolves fast) and emit a LOUD audit on any non-SUBSCRIBED
      // status.
      // GATED is the default ship posture (stock WS URL unset): no ticks ever arrive, so without
      // this audit the leg would silently await until EOD. We still continue to the await/EOD path
      // (the fail-safe is the EOD cancel), but the dead-feed condition is now observable.
      SubscribeEquityResult subResult = subscribeAsync(payload, config).get();
      if (subResult != null && subResult.getStatus() == SubscribeEquityResult.Status.SUBSCRIBED) {
        markFeedLive();
      }
      if (subResult == null || subResult.getStatus() != SubscribeEquityResult.Status.SUBSCRIBED) {
        boolean gated =
            subResult != null && subResult.getStatus() == SubscribeEquityResult.Status.GATED;
        int resubVersion =
            Workflow.getVersion(VERSION_EQUITY_RESUBSCRIBE, Workflow.DEFAULT_VERSION, 1);
        Duration untilOpen = gated ? calendar.durationUntilRthOpenEt() : null;
        if (resubVersion >= 1
            && gated
            && untilOpen != null
            && !untilOpen.isZero()
            && !untilOpen.isNegative()) {
          // Armed PRE-OPEN: SubscribeEquityActivity gates equity subscriptions to RTH, so the leg
          // would otherwise sit feedless (and unfireable) until EOD. Defer and re-attach the feed
          // at
          // the open in a side coroutine (same pattern as the EOD timer below); the main loop keeps
          // awaiting ticks, which start flowing once the retry subscribes at 09:30 ET.
          logAudit(
              payload,
              KIND_TRIGGER_SUBSCRIPTION_DEFERRED,
              subject("ticker", payload.getTicker(), "defer_secs", untilOpen.toSeconds()));
          final Duration deferUntilOpen = untilOpen;
          Async.procedure(
              () -> {
                Workflow.newTimer(deferUntilOpen).get();
                SubscribeEquityResult retry = subscribeAsync(payload, config).get();
                if (retry != null && retry.getStatus() == SubscribeEquityResult.Status.SUBSCRIBED) {
                  markFeedLive();
                }
                if (retry == null || retry.getStatus() != SubscribeEquityResult.Status.SUBSCRIBED) {
                  logAudit(
                      payload,
                      KIND_TRIGGER_SUBSCRIPTION_UNAVAILABLE,
                      subject(
                          "ticker",
                          payload.getTicker(),
                          "status",
                          retry == null ? "null" : retry.getStatus().value(),
                          "detail",
                          retry == null ? "" : retry.getError(),
                          "phase",
                          "rth_open_retry"));
                }
              });
        } else {
          logAudit(
              payload,
              KIND_TRIGGER_SUBSCRIPTION_UNAVAILABLE,
              subject(
                  "ticker",
                  payload.getTicker(),
                  "status",
                  subResult == null ? "null" : subResult.getStatus().value(),
                  "detail",
                  subResult == null ? "" : subResult.getError()));
        }
      }
    }

    // EOD timer: a Workflow.newTimer over the calendar-supplied duration (no wall-clock read).
    // Fail-safe on a null/zero/negative duration (mirrors WatchlistTriggerSessionWorkflowImpl):
    // treat as "EOD now" so the leg cancels un-fired instead of NPEing on eodIn.isZero().
    final boolean[] eodFired = {false};
    Duration eodIn = calendar.durationUntilEodEt();
    if (eodIn == null || eodIn.isZero() || eodIn.isNegative()) {
      eodFired[0] = true;
    } else {
      // Side-effecting timer callback in its own coroutine: await the timer, then set the flag.
      // Avoids thenApply, whose value-returning lambda completes the derived promise with any
      // thrown
      // exception INSTEAD of running the side-effect, silently swallowing the eodFired flag.
      final Duration eod = eodIn;
      Async.procedure(
          () -> {
            Workflow.newTimer(eod).get();
            eodFired[0] = true;
          });
    }

    // #848 feed-silence watchdog. A market-data restart drops the in-process subscription registry;
    // the subscribe Activity already COMPLETED, so Temporal never retries it, and nothing
    // in-process
    // survives to notice (the activity's own no-tick watchdog dies with the pod). From in here the
    // only evidence is silence, so the leg watches for it and re-attaches its own feed.
    //
    // Version-gated because it adds a repeating timer: a v=0 replay of an in-flight leg takes no
    // new
    // command. Safe to re-dispatch at all only because #848 Phase 1 made subscribeEquity idempotent
    // per (ticker, workflowId) — before that, this would have stacked a duplicate listener per
    // fire.
    if (Workflow.getVersion(VERSION_EQUITY_SILENCE_WATCHDOG, Workflow.DEFAULT_VERSION, 1) >= 1) {
      Async.procedure(() -> runFeedSilenceWatchdog(payload, config, eodFired));
    }

    while (true) {
      Workflow.await(() -> !pendingTicks.isEmpty() || cancelRequested || eodFired[0]);

      // Fixed drain order: cancel and EOD are terminal; otherwise feed buffered ticks. Note the EOD
      // branch below requires pendingTicks to be empty, so any ticks buffered before the EOD timer
      // fired are drained through the state machine first (a last in-band cross can still FIRE).
      if (cancelRequested) {
        logAudit(payload, KIND_TRIGGER_CANCELLED, subject("ticker", payload.getTicker()));
        return outcome(payload, "cancelled");
      }
      if (eodFired[0] && pendingTicks.isEmpty()) {
        logAudit(
            payload,
            KIND_TRIGGER_CANCELLED,
            subject("ticker", payload.getTicker(), "reason", "eod"));
        return outcome(payload, "eod_cancelled");
      }

      Decision decision = Decision.NONE;
      BigDecimal decidingLast = null; // the price that produced the decision
      while (!pendingTicks.isEmpty() && decision == Decision.NONE) {
        EquityTick tick = pendingTicks.poll();
        if (Boolean.TRUE.equals(tick.getStale())) {
          // Never transition on a stale/halted print; a loud audit (no silent dead feed).
          logAudit(
              payload,
              KIND_FEED_STALE,
              subject("ticker", payload.getTicker(), "last", tick.getLast()));
          continue;
        }
        decision = machine.onTick(tick.getLast());
        decidingLast = tick.getLast();
      }

      if (decision == Decision.FIRE) {
        // PLAN-2026-12-21 Phase 2: a BREAKOUT fire buys only once the stock's quote agrees. A
        // rejected confirm re-armed the machine, so the leg falls through and keeps watching.
        // RETEST, and a pre-change history replaying on DEFAULT_VERSION, fire as before.
        boolean confirmOnFire =
            entryMode(config) == StrategyConfig.EntryMode.BREAKOUT
                && Workflow.getVersion(VERSION_CONFIRM_ON_FIRE, Workflow.DEFAULT_VERSION, 1) >= 1;
        if (!confirmOnFire || confirmCross(payload, decidingLast)) {
          // Fire exactly once, then complete. Never continue-as-new mid-fire.
          return fire(payload, config, input.getSizeMultiplier());
        }
      }
      if (decision == Decision.SKIP) {
        logAudit(
            payload,
            KIND_TRIGGER_SKIPPED,
            subject("ticker", payload.getTicker(), "state", machine.state().name()));
        return outcome(payload, "skipped");
      }

      // Backstop history bound (mirror KillSwitchWorkflowImpl). Safe here: we have NOT fired (the
      // FIRE branch returns above before reaching this point, unless its confirm rejected and
      // re-armed), so continue-as-new is never mid-fire.
      if (Workflow.getInfo().getHistoryLength() > historyLengthWatermark) {
        Workflow.continueAsNew(carryForward(input, machine));
        // continueAsNew throws DestroyWorkflowThreadError — unreachable below.
      }
    }
  }

  /**
   * Reads the stock's NBBO and checks that its mid agrees with the cross that just fired. On the
   * 2026-12-21 incident a 726.8977 contingent-trade print fired SPY BELOW 728 while the NBBO was
   * 730.36 x 730.37; the mid vetoes that fire.
   *
   * <p>Returns true to go on to {@link #fire}. Otherwise audits {@code TriggerFireRejected}, places
   * no order, and re-arms the machine so the leg needs a fresh cross: from the mid when the quote
   * was usable ({@code confirm_failed}), from the next tick when it was not ({@code
   * confirm_unavailable}), so a tick still past the level cannot fire on its own.
   */
  private boolean confirmCross(WatchlistTriggerPayload payload, BigDecimal tickLast) {
    GetEquityQuoteRequest req =
        new GetEquityQuoteRequest()
            .withSchemaVersion(1L)
            .withTenantId(payload.getTenantId())
            .withStrategyId(payload.getStrategyId())
            .withTicker(payload.getTicker());
    EquityQuoteResult quote = null;
    String problem;
    try {
      quote = equityQuote.getEquityQuote(req);
      problem = confirmQuoteProblem(quote);
    } catch (ActivityFailure e) {
      problem = "quote_read_failed";
    }
    BigDecimal bid = quote == null ? null : quote.getBid();
    BigDecimal ask = quote == null ? null : quote.getAsk();
    BigDecimal mid = problem == null ? bid.add(ask).divide(BigDecimal.valueOf(2)) : null;
    if (mid != null && midConfirms(machine.direction(), machine.level(), mid)) {
      return true;
    }
    Map<String, Object> rejected =
        subject(
            "ticker",
            payload.getTicker(),
            "reason",
            mid != null ? "confirm_failed" : "confirm_unavailable",
            "tick",
            tickLast,
            "bid",
            bid,
            "ask",
            ask,
            "mid",
            mid,
            "level",
            machine.level());
    if (problem != null) {
      rejected.put("detail", problem);
    }
    logAudit(payload, KIND_TRIGGER_FIRE_REJECTED, rejected);
    machine.seed(EntryStateMachine.State.ARMED, mid);
    return false;
  }

  /**
   * Whether a quote mid is on the fired side of {@code level}, within {@link #CONFIRM_TOLERANCE}.
   */
  static boolean midConfirms(
      EntryStateMachine.Direction direction, BigDecimal level, BigDecimal mid) {
    return direction == EntryStateMachine.Direction.BELOW
        ? mid.compareTo(level.multiply(BigDecimal.ONE.add(CONFIRM_TOLERANCE))) <= 0
        : mid.compareTo(level.multiply(BigDecimal.ONE.subtract(CONFIRM_TOLERANCE))) >= 0;
  }

  /** Why {@code quote} cannot confirm a cross, or null when it can. */
  static String confirmQuoteProblem(EquityQuoteResult quote) {
    if (quote.getStatus() != EquityQuoteResult.Status.OK) {
      return quote.getError() != null ? quote.getError() : "unavailable";
    }
    if (quote.getBid() == null || quote.getBid().signum() <= 0) {
      return "no_bid";
    }
    if (quote.getAsk() == null || quote.getAsk().signum() <= 0) {
      return "no_ask";
    }
    if (quote.getAsk().compareTo(quote.getBid()) < 0) {
      return "crossed_quote";
    }
    return null;
  }

  private WatchlistTriggerWorkflowInput carryForward(
      WatchlistTriggerWorkflowInput input, EntryStateMachine machine) {
    WatchlistTriggerWorkflowInput carry =
        new WatchlistTriggerWorkflowInput(
            input.getPayload(), input.getConfig(), input.getSizeMultiplier());
    carry.setCarriedState(machine.state());
    carry.setCarriedPrev(machine.prev());
    carry.setEtDate(input.getPayload().getEtDate());
    carry.setFired(false);
    return carry;
  }

  private Promise<SubscribeEquityResult> subscribeAsync(
      WatchlistTriggerPayload payload, StrategyConfig config) {
    SubscribeEquityRequest req = new SubscribeEquityRequest();
    req.setSchemaVersion(1L);
    req.setTenantId(payload.getTenantId());
    req.setStrategyId(payload.getStrategyId());
    req.setTicker(payload.getTicker());
    req.setTargetWorkflowId(Workflow.getInfo().getWorkflowId());
    req.setSignalName("equityTick");
    req.setTriggerLevel(payload.getTrigger());
    req.setEquityEmitDeltaPct(emitDeltaPct(config));
    return Async.function(subscribeEquity::subscribeEquity, req);
  }

  /**
   * The FIRE path. Idempotency key {@code workflowId + ":entry"} guards against duplicate broker
   * orders on retry/replay; exactly one {@code placeOrder} per child. Every fail-closed branch
   * audits and completes with NO order.
   */
  private String fire(WatchlistTriggerPayload payload, StrategyConfig config, BigDecimal armMult) {
    // 0. EOD entry cutoff (root cause of the 2026-06-24 orphan): refuse to open a position when too
    // few minutes remain until the strategy's close/flatten time, so a late breakout cannot open a
    // lot that cannot be flattened before the bell. Fail-closed: a null/zero/negative duration to
    // the cutoff is treated as "already at/past the cutoff" -> reject. getVersion-gated so
    // in-flight
    // / pre-fix histories replay WITHOUT the guard's logAudit command. Disabled (no calendar call,
    // behaviour unchanged) when no_entry_within_close_minutes is null/absent.
    if (Workflow.getVersion(VERSION_EOD_ENTRY_GUARD, Workflow.DEFAULT_VERSION, 1) >= 1) {
      Long cutoffMinutes = config.getNoEntryWithinCloseMinutes();
      if (cutoffMinutes != null) {
        String eodCfg = config.getForceCloseEodEt();
        LocalTime cutoff =
            (eodCfg != null && !eodCfg.isBlank()) ? LocalTime.parse(eodCfg) : MARKET_CLOSE_TIME;
        Duration toClose = calendar.durationUntilEodCloseEt(cutoff);
        if (toClose == null
            || toClose.isZero()
            || toClose.isNegative()
            || toClose.toMinutes() < cutoffMinutes) {
          logAudit(
              payload,
              KIND_TRIGGER_FIRE_REJECTED,
              subject(
                  "ticker",
                  payload.getTicker(),
                  "reason",
                  "too_close_to_eod",
                  "cutoff_et",
                  cutoff.toString(),
                  "min_minutes",
                  cutoffMinutes,
                  "mins_to_close",
                  toClose == null ? null : toClose.toMinutes()));
          return outcome(payload, "eod_skip");
        }
      }
    }

    // 0b. Scheduled event days (opt-in: with skip_event_days unset there is no activity call, so
    // histories recorded before the setting existed replay unchanged without a version marker).
    if (Boolean.TRUE.equals(config.getSkipEventDays())) {
      String event = eventDay.scheduledEventReason(payload.getEtDate());
      if (event != null) {
        logAudit(
            payload,
            KIND_TRIGGER_FIRE_REJECTED,
            subject("ticker", payload.getTicker(), "reason", "event_day", "detail", event));
        return outcome(payload, "event_day_skip");
      }
    }

    // 0c. Company-size and stock-volume filters (each opt-in: unset = no activity call, so
    // histories recorded before the settings existed replay unchanged without a version marker).
    String underlyingFilter = underlyingFilter(payload, config);
    if (underlyingFilter != null) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject(
              "ticker", payload.getTicker(), "reason", "entry_filter", "detail", underlyingFilter));
      return outcome(payload, "entry_filter");
    }

    // 1. Fire decider.
    // cash is null here: the account snapshot is fetched in step 2 below, after the fire decider
    // runs, so the ArmContext cannot carry a cash figure at this point.
    ArmContext armCtx = new ArmContext().withEtDate(payload.getEtDate()).withCash(null);
    FireDecision fd = fireDecider.evaluateTriggerFire(payload, armCtx);
    if (!Boolean.TRUE.equals(fd.getProceed())) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject(
              "ticker", payload.getTicker(), "reason", "fire_decider", "detail", fd.getReason()));
      return outcome(payload, "fire_rejected");
    }
    BigDecimal fireMult = fd.getSizeMultiplier();

    // 2. Account cash (fail-closed on null/zero).
    BigDecimal cash = dispatchAccountSnapshot(payload, config);
    if (cash == null || cash.signum() <= 0) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject("ticker", payload.getTicker(), "reason", "capital_unavailable"));
      return outcome(payload, "capital_unavailable");
    }

    // 3. Resolve expiry + OCC (needed for the option quote in step 4).
    LocalDate expiry = resolveExpiry(payload, config);
    ContractResolveResult resolved =
        contract.resolve(
            new ContractResolveInput(
                payload.getTenantId(),
                payload.getTicker(),
                expiry,
                payload.getStrike(),
                payload.getRight().value()));

    // 3b. Option-volume filter (opt-in like 0c). It runs BEFORE the quote so the order is never
    // priced from a quote that aged while this read was in flight.
    String optionFilter = optionVolumeFilter(config, resolved.optionSymbol());
    if (optionFilter != null) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject("ticker", payload.getTicker(), "reason", "entry_filter", "detail", optionFilter));
      return outcome(payload, "entry_filter");
    }

    // 4. Option quote -> premium (fail-closed if no quote).
    OptionQuoteResult quote = fetchQuote(payload, resolved.optionSymbol());
    BigDecimal premium = premiumOf(quote);
    if (premium == null || premium.signum() <= 0) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject("ticker", payload.getTicker(), "reason", "no_option_quote"));
      return outcome(payload, "no_option_quote");
    }
    // 4b. Entry veto (opt-in: both settings null = no check, no command, so histories recorded
    // before the settings existed replay unchanged without a version marker).
    String veto = entryVeto(config, quote);
    if (veto != null) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject(
              "ticker", payload.getTicker(),
              "reason", "entry_veto",
              "detail", veto,
              "bid", quote.getBid(),
              "ask", quote.getAsk()));
      return outcome(payload, "entry_veto");
    }
    // Penny-tick the quote midpoint before it threads to the risk gate, sizing, and the BTO limit:
    // Alpaca rejects a >2dp option limit with a non-retryable 422 (issues #263/#266 round once at
    // the entry/exit limit; the watchlist entry path was the gap). Round here so every downstream
    // consumer sees the same penny-rounded value.
    premium = OptionTick.round(premium);

    // 5. Strategy-agnostic risk gates (premium is the BTO max-cost limit). The risk gate runs here,
    // after the quote, because checkWatchlistEntry's notional cap needs the fetched premium: the
    // notional-cap sub-gate (RiskActivitiesImpl.checkNotionalCap) sizes the entry notional from the
    // fetched premium, so the gate is premium-dependent and cannot run before the quote exists.
    RiskDecision riskDecision = risk.checkWatchlistEntry(payload, config, null, premium, cash);
    if (!riskDecision.allowed()) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject(
              "ticker",
              payload.getTicker(),
              "reason",
              "risk",
              "reason_code",
              riskDecision.reason() == null ? "" : riskDecision.reason().name(),
              "detail",
              riskDecision.detail()));
      return outcome(payload, "risk_rejected");
    }

    // 6. Size with deciders (skip below-min / decider-zero => no order, NOT size 0).
    SizingOutcome sizing =
        Sizing.computeContractsWithDeciders(config, cash, premium, armMult, fireMult);
    if (sizing.skip()) {
      logAudit(
          payload,
          KIND_TRIGGER_FIRE_REJECTED,
          subject(
              "ticker", payload.getTicker(), "reason", "sizing_skip", "detail", sizing.reason()));
      return outcome(payload, "sizing_skip");
    }
    long contracts = sizing.contracts();

    // 7. Place order (exactly once) -> await fill -> start PositionWorkflow.
    String intentKey = Workflow.getInfo().getWorkflowId() + ":entry";
    OrderIntent intent = newIntent(payload, config, resolved, contracts, intentKey, premium);
    OrderIntentResult placed = exec.placeOrder(intent);
    logAudit(
        payload,
        KIND_ORDER_SUBMITTED,
        subject(
            "intent_key", placed.getIntentKey(),
            "broker_order_id", placed.getBrokerOrderId(),
            "option_symbol", resolved.optionSymbol(),
            "side", "BUY",
            "qty", contracts,
            "limit_price", premium,
            "broker_target", config.getBrokerTarget().value()));

    long ttlSecs = pendingTtlSecs(config);
    boolean filled = Workflow.await(Duration.ofSeconds(ttlSecs), () -> fillEvent != null);
    if (!filled) {
      // No fill within the entry TTL. Best-effort cancel the resting order. Issue #165 port: when
      // the broker filled inside the TTL/cancel race, exec.cancelOrder reconciles the journal to
      // FILLED and returns the broker-confirmed fill detail — adopt the lot inline instead of
      // orphaning it to recon. Capture the result (capturing it adds no command vs the prior
      // result-discarded call). On a RuntimeException fall through fail-closed to the legacy
      // TriggerEntryUnfilled path (broker down -> recon settles the orphan).
      OrderIntentResult cancelResult = null;
      try {
        cancelResult = exec.cancelOrder(intentKey);
      } catch (RuntimeException ignored) {
        // Best-effort: reconciliation closes any orphan broker order.
      }

      int adoptionVersion =
          Workflow.getVersion(VERSION_TTL_FILLED_ADOPTION, Workflow.DEFAULT_VERSION, 1);
      boolean inlineAdoptionAttempted =
          adoptionVersion >= 1
              && cancelResult != null
              && cancelResult.getState() == OrderIntentResult.State.FILLED;
      if (inlineAdoptionAttempted) {
        String adopted =
            handleTtlFilledAdoption(
                payload,
                config,
                resolved,
                cancelResult,
                contracts,
                premium,
                RECOVERY_CANCEL_ON_FILLED);
        if (adopted != null) {
          return adopted;
        }
      }

      // Phase 1 (PLAN-2026-07-06): defense-in-depth getOrderStatus re-check. The cancel-on-filled
      // inline check above adopts only when THIS single cancelOrder call surfaces state=FILLED. The
      // real SPY incident had the journal terminalized FILLED (WS listener) at 14:39:55.992 while
      // cancelOrder returned non-FILLED, so the lot orphaned to recon. Re-read broker truth from
      // the
      // reconciled journal row and adopt inline if it is terminal FILLED. Read the version marker
      // unconditionally at branch entry (not inside a conditional that could skip on replay): the
      // getOrderStatus activity call + any resulting adoption commands are a command-shape change
      // on
      // the timeout path, so a pre-fix history (DEFAULT_VERSION) must replay byte-identically via
      // the
      // legacy TriggerEntryUnfilled path below.
      int reconcileVersion =
          Workflow.getVersion(VERSION_ENTRY_GETORDERSTATUS_RECONCILE, Workflow.DEFAULT_VERSION, 1);
      if (reconcileVersion >= 1 && !inlineAdoptionAttempted) {
        OrderIntentResult statusResult = null;
        try {
          statusResult = exec.getOrderStatus(intentKey);
        } catch (RuntimeException ignored) {
          // Best-effort: a failed re-check falls through to the legacy path (recon settles it).
        }
        if (statusResult != null && statusResult.getState() == OrderIntentResult.State.FILLED) {
          String adopted =
              handleTtlFilledAdoption(
                  payload,
                  config,
                  resolved,
                  statusResult,
                  contracts,
                  premium,
                  RECOVERY_GETORDERSTATUS_RECONCILE);
          if (adopted != null) {
            return adopted;
          }
        }
      }

      logAudit(
          payload,
          KIND_ENTRY_UNFILLED,
          subject(
              "intent_key", placed.getIntentKey(),
              "broker_order_id", placed.getBrokerOrderId(),
              "option_symbol", resolved.optionSymbol(),
              "ttl_secs", ttlSecs,
              "outcome", "UNFILLED"));
      return outcome(payload, "entry_unfilled");
    }

    FillSignalPayload fill = fillEvent;
    logAudit(
        payload,
        KIND_ENTRY_FILLED,
        subject(
            "intent_key",
            placed.getIntentKey(),
            "option_symbol",
            resolved.optionSymbol(),
            "broker_order_id",
            fill.getBrokerOrderId(),
            "filled_qty",
            fill.getFilledQty(),
            "avg_fill_price",
            fill.getAvgFillPrice(),
            "outcome",
            "FILLED"));

    startPositionWorkflow(payload, config, resolved, fill, contracts, premium);
    return outcome(payload, "fired");
  }

  /**
   * Issue #165 port: recover from the cancel-on-filled race on the watchlist path. The broker
   * filled inside the TTL/cancel window; {@code exec.cancelOrder} reconciled the journal to FILLED
   * and returned the broker-confirmed fill. Synthesise a {@link FillSignalPayload}, emit {@code
   * EntryFilled(recovery=cancel_on_filled)}, and spawn the missing PositionWorkflow so the lot is
   * managed inline rather than waiting on the 5-min reconciliation auto-adopt.
   *
   * <p>Returns the {@code "fired"} outcome on adoption, or {@code null} to fall through to the
   * legacy {@code TriggerEntryUnfilled} path when adoption is declined: a FILLED-with-zero-qty
   * result, an active kill-switch/halt (strategy OR account scope), or a precheck that the owner
   * PositionWorkflow is already running (recon won the race).
   *
   * <p>{@code recovery} labels the adoption evidence in the {@code EntryFilled} subject so the
   * cancel-on-filled path ({@code cancel_on_filled}) is distinguishable from the getOrderStatus
   * defense-in-depth re-check ({@code getorderstatus_reconcile}).
   */
  private String handleTtlFilledAdoption(
      WatchlistTriggerPayload payload,
      StrategyConfig config,
      ContractResolveResult resolved,
      OrderIntentResult cancelResult,
      long placedQty,
      BigDecimal premium,
      String recovery) {
    long filledQty = cancelResult.getFilledQty() != null ? cancelResult.getFilledQty() : 0L;
    if (filledQty <= 0L) {
      // FILLED state but no broker-confirmed quantity: no real lot to adopt.
      return null;
    }

    // KILL-SWITCH/HALT GUARD (load-bearing safety): re-check kill-switch/halt for this
    // tenant/strategy AND the ACCOUNT scope (the auto:account_daily_loss incident tripped an
    // account-scoped switch, which the per-strategy read alone never reflects). Kill-switch-ONLY:
    // NOT checkWatchlistEntry, whose max_positions/notional gates would wrongly refuse adoption of
    // a
    // lot that already exists at the broker. A halt -> decline inline adoption; recon's
    // AdoptionWorkflow re-confirms broker truth and settles the lot safely.
    RiskDecision halt = risk.checkKillSwitchHalt(payload.getTenantId(), payload.getStrategyId());
    if (halt != null && !halt.allowed()) {
      return null;
    }

    // Owner-running precheck: if the PositionWorkflow for this OCC is already running (recon
    // adopted
    // it first), do not start a second child. Log a no-op and fall through to the unfilled path.
    String posWfId =
        WorkflowIds.position(
            payload.getTenantId(),
            payload.getStrategyId(),
            resolved.optionSymbol(),
            payload.getSourceMessageId());
    if (positionLookup.isPositionWorkflowRunning(posWfId)) {
      logAudit(
          payload,
          KIND_ENTRY_FILLED,
          subject(
              "option_symbol",
              resolved.optionSymbol(),
              "broker_order_id",
              cancelResult.getBrokerOrderId(),
              "recovery",
              recovery,
              "note",
              "owner_already_running"));
      return null;
    }

    BigDecimal avgFillPrice =
        cancelResult.getAvgFillPrice() != null ? cancelResult.getAvgFillPrice() : premium;
    FillSignalPayload synth =
        new FillSignalPayload()
            .withBrokerOrderId(cancelResult.getBrokerOrderId())
            .withFilledQty(filledQty)
            .withAvgFillPrice(avgFillPrice)
            .withFilledAt(workflowNow());

    logAudit(
        payload,
        KIND_ENTRY_FILLED,
        subject(
            "option_symbol", resolved.optionSymbol(),
            "broker_order_id", synth.getBrokerOrderId(),
            "filled_qty", synth.getFilledQty(),
            "avg_fill_price", synth.getAvgFillPrice(),
            "outcome", "FILLED",
            "recovery", recovery));

    startPositionWorkflow(payload, config, resolved, synth, placedQty, premium, true);
    return outcome(payload, "fired");
  }

  private void startPositionWorkflow(
      WatchlistTriggerPayload payload,
      StrategyConfig config,
      ContractResolveResult resolved,
      FillSignalPayload fill,
      long placedQty,
      BigDecimal premium) {
    startPositionWorkflow(payload, config, resolved, fill, placedQty, premium, false);
  }

  private void startPositionWorkflow(
      WatchlistTriggerPayload payload,
      StrategyConfig config,
      ContractResolveResult resolved,
      FillSignalPayload fill,
      long placedQty,
      BigDecimal premium,
      boolean tolerateDuplicate) {
    String tenant = payload.getTenantId();
    String strategyId = payload.getStrategyId();
    String entrySignalId = payload.getSourceMessageId();
    String posWfId =
        WorkflowIds.position(tenant, strategyId, resolved.optionSymbol(), entrySignalId);

    Map<String, Object> sa = new HashMap<>();
    sa.put("TenantStrategy", WorkflowIds.tenantStrategy(tenant, strategyId));
    sa.put("ContractSymbol", resolved.optionSymbol());

    ChildWorkflowOptions opts =
        ChildWorkflowOptions.newBuilder()
            .setWorkflowId(posWfId)
            .setParentClosePolicy(ParentClosePolicy.PARENT_CLOSE_POLICY_ABANDON)
            .setSearchAttributes(sa)
            .build();
    PositionWorkflow child = Workflow.newChildWorkflowStub(PositionWorkflow.class, opts);

    PositionWorkflowInput posInput = new PositionWorkflowInput();
    posInput.setSchemaVersion(1L);
    posInput.setTenantId(tenant);
    posInput.setStrategyId(strategyId);
    posInput.setEntrySignalId(entrySignalId);
    posInput.setContractSymbol(resolved.optionSymbol());
    posInput.setQty(fill == null ? placedQty : fill.getFilledQty());
    posInput.setEntryPremium(
        fill != null && fill.getAvgFillPrice() != null ? fill.getAvgFillPrice() : premium);
    posInput.setSourceSignalWorkflowId(Workflow.getInfo().getWorkflowId());
    posInput.setBrokerTarget(
        PositionWorkflowInput.BrokerTarget.fromValue(config.getBrokerTarget().value()));
    posInput.setEodForceFlatten(config.getEodForceFlatten());
    // Phase 5: forward the same exit/flatten tunables Copytrade/Adoption carry so a watchlist
    // position gets exit parity. Floor/lead/reprice fields plumb the bounded-flatten machinery;
    // null passes through verbatim (PositionWorkflowImpl applies its in-code defaults).
    posInput.setForceClose0dteEt(config.getForceClose0dteEt());
    posInput.setExitFloorAbs(config.getExitFloorAbs());
    posInput.setExitFloorPct(config.getExitFloorPct());
    posInput.setExitMarketFallbackSecs(config.getExitMarketFallbackSecs());
    posInput.setExpiryDayFloor(config.getExpiryDayFloor());
    posInput.setFlattenLeadMinutes(config.getFlattenLeadMinutes());
    posInput.setExitRepriceSteps(config.getExitRepriceSteps());
    posInput.setExitRepriceTick(config.getExitRepriceTick());
    // Phase 3 premium TP/SL/trail exit: enabled in PositionWorkflowImpl only when tp_ratio != null.
    // Without these the watchlist position never arms the bid-based
    // stop/target/chandelier/time-stop.
    posInput.setTpRatio(config.getTpRatio());
    posInput.setSlPct(config.getSlPct());
    posInput.setTpPartialFraction(config.getTpPartialFraction());
    posInput.setTrailGivebackPct(config.getTrailGivebackPct());
    posInput.setNoProgressTimeStopSecs(config.getNoProgressTimeStopSecs());
    posInput.setForceCloseEodEt(config.getForceCloseEodEt());

    Async.function(child::run, posInput);
    // Read the cache-seed version ONCE, in a deterministic position before the tolerateDuplicate
    // branch, so a pre-fix replay (v=0) takes no new command on either path.
    int cacheV = Workflow.getVersion(VERSION_POSITION_CACHE, Workflow.DEFAULT_VERSION, 1);
    if (!tolerateDuplicate) {
      // Happy-path fire: byte-identical to the original command stream (block on the start, then
      // forward the fill).
      Workflow.getWorkflowExecution(child).get();
      if (fill != null) {
        child.onFill(fill);
      }
      // Seed the OCC -> PositionWorkflow-id mapping so recon's owner-lookup hits Redis before the
      // lagged Visibility index (the just-started child is otherwise invisible to recon). v=0
      // histories replay without this command.
      if (cacheV >= 1) {
        positionLookup.cachePositionMapping(tenant, strategyId, resolved.optionSymbol(), posWfId);
      }
      return;
    }
    // Cancel-on-filled adoption: the owner-running precheck already guards the common race, but a
    // sub-second TOCTOU vs recon's AdoptionWorkflow can still lose to a child already started under
    // this id. Degrade that to a logged no-op (deterministic Promise.handle, NOT a forbidden
    // client-side catch) instead of faulting this workflow. On a clean start, block until the child
    // is durably scheduled, then forward the synthesised fill.
    final boolean[] startFailed = {false};
    Workflow.getWorkflowExecution(child)
        .handle(
            (exec, err) -> {
              if (err != null) {
                startFailed[0] = true;
              }
              return null;
            })
        .get();
    if (startFailed[0]) {
      logAudit(
          payload,
          KIND_ENTRY_FILLED,
          subject(
              "option_symbol",
              resolved.optionSymbol(),
              "broker_order_id",
              fill == null ? null : fill.getBrokerOrderId(),
              "recovery",
              "cancel_on_filled",
              "note",
              "child_already_started"));
      return;
    }
    if (fill != null) {
      child.onFill(fill);
    }
    // This run won the start race (startFailed is false here — the lost-race path returned above),
    // so the cache must point at the child THIS run started. Gated identically to the happy path.
    if (cacheV >= 1) {
      positionLookup.cachePositionMapping(tenant, strategyId, resolved.optionSymbol(), posWfId);
    }
  }

  private LocalDate resolveExpiry(WatchlistTriggerPayload payload, StrategyConfig config) {
    LocalDate reference = payload.getEtDate();
    // Window the calendar lookup [reference, reference + 14d] to cover this/next weekly Friday plus
    // a holiday back-walk; cache it as one Activity call per workflow for determinism.
    List<LocalDate> days = tradingCalendar.tradingDays(reference, reference.plusDays(14));
    Set<LocalDate> tradingDays = new HashSet<>(days);
    TradingCalendar oracle = tradingDays::contains;
    // afterClose=false: the trigger date is the session day; EOD cancel handles after-close legs.
    return ExpirySelector.resolveNearestWeekly(reference, false, oracle);
  }

  /**
   * Why the underlying fails the company-size or stock-volume filter, or null when it passes (or
   * neither is set). A volume read that fails or has no answer rejects: the filter cannot be
   * checked, so the entry is not taken.
   */
  private String underlyingFilter(WatchlistTriggerPayload payload, StrategyConfig config) {
    String ticker = payload.getTicker();
    if (Boolean.TRUE.equals(config.getEntryLargeCapOnly()) && !entryUniverse.isLargeCap(ticker)) {
      return "not_large_cap";
    }
    if (config.getEntryMinAvgDollarVolume() != null) {
      Double adv;
      try {
        adv = entryLiquidity.avgDailyDollarVolume(ticker);
      } catch (ActivityFailure e) {
        adv = null;
      }
      if (adv == null) {
        return "stock_volume_unavailable";
      }
      if (BigDecimal.valueOf(adv).compareTo(config.getEntryMinAvgDollarVolume()) < 0) {
        return "stock_volume_below_min";
      }
    }
    return null;
  }

  /** Same contract as {@link #underlyingFilter}, for the contract's volume so far today. */
  private String optionVolumeFilter(StrategyConfig config, String occSymbol) {
    if (config.getEntryMinOptionVolume() == null) {
      return null;
    }
    Long volume;
    try {
      volume = entryLiquidity.optionDayVolume(occSymbol);
    } catch (ActivityFailure e) {
      volume = null;
    }
    if (volume == null) {
      return "option_volume_unavailable";
    }
    return volume < config.getEntryMinOptionVolume() ? "option_volume_below_min" : null;
  }

  /**
   * The entry veto: null when the entry may proceed, else why it is skipped. A check that is
   * configured but cannot be evaluated (no bid or no ask) skips the entry.
   */
  static String entryVeto(StrategyConfig config, OptionQuoteResult quote) {
    BigDecimal maxSpread = config.getEntryMaxSpreadPct();
    BigDecimal minPremium = config.getEntryMinPremium();
    if (maxSpread == null && minPremium == null) {
      return null;
    }
    BigDecimal bid = quote.getBid();
    BigDecimal ask = quote.getAsk();
    if (ask == null || ask.signum() <= 0) {
      return "no_ask";
    }
    if (minPremium != null && ask.compareTo(minPremium) < 0) {
      return "premium_below_min";
    }
    if (maxSpread != null) {
      if (bid == null || bid.signum() <= 0) {
        return "no_bid";
      }
      if (ask.subtract(bid).compareTo(ask.multiply(maxSpread)) > 0) {
        return "spread_too_wide";
      }
    }
    return null;
  }

  private OptionQuoteResult fetchQuote(WatchlistTriggerPayload payload, String occSymbol) {
    GetOptionQuoteRequest req =
        new GetOptionQuoteRequest()
            .withTenantId(payload.getTenantId())
            .withStrategyId(payload.getStrategyId())
            .withContractSymbol(occSymbol);
    OptionQuoteResult quote = optionQuote.getOptionQuote(req);
    return quote;
  }

  private static BigDecimal premiumOf(OptionQuoteResult quote) {
    if (quote == null || quote.getStatus() != OptionQuoteResult.Status.OK) {
      return null;
    }
    if (quote.getMid() != null && quote.getMid().signum() > 0) {
      return quote.getMid();
    }
    return quote.getAsk();
  }

  /**
   * Dispatches the broker account snapshot for cash sizing on the broker-&lt;target&gt; queue.
   * Fail-closed: a null broker_target, null result, or null cash yields {@code BigDecimal.ZERO}, so
   * the FIRE path rejects rather than sizing against unknown capital.
   */
  private BigDecimal dispatchAccountSnapshot(
      WatchlistTriggerPayload payload, StrategyConfig config) {
    if (config.getBrokerTarget() == null) {
      return BigDecimal.ZERO;
    }
    com.ohmytradeagent.contract.activities.AccountSnapshotActivity accountStub =
        Workflow.newActivityStub(
            com.ohmytradeagent.contract.activities.AccountSnapshotActivity.class,
            ActivityOptions.newBuilder()
                .setTaskQueue(ExecActivitiesFactory.taskQueueFor(config.getBrokerTarget().value()))
                .setStartToCloseTimeout(Duration.ofSeconds(15))
                .setScheduleToCloseTimeout(Duration.ofSeconds(60))
                .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                .build());
    com.ohmytradeagent.contract.AccountSnapshotRequest request =
        new com.ohmytradeagent.contract.AccountSnapshotRequest();
    request.setSchemaVersion(1L);
    request.setBrokerTarget(
        com.ohmytradeagent.contract.AccountSnapshotRequest.BrokerTarget.fromValue(
            config.getBrokerTarget().value()));
    request.setTenantId(payload.getTenantId());
    request.setCorrelationId(payload.getSourceMessageId());
    com.ohmytradeagent.contract.AccountSnapshotResult result = accountStub.accountSnapshot(request);
    return result == null || result.getCash() == null ? BigDecimal.ZERO : result.getCash();
  }

  private OrderIntent newIntent(
      WatchlistTriggerPayload payload,
      StrategyConfig config,
      ContractResolveResult resolved,
      long contracts,
      String intentKey,
      BigDecimal limitPrice) {
    OrderIntent i = new OrderIntent();
    i.setSchemaVersion(1L);
    i.setTenantId(payload.getTenantId());
    i.setStrategyId(payload.getStrategyId());
    i.setIntentKey(intentKey);
    i.setSignalId(payload.getSourceMessageId());
    i.setBrokerTarget(OrderIntent.BrokerTarget.fromValue(config.getBrokerTarget().value()));
    i.setBrokerAccountId(config.getBrokerAccountId());
    i.setOptionSymbol(resolved.optionSymbol());
    i.setSide(OrderIntent.Side.BUY);
    i.setQty(contracts);
    i.setLimitPrice(limitPrice);
    i.setRecordedAt(workflowNow());
    return i;
  }

  private static StrategyConfig.EntryMode entryMode(StrategyConfig config) {
    return config.getEntryMode() != null
        ? config.getEntryMode()
        : StrategyConfig.EntryMode.BREAKOUT;
  }

  private static BigDecimal gapTolerance(StrategyConfig config) {
    return config.getGapTolerancePct() != null
        ? config.getGapTolerancePct()
        : new BigDecimal("0.005");
  }

  /** Records that the feed is believed live, and re-baselines the silence clock. */
  private void markFeedLive() {
    feedLive = true;
    lastFeedActivityMillis = Workflow.currentTimeMillis();
  }

  /**
   * Re-attaches the equity feed when it goes silent. Runs in its own coroutine until the leg is
   * terminal; the workflow completing on FIRE/SKIP abandons the pending timer.
   *
   * <p>Only acts when the feed was believed live and then went quiet. A feed that never established
   * is already covered loudly by {@code TriggerSubscriptionDeferred} / {@code
   * TriggerSubscriptionUnavailable}, and re-subscribing on its behalf would just re-audit GATED
   * once per window.
   */
  private void runFeedSilenceWatchdog(
      WatchlistTriggerPayload payload, StrategyConfig config, boolean[] eodFired) {
    final long windowMillis = FEED_SILENCE_WINDOW.toMillis();
    while (true) {
      // Sleep the time REMAINING in the window, not a fixed period. A fixed cadence does not
      // actually guarantee detection within one window (#852 review): a tick landing just after a
      // timer fires re-baselines the silence clock, the next fire then sees idle just under the
      // window and skips, and detection slips a whole cycle — worst case ~2x the window. Sleeping
      // the remainder re-converges on the real deadline after every tick.
      long idleMillis = feedLive ? Workflow.currentTimeMillis() - lastFeedActivityMillis : 0L;
      long remainingMillis = windowMillis - idleMillis;
      if (remainingMillis > 0) {
        Workflow.newTimer(Duration.ofMillis(remainingMillis)).get();
        if (cancelRequested || eodFired[0]) {
          return;
        }
        // Re-evaluate rather than act: a tick may have arrived while this timer was pending, which
        // pushes the deadline out and is the whole point of re-reading idle here.
        continue;
      }
      if (cancelRequested || eodFired[0]) {
        return;
      }
      boolean askFirst =
          Workflow.getVersion(VERSION_QUIET_NOT_SILENT, Workflow.DEFAULT_VERSION, 1) >= 1;
      if (!askFirst) {
        auditFeedSilent(payload, idleMillis);
      }
      SubscribeEquityResult again = subscribeAsync(payload, config).get();
      if (askFirst && !pricesStillArriving(again)) {
        auditFeedSilent(payload, idleMillis);
      }
      // Re-baseline either way. On success the feed is live again; on failure this bounds retries
      // to
      // one per window instead of re-firing on every tick of a permanently dead feed.
      lastFeedActivityMillis = Workflow.currentTimeMillis();
      if (again == null || again.getStatus() != SubscribeEquityResult.Status.SUBSCRIBED) {
        logAudit(
            payload,
            KIND_TRIGGER_SUBSCRIPTION_UNAVAILABLE,
            subject(
                "ticker",
                payload.getTicker(),
                "status",
                again == null ? "null" : again.getStatus().value(),
                "detail",
                again == null ? "" : again.getError(),
                "phase",
                "silence_resubscribe"));
      }
    }
  }

  private void auditFeedSilent(WatchlistTriggerPayload payload, long idleMillis) {
    logAudit(
        payload,
        KIND_FEED_SILENT,
        subject(
            "ticker", payload.getTicker(),
            "idle_secs", idleMillis / 1000,
            "window_secs", FEED_SILENCE_WINDOW.toSeconds()));
  }

  /** True only on positive evidence; a new subscription (market-data restarted) reports no age. */
  private static boolean pricesStillArriving(SubscribeEquityResult result) {
    return result != null
        && result.getStatus() == SubscribeEquityResult.Status.SUBSCRIBED
        && result.getLastTickAgeSecs() != null
        && result.getLastTickAgeSecs() < FEED_STOPPED_AGE.toSeconds();
  }

  private static BigDecimal emitDeltaPct(StrategyConfig config) {
    return config.getEquityEmitDeltaPct() != null
        ? config.getEquityEmitDeltaPct()
        : new BigDecimal("0.0005");
  }

  private long pendingTtlSecs(StrategyConfig config) {
    Long configured = config.getPendingTtlPaperSecs();
    return configured != null ? configured : 90L;
  }

  private String outcome(WatchlistTriggerPayload payload, String status) {
    return payload.getSourceMessageId() + ":" + status;
  }

  private void logAudit(WatchlistTriggerPayload payload, String kind, Map<String, Object> subject) {
    audit.log(auditEvent(payload, kind, subject));
  }

  private AuditEvent auditEvent(
      WatchlistTriggerPayload payload, String kind, Map<String, ?> subject) {
    AuditEvent event = new AuditEvent();
    event.setSchemaVersion(1L);
    event.setTenantId(payload.getTenantId());
    event.setStrategyId(payload.getStrategyId());
    event.setEventId(Workflow.randomUUID().toString());
    event.setOccurredAt(workflowNow());
    event.setKind(kind);
    event.setSubject(new LinkedHashMap<>(subject));
    event.setActor("workflow:WatchlistTriggerWorkflow");
    event.setWorkflowId(Workflow.getInfo().getWorkflowId());
    event.setCorrelationId(payload.getSourceMessageId());
    return event;
  }

  private static Map<String, Object> subject(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>(kv.length);
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  private static OffsetDateTime workflowNow() {
    return OffsetDateTime.ofInstant(
        Instant.ofEpochMilli(Workflow.currentTimeMillis()), ZoneOffset.UTC);
  }
}
