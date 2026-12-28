package com.ohmytradeagent.orchestrator.workflows;

import com.ohmytradeagent.contract.AccountKillSwitchWorkflowInput;
import com.ohmytradeagent.contract.AccountSnapshotRequest;
import com.ohmytradeagent.contract.AccountSnapshotResult;
import com.ohmytradeagent.contract.AuditEvent;
import com.ohmytradeagent.contract.GetOptionQuoteRequest;
import com.ohmytradeagent.contract.KillSwitchState;
import com.ohmytradeagent.contract.OptionQuoteResult;
import com.ohmytradeagent.contract.ResetKillSwitchRequest;
import com.ohmytradeagent.contract.TripKillSwitchRequest;
import com.ohmytradeagent.contract.activities.AccountSnapshotActivity;
import com.ohmytradeagent.contract.activities.DailyPnlExecActivity;
import com.ohmytradeagent.contract.identity.WorkflowIds;
import com.ohmytradeagent.orchestrator.activities.AccountKillSwitchCascadeActivities;
import com.ohmytradeagent.orchestrator.activities.AccountOpenBook;
import com.ohmytradeagent.orchestrator.activities.AccountOpenBook.OpenPositionValuation;
import com.ohmytradeagent.orchestrator.activities.AccountPnlActivities;
import com.ohmytradeagent.orchestrator.activities.AuditActivities;
import com.ohmytradeagent.orchestrator.activities.GetOptionQuoteActivity;
import com.ohmytradeagent.orchestrator.activities.MarketCalendarActivities;
import com.ohmytradeagent.orchestrator.activities.TenantConfigActivities;
import com.ohmytradeagent.orchestrator.activities.TenantStrategyBrokerTarget;
import com.ohmytradeagent.orchestrator.domain.OccSymbol;
import com.ohmytradeagent.orchestrator.domain.Sizing;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.TemporalFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.Workflow;
import io.temporal.workflow.WorkflowInit;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 6 account-level kill-switch impl. Lives on the {@code orchestrator-core} task queue. One
 * per tenant. Mirrors {@link KillSwitchWorkflowImpl} (heartbeat loop, market-hours gate,
 * trip/reset, continueAsNew, audit) but the trip predicate is the TENANT-WIDE total:
 *
 * <pre>totalPnl = tenantRealizedPnl + tenantOpenMtm ; trip when totalPnl &lt;= -threshold</pre>
 *
 * <p><b>Open MTM.</b> The {@link AccountPnlActivities#accountOpenBook} Activity returns the
 * tenant's whole running book (positionState fields + the #325 fail-closed counts); this workflow
 * values each position's UNREALIZED loss as {@code (liveBid - entryPremium) * remainingQty * 100},
 * sourcing {@code liveBid} from {@link GetOptionQuoteActivity#getOptionQuote} (the quote stub can
 * only be dispatched from workflow code, which is why the quote loop lives here, not in the
 * Activity).
 *
 * <p><b>Fail-CLOSED MTM.</b> Quote outages must NOT silently disable the cap. We reuse the {@link
 * VisibilityPortfolioSnapshot} #325 precedent — the relative {@code >50%} threshold plus the
 * small-book floor — applied to the COMBINED failure count (positionState query failures +
 * option-quote {@code UNAVAILABLE}/{@code FAILED}) over the listed book. Below the bound, an
 * unquotable position is skipped (best-effort, isolated outage). At/above the bound (a correlated
 * Visibility/market-data degradation that would otherwise under-count the loss and fail-OPEN) the
 * heartbeat fails CLOSED by tripping with the distinct reason {@code auto:account_mtm_unavailable}
 * (the cap engages rather than reporting a falsely-small loss). A paper account pages instead of
 * tripping ({@link #VERSION_ACCOUNT_PAPER_PRICE_OUTAGE_NO_HALT}). The threshold-unset path is
 * checked FIRST, so an opted-out tenant stays fully inert even during a quote outage.
 *
 * <p>Opt-in / inert: a null threshold => no trip ever (the heartbeat returns before computing PnL).
 *
 * <p>Determinism: all time from {@link Workflow#currentTimeMillis()}; all randomness from {@link
 * Workflow#randomUUID()}; the Visibility/quote reads run inside Activities (never in workflow
 * code).
 */
public class AccountKillSwitchWorkflowImpl implements AccountKillSwitchWorkflow {

  private static final String KIND_KILL_SWITCH_TRIPPED = "KillSwitchTripped";
  private static final String KIND_KILL_SWITCH_RESET_APPROVED = "KillSwitchResetApproved";
  private static final String KIND_KILL_SWITCH_HEARTBEAT_ERROR = "KillSwitchHeartbeatError";

  /**
   * Audit kind emitted (and Discord-paged via {@code AccountKillSwitchCapAlerter}) when a
   * configured pct cap has FAILED TO ARM for {@link #INACTIVE_ALERT_TICKS} consecutive heartbeats —
   * i.e. the portfolio safety net is currently OFF on real money. Observability for the "silently
   * disabled cap" gap.
   */
  private static final String KIND_ACCOUNT_CAP_INACTIVE = "AccountKillSwitchCapInactive";

  /** Audit kind emitted (and paged) when a previously-inactive configured pct cap re-arms. */
  private static final String KIND_ACCOUNT_CAP_REARMED = "AccountKillSwitchCapReArmed";

  /**
   * PLAN-2026-07-22 audit kind emitted (and Discord-paged YELLOW via {@code
   * AccountKillSwitchCapAlerter}) on the FIRST deferred tick of a small-book MTM-unavailable blip
   * episode — the cap did NOT trip (a transient quote blip caught by the {@link
   * #VERSION_ACCOUNT_MTM_DEBOUNCE} debounce). Makes the previously WARN-only defer operator-visible
   * so a chronic every-other-tick quote degradation surfaces instead of hiding until an eventual
   * trip. Fail-safe framing (the cap is WORKING — it caught a blip), never RED.
   */
  private static final String KIND_ACCOUNT_MTM_DEFERRED = "AccountKillSwitchMtmDeferred";

  /**
   * PLAN-2026-08-12: emitted when the trading-day rollover clears a day-scoped {@code
   * auto:account_daily_loss} trip, so the un-halt is visible in {@code audit_log} rather than a
   * silent state flip. Deliberately the SAME kind string the per-strategy {@code
   * KillSwitchWorkflowImpl} uses — one queryable kind for both scopes; the account emit is
   * distinguished by {@code scope=account} on the subject and by its {@link #ACCOUNT_SCOPE}
   * strategy_id. Not matched by any alerter, so it records without paging.
   */
  private static final String KIND_KILL_SWITCH_CLEARED_ON_ROLLOVER = "KillSwitchClearedOnRollover";

  /** Audit strategy_id sentinel — the account cap is tenant-scoped, not strategy-scoped. */
  public static final String ACCOUNT_SCOPE = "__account__";

  /**
   * The actor (and reason) stamped by the auto account daily-loss trip — the ONLY day-scoped trip
   * this workflow takes, and therefore the only one the rollover clears.
   *
   * <p>The match is an EXACT equality on {@code actor}. Deliberately NOT a {@code
   * startsWith("auto:")} prefix like {@link #doTrip}'s auto-flatten discriminator: that would also
   * sweep in {@code auto:account_mtm_unavailable}, which is a DATA-QUALITY fail-closed (the book
   * could not be priced) rather than a day event — a new calendar day does not make it priceable,
   * so it must stay sticky. And not on {@code reason}, which is free text from the trip request
   * body on the manual path.
   */
  private static final String TRIP_ACTOR_ACCOUNT_DAILY_LOSS = "auto:account_daily_loss";

  /**
   * Version gate for the start-of-day-equity pct cap. ALL new commands (the {@code
   * accountDailyLossPct} read, the {@code tenantBrokerTarget} read, and the {@code
   * AccountSnapshotActivity} SOD-equity dispatch + the pct threshold resolution) are strictly
   * behind {@code v >= 1}. At {@link Workflow#DEFAULT_VERSION} the heartbeat replays the pre-change
   * absolute-threshold command stream BYTE-IDENTICALLY (no SOD-equity read, no new marker). Pinned
   * by {@code AccountKillSwitchWorkflowImplLegacyReplayTest}.
   */
  static final String VERSION_ACCOUNT_DAILY_LOSS_PCT = "account-daily-loss-pct-of-sod-equity-v1";

  /**
   * Version gate for the cap-inactive observability alert. ALL new commands (the {@code
   * AccountKillSwitchCapInactive} / {@code AccountKillSwitchCapReArmed} audit emits) are strictly
   * behind {@code v >= 1}; the consecutive-inactive counter is pure workflow state (no command). At
   * {@link Workflow#DEFAULT_VERSION} the heartbeat replays byte-identically. Pinned by {@code
   * AccountKillSwitchWorkflowImplLegacyReplayTest}.
   */
  static final String VERSION_CAP_INACTIVE_ALERT = "account-cap-inactive-alert-v1";

  /**
   * PLAN-2026-07-22 gate for the open-book probe that enriches the {@code
   * AccountKillSwitchCapInactive} emit with an {@code open_positions} count (so the alerter
   * escalates to a loud-RED "cap NOT protecting &lt;tenant&gt;" page ONLY when the tenant actually
   * holds risk — fatigue control). The probe is a NEW {@code accountOpenBook} command, so it is
   * strictly behind {@code v >= 1}; at {@link Workflow#DEFAULT_VERSION} an in-flight history that
   * already emitted a CapInactive audit replays byte-identically (no probe command). The typed
   * {@code reason} added to the same subject is activity INPUT (not a command), so it needs no
   * gate. Pinned by {@code AccountKillSwitchWorkflowImplLegacyReplayTest}.
   */
  static final String VERSION_CAP_INACTIVE_UNPROTECTED =
      "account-cap-inactive-unprotected-openbook-v1";

  /**
   * Typed defer reasons carried on the {@code AccountKillSwitchCapInactive} subject so a cap that
   * cannot arm names WHY (fail-loud, PLAN-2026-07-22): the {@code broker_target} could not be
   * resolved (empty enumeration / no routable target), the SOD-equity snapshot failed, or the
   * snapshot returned a non-positive equity.
   */
  static final String DEFER_BROKER_TARGET_UNRESOLVED = "broker_target_unresolved";

  static final String DEFER_SNAPSHOT_FAILED = "snapshot_failed";
  static final String DEFER_EQUITY_NONPOSITIVE = "equity_nonpositive";

  /**
   * Phase 2 (PLAN-2026-06-30) gate for re-sourcing tenant realized P&amp;L from the exec {@code
   * order_intent_journal} (broker truth) instead of {@code audit_log}. At {@code v>=1} the
   * heartbeat resolves each strategy's {@code broker_target} and routes a per-strategy realized
   * read to that strategy's {@code broker-<target>} {@link DailyPnlExecActivity}, summing them
   * (fail CLOSED if any per-strategy read fails — guardrail G2). At {@link
   * Workflow#DEFAULT_VERSION} it calls the legacy {@code
   * AccountPnlActivities.computeTenantRealizedPnl} ({@code audit_log}) — byte-identical to the
   * legacy replay path. Same string as {@code KillSwitchWorkflowImpl} (independent history).
   */
  static final String VERSION_KILLSWITCH_REALIZED_FROM_EXEC =
      "killswitch-realized-from-exec-journal-v1";

  /**
   * Phase 2 (PLAN-2026-07-15, operator decision) gate: a daily-loss-cap trip HALTS new entries and
   * PAGES loudly but does NOT auto-flatten the book — the operator flattens manually. At {@code
   * v>=1} {@link #doTrip} SKIPS the {@code cascadeAccountRiskBreach} MARKET-flatten fan-out and
   * stamps {@code flatten="manual"} ({@code auto_flatten=false}) on the {@code KillSwitchTripped}
   * subject so {@code KillSwitchAlerter} can page "positions were NOT auto-flattened". At {@link
   * Workflow#DEFAULT_VERSION} the pre-change command stream (cascade dispatched, NO {@code flatten}
   * subject key) replays BYTE-IDENTICALLY, so an in-flight history that already recorded the
   * cascade command stays deterministic. Applies to auto AND manual trips (both route through
   * {@link #doTrip}). Pinned by {@code AccountKillSwitchWorkflowImplLegacyReplayTest}.
   */
  static final String VERSION_ACCOUNT_TRIP_NO_AUTO_FLATTEN = "account-trip-no-auto-flatten-v1";

  /**
   * Phase 2b (PLAN-2026-07-15, risk C1) gate for the periodic still-holding re-page. Because the
   * heartbeat short-circuits at the {@code tripped} early-return, an alert-only auto trip pages
   * only ONCE — "a hope, not a control". At {@code v>=1} a tripped tick instead runs {@link
   * #maybeRepageWhileHolding()}: all its NEW commands (the {@code isMarketOpen} read, the {@code
   * accountOpenBook} + quote loop, and the {@code AccountKillSwitchStillHolding} re-page audit) are
   * strictly behind this marker. At {@link Workflow#DEFAULT_VERSION} the tripped tick stays the
   * byte-identical bare early-return (no re-page), so an in-flight tripped history replays
   * unchanged. Pinned by {@code AccountKillSwitchWorkflowImplLegacyReplayTest}.
   */
  static final String VERSION_ACCOUNT_TRIP_REPAGE_WHILE_HOLDING =
      "account-trip-repage-while-holding-v1";

  /**
   * PLAN-2026-07-22 gate for the small-book MTM-unavailable fail-close DEBOUNCE. On 2026-07-21 a
   * single transient option-quote miss on prod_real's 1-position book spuriously tripped {@code
   * auto:account_mtm_unavailable} on a PROFITABLE day (a 1-of-1 miss trivially satisfies the
   * fail-close bound). At {@code v>=1} the fail-close condition ({@code book.listed() > 0 &&
   * failsClosed(...)}) on a SMALL book ({@code listed <= }{@link #SMALL_BOOK_MAX_POSITIONS}) must
   * hold for {@link #MTM_UNAVAILABLE_TRIP_TICKS} CONSECUTIVE heartbeats before the trip fires;
   * below the threshold the tick DEFERS (no trip), exactly like the can't-price path. At {@code
   * v>=3} (PLAN-2026-10-05) a LARGE book's relative {@code >50%} failure is debounced the same way;
   * the in-tick re-fetch remains small-book only. At {@code v<3} a large book still fail-CLOSES
   * immediately. At {@link Workflow#DEFAULT_VERSION} the cap fail-closes on the FIRST miss
   * (byte-identical pre-change command stream) — required because the trip now emits its {@code
   * doTrip} commands on a LATER tick (changed command ordering). The consecutive-tick counter is
   * pure workflow state (no command). Pinned by {@code
   * AccountKillSwitchWorkflowImplLegacyReplayTest}.
   */
  static final String VERSION_ACCOUNT_MTM_DEBOUNCE = "account-mtm-debounce-v1";

  /**
   * PLAN-2026-07-23 Phase 1: value a PHYSICALLY EXPIRED contract at zero instead of counting its
   * (permanently) unavailable quote as a fail-close-worthy quote failure. Gated because the change
   * alters the TRIP DECISION: a history that recorded {@code doTrip} commands for {@code
   * auto:account_mtm_unavailable} on an expired book must replay byte-identically, so at {@link
   * Workflow#DEFAULT_VERSION} the legacy count-as-failure path is preserved. The quote Activity
   * itself is still dispatched for every position either way — only the in-memory arithmetic
   * differs — so no command is added or removed on the valuation path.
   */
  static final String VERSION_ACCOUNT_EXPIRED_WORTH_ZERO = "killswitch-expired-worth-zero-v1";

  /**
   * PLAN-2026-08-12 change-id: clear a day-scoped {@code auto:account_daily_loss} trip at the
   * trading-day rollover, so a DAILY cap is actually daily instead of halting the tenant on day N,
   * N+1, N+2 … until a human resets it.
   *
   * <p>A DISTINCT string from the per-strategy {@code KillSwitchWorkflowImpl} gate (which reuses
   * neither the id nor the marker): the two workflows have independent histories, so sharing an id
   * would be legal but would make an in-flight execution's marker ambiguous to read at the CLI.
   *
   * <p>Read at the END of {@link #heartbeat()}'s existing version block; the comment at that read
   * states why the position matters. Do not move it without reading that comment.
   *
   * <p><b>The gate covers the STATE MUTATION as well as the audit</b>, and the mutation is the
   * load-bearing half: clearing {@code tripped} at {@link Workflow#DEFAULT_VERSION} would drop the
   * replaying tick out of the tripped branch — skipping the {@code maybeRepageWhileHolding()}
   * commands a {@code v>=1} history recorded there — and into the cooldown/market/threshold/
   * realized/open-book path, a command stream the recorded history does not contain. Pinned by
   * {@code
   * AccountKillSwitchWorkflowImplLegacyReplayTest#legacyTrippedAccountDailyLossRolloverHistoryDoesNotClear}.
   */
  static final String VERSION_ACCOUNT_CLEAR_DAILY_LOSS_ON_ROLLOVER =
      "account-killswitch-clear-daily-loss-trip-on-rollover-v1";

  /**
   * Issue #669: once-per-day still-tripped page, mirroring the per-strategy switch. The existing
   * re-page (Phase 2b) fires only while HOLDING — a tripped-and-flat cap said nothing, forever.
   * Read appended LAST after the rollover-clear gate (marker order preserved); at {@code
   * DEFAULT_VERSION} the tripped branch is byte-identical (both new commands strictly behind
   * v&gt;=1). NOT reusing {@code VERSION_ACCOUNT_TRIP_REPAGE_WHILE_HOLDING}: in-flight v1 histories
   * of that marker exist and must not gain commands.
   */
  static final String VERSION_ACCOUNT_STILL_TRIPPED_PAGE =
      "account-killswitch-still-tripped-page-v1";

  /**
   * Issue #670 hardening: a cap that cannot ARM must not be able to UN-HALT itself. At {@code v>=1}
   * the rollover branch no longer clears the day-scoped {@code auto:account_daily_loss} trip;
   * instead a STALE trip (the trip's ET date before today — derived from {@code trippedAt}, no new
   * carry field) clears on the first MARKET-OPEN tick where the effective threshold actually
   * resolves. An un-armable tick keeps the trip (protection holds) and returns {@code false} so it
   * counts toward the cap-inactive page — both alarms, no unprotected open-of-day window (pre-#670:
   * SOD-equity capture failing at the open left the tenant trading with a cleared, inert cap —
   * prod-kipark ran that state all day 2026-07-21). Read appended LAST after the still-tripped gate
   * (marker order preserved).
   */
  static final String VERSION_ACCOUNT_CLEAR_ONLY_WHEN_ARMABLE =
      "account-killswitch-clear-only-when-armable-v1";

  /**
   * #899: charge {@link AccountOpenBook#condorMaxLoss()} (each Running condor's defined max loss)
   * to the open MTM. Adds no command but alters the TRIP DECISION, so it is gated: a tick whose
   * {@code accountOpenBook} was answered by a new activity worker while an old workflow worker
   * ignored the field (mid-roll) must replay as the recorded no-trip. Read appended LAST (marker
   * order preserved).
   *
   * <p>#908: WIDENED to maxSupported=2 — at v&gt;=2 a tick with an unreadable condor hold pages
   * {@code AccountKillSwitchMtmDeferred} ({@code source=condor_read}) once per streak, a NEW {@code
   * audit.log} command. A history recorded at 1 replays as 1 (no page).
   *
   * <p>#906: WIDENED to maxSupported=3 — at v&gt;=3 each tick also reads, per strategy whose
   * today's hold is NOT Running, the condor REALIZED from exec ({@code computeCondorRealizedPnl}, a
   * NEW activity command) and adds it to the day total. A history recorded at 1 or 2 replays as
   * such (no read).
   *
   * <p>#921 K3c: WIDENED to maxSupported=4 — at v&gt;=4 the read also runs for a NON-paper strategy
   * when the activity reports the operator's {@code liveCondorRealizedRead} flag (new commands on
   * broker-alpaca-live). A history recorded at 3 replays paper-only.
   */
  static final String VERSION_ACCOUNT_CONDOR_MAX_LOSS = "killswitch-condor-max-loss-v1";

  /**
   * 2026-12-28 operator request: a PAPER account (every strategy this tick resolved trades on a
   * {@code -paper} broker target) does not halt on a price outage. Where the debounced fail-close
   * would trip {@code auto:account_mtm_unavailable}, the tick defers instead (cap not armed): the
   * episode's first tick still pages {@code AccountKillSwitchMtmDeferred}, a longer outage pages
   * {@code AccountKillSwitchCapInactive}, and the account keeps trading. Any non-paper strategy
   * keeps the trip. Gated because it changes the trip decision (no {@code doTrip} commands): at
   * {@link Workflow#DEFAULT_VERSION} the pre-change trip replays byte-identically.
   */
  static final String VERSION_ACCOUNT_PAPER_PRICE_OUTAGE_NO_HALT =
      "account-paper-price-outage-no-halt-v1";

  /**
   * Issue #669: the daily still-tripped page, actor-agnostic. Same kind name as the per-strategy
   * switch's — the alerter renders workflow identity from the row.
   */
  private static final String KIND_KILL_SWITCH_STILL_TRIPPED = "KillSwitchStillTripped";

  /**
   * Phase 2b (risk C1): emitted (and Discord-paged via {@code AccountKillSwitchCapAlerter}) on the
   * bounded periodic re-page while the account cap stays tripped AND market-open AND holding open
   * positions. Carries the open-position count, current MTM (when priceable), and
   * minutes-since-trip so the page is actionable.
   */
  private static final String KIND_ACCOUNT_STILL_HOLDING = "AccountKillSwitchStillHolding";

  /**
   * Phase 2b: while the cap stays tripped-and-holding during market hours, re-page at most once
   * every this many ticks (15 ticks * 60s = ~15 min) so the operator keeps being reminded that open
   * positions are unflattened, without spamming a page every minute. Package-private for test
   * override (mirrors {@link #INACTIVE_REPAGE_TICKS}).
   */
  static int STILL_HOLDING_REPAGE_TICKS = 15;

  /**
   * Audit kind emitted when the exec-realized read has been unavailable for too many ticks (G1).
   */
  private static final String KIND_REALIZED_READ_UNAVAILABLE = "KillSwitchRealizedReadUnavailable";

  /**
   * Consecutive account-realized-read failures the heartbeat tolerates before paging (guardrail
   * G1). A failed/fail-closed read defers the whole tick (never a spurious trip) and feeds the
   * inactive counter via {@link #run}'s not-armed path; this dedicated counter drives ONE distinct
   * bounded alert. Package-private for test override.
   */
  static int REALIZED_READ_FAILURE_ALERT_TICKS = 3;

  static final String MARKET_DATA_TASK_QUEUE = "market-data";

  static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(60);
  static final long DEFAULT_RESET_COOLDOWN_SECS = 60L;

  /**
   * Consecutive heartbeats a configured pct cap may fail to arm before we page. 3 ticks at the 60s
   * {@link #HEARTBEAT_INTERVAL} = ~3 min — fast enough that "the portfolio safety net is OFF"
   * surfaces well within a session, but past a single transient broker/equity blip (one failed
   * AccountSnapshot retried-then-deferred tick) so we do not page on noise. Package-private for
   * test override.
   */
  static int INACTIVE_ALERT_TICKS = 3;

  /**
   * While the cap stays inactive, re-page at most once every this many ticks (30 ticks * 60s = ~30
   * min) so a persistent outage keeps nagging without spamming a page every minute.
   */
  static int INACTIVE_REPAGE_TICKS = 30;

  /**
   * See {@link KillSwitchWorkflowImpl#historyLengthWatermark}. Package-private for test override.
   */
  static long historyLengthWatermark = 10_000L;

  /** #325 fail-closed bound parameters (mirrors VisibilityPortfolioSnapshot). */
  private static final int RELATIVE_FAILURE_THRESHOLD_MULTIPLIER = 2;

  private static final int SMALL_BOOK_MAX_POSITIONS = 2;

  /**
   * PLAN-2026-07-22: consecutive unpriceable heartbeats a SMALL book ({@code listed <= }{@link
   * #SMALL_BOOK_MAX_POSITIONS}) must stay unpriceable before the cap fail-CLOSES on {@code
   * auto:account_mtm_unavailable}. Default 2: a single/transient option-quote miss on a 1–2
   * position book must NOT trip (the 2026-07-21 spurious trip on a PROFITABLE day); two consecutive
   * unpriceable ticks still do (fail-closed posture preserved). At {@link
   * #VERSION_ACCOUNT_MTM_DEBOUNCE} {@code v>=3} (PLAN-2026-10-05) a LARGE book's relative {@code
   * >50%} failure is debounced by the same count; in-tick re-fetch remains small-book only.
   * Package-private for test override.
   */
  static int MTM_UNAVAILABLE_TRIP_TICKS = 2;

  /**
   * PLAN-2026-07-22 primary defense: bounded IN-TICK option-quote re-fetch attempts before a
   * momentarily-unpriceable small book is deferred/failed-closed this heartbeat. A quote blip
   * usually clears within seconds; re-valuing the book a bounded few times WITHIN the tick removes
   * the 2026-07-21 failure mode with NO widened blind window, leaving the cross-tick {@link
   * #MTM_UNAVAILABLE_TRIP_TICKS} debounce as the backstop for outages that outlast the in-tick
   * retries. {@code 0} disables in-tick re-fetch (tests set it to isolate the cross-tick debounce).
   * Package-private for test override.
   */
  static int MTM_UNAVAILABLE_INTICK_REFETCHES = 2;

  /**
   * Delay between bounded in-tick option-quote re-fetch attempts — short, since a quote blip clears
   * fast. Deterministic {@link Workflow#sleep(Duration)} timer (time-skipped in tests).
   */
  static final Duration MTM_UNAVAILABLE_INTICK_REFETCH_DELAY = Duration.ofSeconds(2);

  private static final BigDecimal CONTRACT_MULTIPLIER = Sizing.CONTRACT_MULTIPLIER;

  private static final ActivityOptions DEFAULT_OPTIONS =
      ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(10)).build();
  private static final ActivityOptions CASCADE_OPTIONS =
      ActivityOptions.newBuilder().setStartToCloseTimeout(Duration.ofSeconds(30)).build();
  private static final ActivityOptions QUOTE_OPTIONS =
      ActivityOptions.newBuilder()
          .setTaskQueue(MARKET_DATA_TASK_QUEUE)
          .setStartToCloseTimeout(Duration.ofSeconds(5))
          .build();

  private final AuditActivities audit =
      Workflow.newActivityStub(AuditActivities.class, DEFAULT_OPTIONS);
  private final AuditActivities pageAudit =
      Workflow.newActivityStub(
          AuditActivities.class,
          ActivityOptions.newBuilder()
              .setStartToCloseTimeout(Duration.ofSeconds(10))
              .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(1).build())
              .build());
  private final MarketCalendarActivities calendar =
      Workflow.newActivityStub(MarketCalendarActivities.class, DEFAULT_OPTIONS);
  private final TenantConfigActivities tenantConfig =
      Workflow.newActivityStub(TenantConfigActivities.class, DEFAULT_OPTIONS);
  private final AccountPnlActivities accountPnl =
      Workflow.newActivityStub(AccountPnlActivities.class, DEFAULT_OPTIONS);
  private final AccountKillSwitchCascadeActivities cascade =
      Workflow.newActivityStub(AccountKillSwitchCascadeActivities.class, CASCADE_OPTIONS);
  private final GetOptionQuoteActivity optionQuote =
      Workflow.newActivityStub(GetOptionQuoteActivity.class, QUOTE_OPTIONS);

  private final AccountKillSwitchWorkflowInput input;
  private boolean tripped;
  private String reason = "";
  private String actor = "";
  private OffsetDateTime trippedAt;
  private OffsetDateTime coolingDownUntil;
  private LocalDate tradingDay;

  /**
   * Issue #669: the trading day the still-tripped page last fired (once-per-day bound). NOT carried
   * across continue-as-new — worst case is one duplicate page the day of a roll.
   */
  private LocalDate lastStillTrippedPageDay;

  /**
   * Issue #670: the {@code tradingDay} at the moment of the trip — the calendar-space "which day
   * does this trip belong to" that the deferred armability-gated clear compares against {@code
   * today}. Deliberately NOT derived from {@code trippedAt}'s wall instant: the calendar activity
   * is the single source of trading-day truth (and tests mock it independently of the workflow
   * clock). CARRIED across continue-as-new; null (a pre-#670 carried trip, or a trip landing before
   * the first heartbeat set tradingDay) never auto-clears — fail-safe, the #669 daily page keeps it
   * visible.
   */
  private LocalDate trippedTradingDay;

  /**
   * PLAN-2026-07-22 (issue #591, risk C6): last-heartbeat open-book exposure cached into queryable
   * state so the reset banner (which reads {@code killswitchState()} BEFORE the operator resets the
   * switch — a Temporal {@code @QueryMethod} cannot dispatch activities to compute it live) can
   * show what the tenant still holds. {@code lastOpenPositions} is the listed open-position count
   * from the last heartbeat that valued the book; {@code lastOpenMtm} is the ACCOUNT-CAP-accurate
   * SIGNED unrealized P&amp;L ({@code (liveBid-entry)*qty*100}) — refreshed ONLY when the book
   * priced fully ({@code quoteFailures == 0}) so a partial valuation is never shown as the total (a
   * stale prior / null is honest; a partial number is not). Both {@code null} until the first
   * valued heartbeat, and {@code null} forever on the per-strategy KillSwitchWorkflow (only this
   * account workflow writes them). Pure instance-field writes from an already-dispatched activity
   * result — no new command, so no {@code getVersion} marker (the query is not replayed; the reset
   * audit subject is activity-input payload). Advisory/observability only — NOT read by any trip
   * predicate.
   */
  private Integer lastOpenPositions;

  private BigDecimal lastOpenMtm;

  /**
   * Start-of-day account equity for {@link #tradingDay}. Captured ONCE per trading day at the
   * rollover (lazily, on the first heartbeat that needs it) and carried across continue-as-new so
   * it survives a CAN within the same day. {@code null} = not yet captured (or capture failed / pct
   * cap not configured), in which case the pct check is DEFERRED.
   */
  private BigDecimal sodEquity;

  /**
   * Cap-inactive observability state (deterministic workflow state, no commands). {@code
   * consecutiveInactiveTicks} counts heartbeats where a configured pct cap failed to arm (defer OR
   * caught heartbeat error). {@code capInactiveAlerted} is true once we have paged for the current
   * inactive episode (so we page once on entry, not every tick). {@code ticksSinceInactiveAlert}
   * drives the re-page throttle. {@code pctConfiguredLastSeen} caches the last successful read of
   * "is pct configured?" ({@code null} = never read) so a heartbeat that threw BEFORE reading
   * config (e.g. a ConfigMap-typo parse error mid-session) is still attributed to a configured-cap
   * tenant; best-effort attribution — an unknown ({@code null}) config state never counts toward an
   * alert.
   *
   * <p>This state is intentionally NOT carried across continue-as-new ({@code
   * buildCarryForwardInput} does not thread it): an in-flight inactive episode re-accumulates from
   * zero after a CAN. Accepted because the cap-inactive signal is observability-only (a re-page
   * after an infrequent CAN is mild under-paging) and threading it would force another
   * carry-forward schema bump for no safety gain.
   */
  private int consecutiveInactiveTicks;

  private boolean capInactiveAlerted;
  private int ticksSinceInactiveAlert;
  private Boolean pctConfiguredLastSeen;

  /**
   * PLAN-2026-07-22: the typed reason (one of {@link #DEFER_BROKER_TARGET_UNRESOLVED}, {@link
   * #DEFER_SNAPSHOT_FAILED}, {@link #DEFER_EQUITY_NONPOSITIVE}) the pct cap last DEFERRED for.
   * Refreshed each tick a configured cap fails to resolve its SOD-equity base and cleared when it
   * arms; threaded onto the {@code AccountKillSwitchCapInactive} subject so the operator page names
   * WHY the safety net is off. Pure workflow state (subject data only — no command), so it is
   * replay-safe without a version gate.
   */
  private String capDeferReason;

  /**
   * Guardrail G1 (Phase 2 exec-realized re-source): consecutive account-realized-read failures on
   * the {@code v>=1} path (deterministic workflow state, no commands). A failed / fail-closed read
   * defers the whole tick (never a spurious trip) and increments this; on crossing {@link
   * #REALIZED_READ_FAILURE_ALERT_TICKS} the heartbeat emits ONE bounded alert (distinct reason). A
   * good tenant-realized read clears both. Not carried across continue-as-new (observability-only).
   */
  private int consecutiveRealizedReadFailures;

  private boolean realizedReadUnavailableAlerted;

  /**
   * Phase 2b (risk C1) still-holding re-page throttle (deterministic workflow state, no commands).
   * Counts tripped + market-open ticks since the last re-page; on crossing {@link
   * #STILL_HOLDING_REPAGE_TICKS} a bounded re-page fires and it resets. Cleared on market-close
   * (inside {@link #maybeRepageWhileHolding()}) and on reset/untrip. Not carried across
   * continue-as-new (observability-only; a re-page resets its window after an infrequent CAN).
   */
  private int stillHoldingRepageTicks;

  /**
   * PLAN-2026-07-22 MTM-unavailable debounce counter (deterministic workflow state, no commands).
   * Counts CONSECUTIVE heartbeats on which a SMALL book stayed unpriceable (the fail-close
   * condition held) AFTER the bounded in-tick re-fetch — and, at {@code v>=3} (PLAN-2026-10-05), on
   * which a LARGE book stayed unpriceable (no in-tick re-fetch). Reset to 0 on ANY tick that prices
   * the book cleanly (so non-consecutive misses can never accumulate), on a new trading day, and on
   * reset/untrip. Strictly gated behind {@link #VERSION_ACCOUNT_MTM_DEBOUNCE} v&gt;=1; at {@link
   * Workflow#DEFAULT_VERSION} it stays 0 (never consulted) and the cap fail-closes on the first
   * miss (byte-identical legacy command stream).
   *
   * <p>UNLIKE {@link #consecutiveInactiveTicks} / {@link #stillHoldingRepageTicks}, this IS carried
   * across continue-as-new: {@code buildCarryForwardInput} threads it via the {@link
   * AccountKillSwitchWorkflowInput} v4 {@code consecutive_mtm_unavailable_ticks} field so a
   * same-day CAN landing between the two consecutive misses of an N-tick debounce does not reset
   * the count (the debounce stays exact across a CAN). Rolling-deploy discipline (mirrors {@code
   * sod_equity} v3): the carry stamps schema_version 4 ONLY when the count is {@code > 0}; a
   * count==0 carry stays byte-identical to the legacy v2/v3 shape (schema_version 2/3, field
   * absent) so an old pod mid-rollout is never handed a v4 input it would reject at
   * {@code @WorkflowInit}. Absent/null on an old pre-v4 carry restores as 0.
   */
  private int consecutiveMtmUnavailableTicks;

  /**
   * PLAN-2026-07-23 Phase 1 gate, resolved once per heartbeat at the same stable scope as the other
   * version reads and consumed by {@link #valueOpenBook} (which is reached from three call sites in
   * the tick, so a field keeps the read deterministic and single).
   */
  private int expiredWorthZeroVersion;

  /** #899 gate, resolved once per heartbeat like {@link #expiredWorthZeroVersion}. */
  private int condorMaxLossVersion;

  /**
   * #908: true while consecutive ticks keep reporting an unreadable condor hold, so the page fires
   * once per streak. Not carried across continue-as-new (a still-open streak re-pages once).
   */
  private boolean condorReadFailureStreak;

  /**
   * #906: the strategies (with broker_target) the current tick's exec realized read resolved,
   * reused by the condor realized read so both cover the same strategy set. Pure per-tick state.
   */
  private List<TenantStrategyBrokerTarget> realizedStrategies = List.of();

  @WorkflowInit
  public AccountKillSwitchWorkflowImpl(AccountKillSwitchWorkflowInput in) {
    if (in.getSchemaVersion() == null || in.getSchemaVersion() > 7L) {
      throw new IllegalArgumentException(
          "AccountKillSwitchWorkflowInput schema_version unsupported: " + in.getSchemaVersion());
    }
    this.input = in;
    if (Boolean.TRUE.equals(in.getTripped())) {
      this.tripped = true;
    }
    if (in.getReason() != null) {
      this.reason = in.getReason();
    }
    if (in.getActor() != null) {
      this.actor = in.getActor();
    }
    if (in.getTrippedAt() != null) {
      this.trippedAt = in.getTrippedAt();
    }
    if (in.getCoolingDownUntil() != null) {
      this.coolingDownUntil = in.getCoolingDownUntil();
    }
    if (in.getTradingDay() != null) {
      this.tradingDay = in.getTradingDay();
    }
    if (in.getLastStillTrippedPageDay() != null) {
      this.lastStillTrippedPageDay = in.getLastStillTrippedPageDay();
    }
    if (in.getTrippedTradingDay() != null) {
      this.trippedTradingDay = in.getTrippedTradingDay();
    }
    if (in.getSodEquity() != null) {
      this.sodEquity = in.getSodEquity();
    }
    // v4 carry-forward: restore the small-book mtm-unavailable debounce count so a same-day CAN
    // mid-debounce does not reset it (null/absent on a pre-v4 or count==0 carry => stays 0).
    if (in.getConsecutiveMtmUnavailableTicks() != null) {
      this.consecutiveMtmUnavailableTicks = in.getConsecutiveMtmUnavailableTicks().intValue();
    }
    // v5 carry-forward: restore the reset-banner open-exposure cache so a same-day CAN does not
    // blank the exposure for up to one heartbeat (null/absent on a pre-v5 carry => stays null).
    if (in.getLastOpenPositions() != null) {
      this.lastOpenPositions = in.getLastOpenPositions().intValue();
    }
    if (in.getLastOpenMtm() != null) {
      this.lastOpenMtm = in.getLastOpenMtm();
    }
  }

  @Override
  public String run(AccountKillSwitchWorkflowInput in) {
    if (this.tradingDay == null) {
      this.tradingDay = calendar.todayEt();
    }
    while (true) {
      Workflow.sleep(HEARTBEAT_INTERVAL);
      // armed == true: the cap evaluated this tick (it resolved a threshold, tripped, was already
      // tripped/cooling/closed, or the pct cap is intentionally not configured). armed == false: a
      // configured pct cap failed to arm (defer) — the inactive condition. A thrown heartbeat is
      // also treated as not-armed below: the cap was not evaluated this tick.
      boolean armed = true;
      try {
        armed = heartbeat();
      } catch (RuntimeException e) {
        armed = false;
        auditLog(
            KIND_KILL_SWITCH_HEARTBEAT_ERROR,
            subject("error", e.getMessage(), "trading_day", tradingDay));
      }
      // Cap-inactive observability (v>=1 only): page when a configured pct cap stays unarmed.
      // Read the gate once per tick at this stable scope; at DEFAULT_VERSION nothing new is
      // emitted.
      int alertVersion =
          Workflow.getVersion(VERSION_CAP_INACTIVE_ALERT, Workflow.DEFAULT_VERSION, 1);
      if (alertVersion >= 1) {
        recordInactivityOutcome(armed);
      }
      if (Workflow.getInfo().getHistoryLength() > historyLengthWatermark) {
        Workflow.continueAsNew(buildCarryForwardInput());
      }
    }
  }

  /**
   * Cap-inactive observability bookkeeping (v&gt;=1). {@code armed} is the heartbeat outcome (or
   * {@code false} when the heartbeat threw). The counter advances only when the cap is configured
   * (so an opt-out tenant never pages); it pages ONCE on crossing {@link #INACTIVE_ALERT_TICKS},
   * re-pages at most every {@link #INACTIVE_REPAGE_TICKS} while still inactive, and emits a re-arm
   * audit on recovery. All audit emits are commands gated by the caller's version check; the
   * counters are pure workflow state.
   */
  private void recordInactivityOutcome(boolean armed) {
    if (armed) {
      // Cap evaluated (or intentionally off). If we had paged for an inactive episode, announce the
      // recovery and reset; otherwise just clear the counters.
      if (capInactiveAlerted) {
        auditLog(
            KIND_ACCOUNT_CAP_REARMED,
            subject(
                "trading_day",
                tradingDay,
                "inactive_ticks",
                consecutiveInactiveTicks,
                "scope",
                "account"));
      }
      consecutiveInactiveTicks = 0;
      capInactiveAlerted = false;
      ticksSinceInactiveAlert = 0;
      return;
    }
    // Not armed. Only an UNARMED-WHILE-CONFIGURED tick is an "inactive cap" condition worth paging.
    // pctConfiguredLastSeen is the last successful read (updated in heartbeat(); null = never
    // read);
    // a tick that threw before reading config falls back to the last-known value — a persistent
    // ConfigMap typo that throws every tick was, by definition, configured the moment before it
    // broke. A null (never-read) state never counts toward an alert (fails safe: under-page).
    if (!Boolean.TRUE.equals(pctConfiguredLastSeen)) {
      return;
    }
    consecutiveInactiveTicks++;
    if (capInactiveAlerted) {
      ticksSinceInactiveAlert++;
      if (ticksSinceInactiveAlert >= INACTIVE_REPAGE_TICKS) {
        emitCapInactive();
        ticksSinceInactiveAlert = 0;
      }
      return;
    }
    if (consecutiveInactiveTicks >= INACTIVE_ALERT_TICKS) {
      emitCapInactive();
      capInactiveAlerted = true;
      ticksSinceInactiveAlert = 0;
    }
  }

  private void emitCapInactive() {
    Map<String, Object> subj =
        subject(
            "trading_day",
            tradingDay,
            "consecutive_inactive_ticks",
            consecutiveInactiveTicks,
            "scope",
            "account");
    // Fail-loud (PLAN-2026-07-22): name WHY the cap could not arm. Subject data only (activity
    // input, not a command), so no version gate — replay only checks command type/ordering.
    if (capDeferReason != null) {
      subj.put("reason", capDeferReason);
    }
    // Fatigue control: escalate to a loud-RED "cap NOT protecting <tenant>" page only when the
    // tenant actually holds open risk. Probe the open book here — a NEW command, so strictly behind
    // the v>=1 marker (an in-flight pre-change CapInactive history replays byte-identically).
    int unprotectedVersion =
        Workflow.getVersion(VERSION_CAP_INACTIVE_UNPROTECTED, Workflow.DEFAULT_VERSION, 1);
    if (unprotectedVersion >= 1) {
      Integer openPositions = probeOpenPositions();
      if (openPositions != null) {
        subj.put("open_positions", openPositions);
      }
    }
    auditLog(KIND_ACCOUNT_CAP_INACTIVE, subj);
  }

  /**
   * Best-effort open-position count for the cap-inactive page's holds-risk gate. Returns {@code
   * null} (omit the field, no RED escalation) when the book cannot be read — including the
   * fail-closed throw an empty resolved strategy set raises — so an unreadable/flat book never
   * produces a spurious "cap NOT protecting" page.
   */
  private Integer probeOpenPositions() {
    try {
      AccountOpenBook book = accountPnl.accountOpenBook(input.getTenantId());
      return book.listed() + book.condorHolds();
    } catch (RuntimeException e) {
      return null;
    }
  }

  private AccountKillSwitchWorkflowInput buildCarryForwardInput() {
    return carryForwardInput(
        input.getTenantId(),
        tripped,
        reason,
        actor,
        trippedAt,
        coolingDownUntil,
        tradingDay,
        sodEquity,
        consecutiveMtmUnavailableTicks,
        lastOpenPositions,
        lastOpenMtm,
        lastStillTrippedPageDay,
        trippedTradingDay);
  }

  /**
   * Pure builder for the continue-as-new carry-forward input. Package-private + static so it can be
   * unit-tested for the rolling-deploy schema_version branching without a Temporal context.
   *
   * <p>Rolling-deploy safety: only bump the schema_version when we actually carry a NEWER field. A
   * pre-v3 worker validates {@code schema_version <= 2} at {@code @WorkflowInit} (pre-v4: {@code <=
   * 3}; pre-v5: {@code <= 4}) and throws on a too-new input — so an unconditional bump would wedge
   * any execution that continues-as-new on a new pod and is then picked up by an old pod mid
   * rollout/canary. A carry-forward WITHOUT any captured exposure/equity/debounce state is
   * byte-identical to the legacy v2 shape (stamp v2); WITH sod_equity but nothing newer it is the
   * v3 shape (stamp v3); WITH a nonzero {@code consecutive_mtm_unavailable_ticks} but no exposure
   * it is v4; a carry that threads the {@code last_open_positions}/{@code last_open_mtm} exposure
   * cache is stamped v5. An execution carrying any newer field is already pinned to {@code v>=1} by
   * its getVersion marker (an old worker cannot replay it anyway), so the bump is correct there.
   *
   * <p>Each newer field is set on the carry ONLY when non-null (mirrors the sod_equity / debounce
   * discipline): on a single-replica homelab an old pod mid-rollout handed a v5 input it cannot
   * interpret is fail-LOUD-and-retry (the guard throws, Temporal retries the task until the new pod
   * picks it up), never silent exposure loss — accepted.
   */
  static AccountKillSwitchWorkflowInput carryForwardInput(
      String tenantId,
      boolean tripped,
      String reason,
      String actor,
      OffsetDateTime trippedAt,
      OffsetDateTime coolingDownUntil,
      LocalDate tradingDay,
      BigDecimal sodEquity,
      int consecutiveMtmUnavailableTicks,
      Integer lastOpenPositions,
      BigDecimal lastOpenMtm,
      LocalDate lastStillTrippedPageDay,
      LocalDate trippedTradingDay) {
    AccountKillSwitchWorkflowInput carry = new AccountKillSwitchWorkflowInput();
    carry.setSchemaVersion(
        trippedTradingDay != null
            ? 7L
            : (lastStillTrippedPageDay != null
                ? 6L
                : ((lastOpenPositions != null || lastOpenMtm != null)
                    ? 5L
                    : (consecutiveMtmUnavailableTicks > 0 ? 4L : (sodEquity != null ? 3L : 2L)))));
    carry.setTenantId(tenantId);
    carry.setTripped(tripped);
    if (reason != null && !reason.isEmpty()) {
      carry.setReason(reason);
    }
    if (actor != null && !actor.isEmpty()) {
      carry.setActor(actor);
    }
    carry.setTrippedAt(trippedAt);
    carry.setCoolingDownUntil(coolingDownUntil);
    carry.setTradingDay(tradingDay);
    // Carry SOD equity so a same-day CAN does not re-read it (and a different-day CAN re-snapshots
    // at the next rollover regardless). Null when not captured.
    if (sodEquity != null) {
      carry.setSodEquity(sodEquity);
    }
    // Carry the small-book mtm-unavailable debounce count so a same-day CAN mid-debounce does not
    // reset it. Set ONLY when > 0 so a count==0 carry stays the byte-identical v2/v3 shape (an old
    // pod mid-rollout is never handed a v4 it would reject).
    if (consecutiveMtmUnavailableTicks > 0) {
      carry.setConsecutiveMtmUnavailableTicks((long) consecutiveMtmUnavailableTicks);
    }
    // Carry the reset-banner open-exposure cache so a same-day CAN does not blank it for up to one
    // heartbeat. Set each ONLY when non-null (the MTM is null until a fully-priced heartbeat) so a
    // pre-exposure carry stays the byte-identical v2/v3/v4 shape.
    if (lastOpenPositions != null) {
      carry.setLastOpenPositions(lastOpenPositions.longValue());
    }
    if (lastOpenMtm != null) {
      carry.setLastOpenMtm(lastOpenMtm);
    }
    // #669 review fix: carry the still-tripped page day — a persistently-tripped cap rolls via
    // continue-as-new roughly daily, and an uncarried field quiet-stamps on the fresh run, LOSING
    // that day's page (the exact long-lived-trip scenario the page exists for). Set ONLY when
    // non-null so a never-tripped carry stays the older byte-identical shape.
    if (lastStillTrippedPageDay != null) {
      carry.setLastStillTrippedPageDay(lastStillTrippedPageDay);
    }
    // #670: the trip's trading-day tag rides with the (carried) trip tuple. Non-null-only, same
    // discipline as its siblings.
    if (trippedTradingDay != null) {
      carry.setTrippedTradingDay(trippedTradingDay);
    }
    return carry;
  }

  /**
   * One heartbeat tick. Returns {@code true} when the cap was ARMED or is intentionally off
   * (already tripped, cooling down, market closed, or no pct cap configured) and {@code false} when
   * a CONFIGURED pct cap failed to arm (the deferral path) — the cap-inactive condition the
   * observability alert pages on. A thrown heartbeat is treated as not-armed by {@link #run}.
   */
  private boolean heartbeat() {
    // Read the version gate ONCE, at a stable scope, before any branch. At DEFAULT_VERSION every
    // new command below is skipped, so a pre-change in-flight history replays byte-identically.
    // TestWorkflowEnvironment always reports v==1 for fresh workflows; the v==DEFAULT_VERSION
    // branch is exercised only by AccountKillSwitchWorkflowImplLegacyReplayTest against a recorded
    // pre-marker history.
    int pctVersion =
        Workflow.getVersion(VERSION_ACCOUNT_DAILY_LOSS_PCT, Workflow.DEFAULT_VERSION, 1);
    // Phase 2: read the realized-source gate ONCE, at a stable scope, before any branch. At
    // DEFAULT_VERSION the legacy audit_log path runs (byte-identical replay); v>=1 routes
    // per-strategy broker-truth reads.
    int realizedVersion =
        Workflow.getVersion(VERSION_KILLSWITCH_REALIZED_FROM_EXEC, Workflow.DEFAULT_VERSION, 1);
    // Phase 2b (risk C1): read the still-holding re-page gate ONCE at this stable scope. At
    // DEFAULT_VERSION the tripped early-return below stays byte-identical (no re-page commands).
    int repageVersion =
        Workflow.getVersion(VERSION_ACCOUNT_TRIP_REPAGE_WHILE_HOLDING, Workflow.DEFAULT_VERSION, 1);
    // PLAN-2026-07-22: read the small-book MTM-unavailable debounce gate ONCE at this stable scope.
    // At DEFAULT_VERSION the small-book fail-close still trips on the FIRST miss (byte-identical);
    // at
    // v>=1 it re-fetches in-tick and requires MTM_UNAVAILABLE_TRIP_TICKS consecutive unpriceable
    // ticks. All new commands (in-tick re-fetch quotes + timers) are strictly behind v>=1.
    //
    // PLAN-2026-07-22 (defer-page): WIDENED to maxSupported=2 for the deferred-tick Discord page
    // (the audit.log emit in the defer branch is a NEW activity command, strictly behind v>=2). An
    // in-flight history that recorded this marker at value 1 (a #606 defer) replays as 1 — no new
    // emit — so the widen is byte-identical for it. Widening the existing change-id (not a second
    // marker) is the correct pattern; pinned by AccountKillSwitchWorkflowImplLegacyReplayTest.
    //
    // PLAN-2026-10-05: WIDENED to maxSupported=3 — at v>=3 a LARGE book's fail-close is debounced
    // too (it defers + emits the deferred audit instead of tripping on the first failing tick). A
    // history recorded at 1 or 2 replays as such and keeps the immediate large-book trip.
    int mtmDebounceVersion =
        Workflow.getVersion(VERSION_ACCOUNT_MTM_DEBOUNCE, Workflow.DEFAULT_VERSION, 3);
    // PLAN-2026-07-23 Phase 1: resolve the expired-worth-zero gate at this same stable scope,
    // BEFORE the book is valued, and stash it for valueOpenBook (see the field's javadoc).
    this.expiredWorthZeroVersion =
        Workflow.getVersion(VERSION_ACCOUNT_EXPIRED_WORTH_ZERO, Workflow.DEFAULT_VERSION, 1);
    // PLAN-2026-08-12: read the rollover-clear gate LAST of the block, at this same stable scope,
    // so the five markers above keep their recorded order. See the change-id javadoc for why the
    // gate must also cover the state mutation, not just the audit emit.
    int clearDailyLossOnRollover =
        Workflow.getVersion(
            VERSION_ACCOUNT_CLEAR_DAILY_LOSS_ON_ROLLOVER, Workflow.DEFAULT_VERSION, 1);
    // #669: appended after the rollover-clear read (recorded marker order preserved).
    int stillTrippedPageVersion =
        Workflow.getVersion(VERSION_ACCOUNT_STILL_TRIPPED_PAGE, Workflow.DEFAULT_VERSION, 1);
    // #670: appended last (see the change-id javadoc).
    int clearOnlyWhenArmable =
        Workflow.getVersion(VERSION_ACCOUNT_CLEAR_ONLY_WHEN_ARMABLE, Workflow.DEFAULT_VERSION, 1);
    // #899: appended last (see the change-id javadoc).
    this.condorMaxLossVersion =
        Workflow.getVersion(VERSION_ACCOUNT_CONDOR_MAX_LOSS, Workflow.DEFAULT_VERSION, 4);
    // 2026-12-28: appended last (see the change-id javadoc).
    int paperNoHaltVersion =
        Workflow.getVersion(
            VERSION_ACCOUNT_PAPER_PRICE_OUTAGE_NO_HALT, Workflow.DEFAULT_VERSION, 1);

    LocalDate today = calendar.todayEt();
    if (!today.equals(tradingDay)) {
      // New trading day => the prior SOD-equity snapshot is stale; re-capture lazily below.
      this.sodEquity = null;
      // New trading day => a stale mid-outage debounce count must not carry into a fresh session
      // (pure workflow state; a no-op at DEFAULT_VERSION where the counter is always 0).
      this.consecutiveMtmUnavailableTicks = 0;
      // v>=1: a DAILY cap must be daily. Clear ONLY the day-scoped auto:account_daily_loss trip;
      // the auto:account_mtm_unavailable data-quality fail-closed and every operator halt persist
      // (fail-closed on any unrecognised actor). This is the LAST statement of the rollover branch
      // and sits BEFORE the `if (tripped)` block below, so a cleared tick structurally cannot reach
      // maybeRepageWhileHolding() and instead falls through to NORMAL evaluation on this same tick
      // — against the new day's SOD equity, which the sodEquity=null above forces it to re-capture.
      // At DEFAULT_VERSION none of it runs; see the change-id javadoc.
      if (clearDailyLossOnRollover >= 1
          && clearOnlyWhenArmable < 1
          && tripped
          && TRIP_ACTOR_ACCOUNT_DAILY_LOSS.equals(actor)) {
        // Snapshot the subject BEFORE the wipe (the fields it records are the ones being cleared).
        Map<String, Object> subj =
            subject(
                "reason", reason,
                "actor", actor,
                "tripped_at", trippedAt,
                "prior_trading_day", tradingDay,
                "trading_day", today,
                "scope", "account");
        clearTrippedState();
        auditLog(KIND_KILL_SWITCH_CLEARED_ON_ROLLOVER, subj);
      }
      this.tradingDay = today;
    }
    // #670 (v>=1): the deferred, armability-gated clear. A stale day-scoped trip un-halts ONLY on
    // a market-open tick whose effective threshold resolves; otherwise the trip HOLDS and the tick
    // counts as cap-inactive (return false) so the RED page fires instead of a silent unprotected
    // session. trippedTradingDay==null (legacy carry) never clears here — the daily
    // still-tripped page (#669) keeps it visible for the operator. All new commands (isMarketOpen +
    // config reads +
    // the possible SOD-equity capture inside resolveEffectiveThreshold + the audit) are strictly
    // behind the v>=1 gate.
    if (clearOnlyWhenArmable >= 1
        && tripped
        && TRIP_ACTOR_ACCOUNT_DAILY_LOSS.equals(actor)
        && trippedTradingDay != null
        && trippedTradingDay.isBefore(today)
        && calendar.isMarketOpen()) {
      BigDecimal staleAbsolute = tenantConfig.accountDailyLossThreshold(input.getTenantId());
      BigDecimal staleThreshold = staleAbsolute;
      if (pctVersion >= 1) {
        BigDecimal stalePct = tenantConfig.accountDailyLossPct(input.getTenantId());
        // Mirror the normal evaluation path's bookkeeping: an un-armable tick on a CONFIGURED pct
        // cap must count toward the cap-inactive page (recordInactivityOutcome gates on this).
        this.pctConfiguredLastSeen = stalePct != null && stalePct.signum() > 0;
        staleThreshold = resolveEffectiveThreshold(staleAbsolute, stalePct);
      }
      if (staleThreshold != null && staleThreshold.signum() > 0) {
        Map<String, Object> subj =
            subject(
                "reason", reason,
                "actor", actor,
                "tripped_at", trippedAt,
                "prior_trading_day", trippedTradingDay,
                "trading_day", today,
                "scope", "account",
                "deferred_until_armable", true);
        clearTrippedState();
        auditLog(KIND_KILL_SWITCH_CLEARED_ON_ROLLOVER, subj);
        // Fall through: tripped is now false — NORMAL evaluation runs on this same tick against
        // the just-resolved threshold, exactly as the pre-#670 same-tick clear did.
      } else {
        return false; // cannot arm: keep the trip AND count cap-inactive. No unprotected window.
      }
    }
    if (tripped) {
      // #669: once per trading day, first market-open tick, page that the cap is STILL tripped —
      // the holding re-page below covers only a non-empty book, and a tripped-and-flat cap
      // previously said nothing forever. Runs BEFORE the holding re-page so the morning page is
      // unconditional on the book; the two are complementary (daily morning marker vs bounded
      // intraday re-page while holding).
      if (stillTrippedPageVersion >= 1 && lastStillTrippedPageDay == null) {
        // Trip day (or a fresh run adopted already-tripped): the trip itself paged — the daily
        // reminder starts on the NEXT day. Quiet stamp, no page. (doTrip also stamps, but a trip
        // landing before the first heartbeat sees tradingDay still null.)
        lastStillTrippedPageDay = today;
      } else if (stillTrippedPageVersion >= 1
          && !today.equals(lastStillTrippedPageDay)
          && calendar.isMarketOpen()) {
        lastStillTrippedPageDay = today;
        auditLog(
            KIND_KILL_SWITCH_STILL_TRIPPED,
            subject(
                "reason", reason,
                "actor", actor,
                "tripped_at", trippedAt,
                "trading_day", today));
      }
      // Phase 2b (risk C1): while tripped + market-open + holding, emit a bounded periodic re-page
      // so the alert-only posture is a control, not a one-shot page. Strictly v>=1; at
      // DEFAULT_VERSION this is the byte-identical bare early-return (no re-page).
      if (repageVersion >= 1) {
        maybeRepageWhileHolding();
      }
      return true; // cap already engaged — not an inactive condition.
    }
    // Post-reset cooldown: after a reset the cap stays inert until coolingDownUntil so a still-down
    // book does not immediately re-trip the just-reset switch within the same window.
    if (coolingDownUntil != null && workflowNow().isBefore(coolingDownUntil)) {
      return true; // intentional inert window — not a cap-inactive condition.
    }
    if (!calendar.isMarketOpen()) {
      return true; // cap does not evaluate off-hours by design — not an inactive condition.
    }

    // Effective-threshold resolution (precedence): pct x SOD-equity wins when configured AND
    // resolvable; otherwise fall back to the absolute account_daily_loss_threshold; if neither
    // resolves the cap is inert (no trip), exactly as before this change. All pct machinery is
    // gated behind v>=1 so the legacy absolute-only path is unchanged at DEFAULT_VERSION.
    BigDecimal absolute = tenantConfig.accountDailyLossThreshold(input.getTenantId());
    BigDecimal threshold = absolute;
    boolean pctConfigured = false;
    if (pctVersion >= 1) {
      BigDecimal pct = tenantConfig.accountDailyLossPct(input.getTenantId());
      pctConfigured = pct != null && pct.signum() > 0;
      // Cache the last successful "is pct configured?" read so run()'s inactivity bookkeeping can
      // attribute a later parse-throwing tick to a configured-cap tenant.
      this.pctConfiguredLastSeen = pctConfigured;
      threshold = resolveEffectiveThreshold(absolute, pct);
    }
    // Opt-in / inert: no resolvable threshold => no trip ever. Checked FIRST so an opted-out tenant
    // is fully inert even during a Visibility/quote outage. A pct-configured tenant that lands here
    // is DEFERRING (SOD equity unavailable) with no absolute fallback => cap NOT armed (inactive).
    if (threshold == null || threshold.signum() <= 0) {
      return !pctConfigured;
    }

    BigDecimal realized;
    if (realizedVersion >= 1) {
      // Broker truth: sum a per-strategy realized read routed to each strategy's broker-<target>
      // exec queue. A null return means the tick was DEFERRED (a per-strategy read failed, or a
      // strategy could not be routed) — fail CLOSED: do not trip on a partial/unknown realized
      // number (guardrail G2). The deferral feeds the inactive counter (armed=false) and the
      // dedicated realized-read alert.
      realized = execTenantRealized();
      if (realized == null) {
        return false; // cap NOT armed this tick — never trips on a missing/partial number.
      }
      consecutiveRealizedReadFailures = 0;
      realizedReadUnavailableAlerted = false;
    } else {
      // DEFAULT_VERSION: legacy audit_log path — byte-identical to the pre-Phase-2 replay stream.
      realized = accountPnl.computeTenantRealizedPnl(input.getTenantId(), tradingDay);
    }
    AccountOpenBook rawBook = accountPnl.accountOpenBook(input.getTenantId());
    pageCondorReadFailures(rawBook);
    AccountOpenBook book = foldCondorReadFailures(rawBook);

    OpenBookMtm valued = valueOpenBook(book);
    // PLAN-2026-07-22 (#591): cache the pre-trip exposure so a later reset banner can surface it.
    // book.listed() always; the MTM only when the book priced fully (never a partial as the total).
    cacheOpenBookExposure(book, valued);

    // Fail-CLOSED: a correlated positionState + quote outage that drops too many listed positions
    // must NOT under-count the loss (fail-OPEN). Mirror the #325 relative >50% / small-book bound
    // over the COMBINED failure count. At/above the bound, engage the cap rather than trust the
    // (falsely small) computed loss.
    int combinedFailures = book.valueFailures() + valued.quoteFailures();
    if (book.listed() > 0 && failsClosed(book.listed(), combinedFailures)) {
      // PLAN-2026-07-22: a SMALL book (listed <= SMALL_BOOK_MAX_POSITIONS) is over-sensitive — a
      // single 1-of-1 / 2-of-2 quote miss trivially satisfies the fail-close bound and spuriously
      // tripped prod_real on a PROFITABLE day (2026-07-21). PLAN-2026-10-05: at v>=3 a LARGE book's
      // relative >50% failure is debounced the same way (a 60-90s DNS blip tripped prod_real's
      // 3-position book on 2026-10-05); the in-tick re-fetch remains small-book only. At v<3 a
      // large book still fail-closes immediately. At DEFAULT_VERSION the whole block below is
      // skipped and the cap fail-closes on the first miss (byte-identical pre-change stream).
      boolean smallBook = book.listed() <= SMALL_BOOK_MAX_POSITIONS;
      if (mtmDebounceVersion >= 1 && (smallBook || mtmDebounceVersion >= 3)) {
        if (smallBook) {
          // (1) PRIMARY defense: shake off a momentary quote blip within THIS heartbeat before
          // deferring (a blip that clears mid-tick never widens the blind window at all).
          valued = refetchSmallBookQuotes(book, valued);
          combinedFailures = book.valueFailures() + valued.quoteFailures();
          // PLAN-2026-07-22 (#591, freshness fix): re-cache the exposure with the REFETCHED
          // valuation.
          // The top-of-tick cacheOpenBookExposure ran on the pre-refetch (blipped) valuation, so
          // its MTM was left null; a blip that cleared here now caches the fresh signed MTM, while
          // one that stays unpriceable leaves the MTM null (cacheOpenBookExposure only sets it when
          // the whole book priced — valueFailures()==0 AND quoteFailures()==0). Pure field write
          // (no command) — replay-safe.
          cacheOpenBookExposure(book, valued);
        }
        // (2) BACKSTOP: still unpriceable after the in-tick re-fetch => cross-tick debounce. Defer
        // this tick LOUDLY (WARN so an operator can eyeball the book / a chronic every-other-tick
        // miss surfaces) and only fail-close after MTM_UNAVAILABLE_TRIP_TICKS CONSECUTIVE
        // unpriceable heartbeats. A single/transient miss never trips; a genuine sustained outage
        // still fail-closes N ticks later.
        if (failsClosed(book.listed(), combinedFailures)
            && ++consecutiveMtmUnavailableTicks < MTM_UNAVAILABLE_TRIP_TICKS) {
          Workflow.getLogger(AccountKillSwitchWorkflowImpl.class)
              .warn(
                  "account MTM unavailable (tenant={} listed={} failures={}) — deferring ({}/{}"
                      + " consecutive unpriceable ticks before fail-close)",
                  input.getTenantId(),
                  book.listed(),
                  combinedFailures,
                  consecutiveMtmUnavailableTicks,
                  MTM_UNAVAILABLE_TRIP_TICKS);
          // PLAN-2026-07-22 (defer-page): make the defer operator-visible (YELLOW Discord page)
          // instead of a silent WARN. Emit ONCE per blip episode — on the FIRST defer tick
          // (consecutiveMtmUnavailableTicks == 1, the start of each episode since the counter
          // resets on any cleanly-priced tick) — so a transient blip = one page and a chronic
          // miss/clean flap = one page per miss-episode. audit.log(...) is a NEW activity command,
          // so it is strictly behind v>=2 (the widened debounce gate): an in-flight v1 defer
          // history replays with no emit. Never a trip (still returns false).
          if (mtmDebounceVersion >= 2 && consecutiveMtmUnavailableTicks == 1) {
            auditLog(
                KIND_ACCOUNT_MTM_DEFERRED,
                subject(
                    "trading_day",
                    tradingDay,
                    "listed",
                    book.listed(),
                    "failures",
                    combinedFailures,
                    "consecutive_ticks",
                    consecutiveMtmUnavailableTicks,
                    "trip_ticks",
                    MTM_UNAVAILABLE_TRIP_TICKS,
                    "scope",
                    "account"));
          }
          return false; // momentarily-unpriceable book — defer (not armed), do not trip yet.
        }
      }
      // Fail-closed trip (v0 / large book at v<3 / debounce satisfied at N) IF still unpriceable:
      // the book
      // is (partly) unpriceable so the MTM is unreliable — carry the full listed open-position
      // count
      // for the page (the number the operator must flatten by hand) but no MTM. listed() is the
      // whole book; positions() drops the ones whose state query failed.
      if (failsClosed(book.listed(), combinedFailures)) {
        if (paperNoHaltVersion >= 1 && allStrategiesOnPaper()) {
          return false; // paper: page, don't halt (see the change-id javadoc).
        }
        doTrip(
            "auto:account_mtm_unavailable",
            "auto:account_mtm_unavailable",
            null,
            book.listed(),
            null);
        return true; // cap engaged (fail-closed trip) — armed.
      }
    }
    // Book priced cleanly this tick (or an in-tick blip cleared) — reset the debounce counter so
    // only CONSECUTIVE unpriceable heartbeats accumulate toward a fail-close (pure workflow state;
    // a no-op at DEFAULT_VERSION where the counter is always 0).
    consecutiveMtmUnavailableTicks = 0;

    BigDecimal openMtm = valued.openMtm();
    if (condorMaxLossVersion >= 3 && realizedVersion >= 1) {
      BigDecimal condorRealized = execCondorRealized(book);
      if (condorRealized == null) {
        return false; // deferred like any per-strategy realized read (G2) — never a partial sum.
      }
      realized = realized.add(condorRealized);
    }
    BigDecimal totalPnl = realized.add(openMtm);
    if (totalPnl.compareTo(threshold.negate()) <= 0) {
      // Carry the full listed open-position count + current open MTM so the (no-flatten) page is
      // actionable.
      // reason == actor here (the heartbeat is its own actor); TRIP_ACTOR_ACCOUNT_DAILY_LOSS is the
      // value the rollover clear matches on, so the trip and the clear can never drift apart.
      doTrip(
          TRIP_ACTOR_ACCOUNT_DAILY_LOSS,
          TRIP_ACTOR_ACCOUNT_DAILY_LOSS,
          totalPnl,
          book.listed(),
          openMtm);
    }
    // Threshold resolved and the loss was evaluated against it — the cap is ARMED this tick.
    return true;
  }

  /** Open MTM ({@code sum (liveBid - entryPremium) * remainingQty * 100}) + the #quote failures. */
  private record OpenBookMtm(BigDecimal openMtm, int quoteFailures) {}

  /**
   * Values the open book by dispatching a per-position live-bid quote and summing the unrealized
   * P&amp;L per the cap definition. Shared by the trip-eval path and the Phase 2b re-page path so
   * the two agree and the quote loop is not duplicated. A missing quote increments {@code
   * quoteFailures} and is skipped (the caller decides fail-closed vs best-effort) — UNLESS the
   * contract has physically expired, see {@link #hasPhysicallyExpired}.
   */
  private OpenBookMtm valueOpenBook(AccountOpenBook book) {
    BigDecimal openMtm = BigDecimal.ZERO;
    int quoteFailures = 0;
    for (OpenPositionValuation pos : book.positions()) {
      BigDecimal bid = liveBid(pos.contractSymbol());
      if (bid == null) {
        // PLAN-2026-07-23 Phase 1: an EXPIRED contract's value is KNOWN (zero), not unknown. It is
        // delisted, so its quote is unavailable FOREVER — counting it as a quote failure
        // fail-CLOSES
        // the cap on every heartbeat for as long as the lot is listed (the 2026-07-22 staging_paper
        // halt: 2 of 3 positions expired days earlier => 2*2 > 3 => trip 47s after the open, every
        // session). Book the lot's REAL loss (0 - entryPremium) instead: a worthless expiry is a
        // total loss of the premium paid, so this makes the cap STRICTER, never looser.
        if (expiredWorthZeroVersion >= 1 && hasPhysicallyExpired(pos.contractSymbol())) {
          openMtm =
              openMtm.add(
                  pos.entryPremium()
                      .negate()
                      .multiply(BigDecimal.valueOf(pos.remainingQty()))
                      .multiply(CONTRACT_MULTIPLIER));
          continue;
        }
        quoteFailures++;
        continue;
      }
      // Unrealized P&L per the cap definition: (liveBid - entryPremium) * remainingQty * 100.
      BigDecimal perContract = bid.subtract(pos.entryPremium());
      openMtm =
          openMtm.add(
              perContract
                  .multiply(BigDecimal.valueOf(pos.remainingQty()))
                  .multiply(CONTRACT_MULTIPLIER));
    }
    if (condorMaxLossVersion >= 1) {
      openMtm = openMtm.subtract(book.condorMaxLoss());
    }
    return new OpenBookMtm(openMtm, quoteFailures);
  }

  /**
   * #908 (v&gt;=2): pages an unreadable condor hold once per streak REGARDLESS of book size. On a
   * large priced book one such hold stays under the fail-close bound — uncharged and otherwise
   * silent — so the debounce's own deferred page never fires for it. Sent BEST-EFFORT on a
   * one-attempt stub: it runs before the trip evaluation, and the default audit stub's unlimited
   * retries would stall the whole cap behind an audit outage. A failed send leaves the streak open
   * so the next tick retries the page.
   */
  private void pageCondorReadFailures(AccountOpenBook book) {
    if (condorMaxLossVersion < 2) {
      return;
    }
    int failures = book.condorMaxLoss() == null ? 1 : book.condorReadFailures();
    if (failures == 0) {
      condorReadFailureStreak = false;
      return;
    }
    if (condorReadFailureStreak) {
      return;
    }
    try {
      pageAudit.log(
          auditEvent(
              KIND_ACCOUNT_MTM_DEFERRED,
              subject(
                  "trading_day",
                  tradingDay,
                  "source",
                  "condor_read",
                  "condor_read_failures",
                  failures,
                  "listed",
                  book.listed(),
                  "scope",
                  "account")));
      condorReadFailureStreak = true;
    } catch (ActivityFailure e) {
      Workflow.getLogger(AccountKillSwitchWorkflowImpl.class)
          .warn("condor_read page failed (retried next tick): {}", e.getMessage());
    }
  }

  /**
   * #899 (v&gt;=1): folds each condor hold the activity could not value — a counted read failure,
   * or the whole condor charge when {@code condorMaxLoss} is null (an OLD pod answered mid-roll) —
   * into the book as a listed position that failed to value. The existing fail-close bound and MTM
   * debounce then handle it (deferred page, then {@code auto:account_mtm_unavailable}) instead of
   * the cap silently under-charging or the heartbeat throwing and disarming. Pure; no command. At
   * DEFAULT_VERSION the book is returned unchanged.
   */
  private AccountOpenBook foldCondorReadFailures(AccountOpenBook book) {
    if (condorMaxLossVersion < 1) {
      return book;
    }
    BigDecimal maxLoss = book.condorMaxLoss() == null ? BigDecimal.ZERO : book.condorMaxLoss();
    int failures = book.condorMaxLoss() == null ? 1 : book.condorReadFailures();
    if (failures == 0) {
      return book;
    }
    return new AccountOpenBook(
        book.positions(),
        book.listed() + failures,
        book.valueFailures() + failures,
        maxLoss,
        0,
        book.condorHolds(),
        book.condorHoldIds());
  }

  /**
   * PLAN-2026-07-23 Phase 1: has this contract physically expired as of the workflow's current
   * trading day? Compared against {@link #tradingDay} (already refreshed from {@code
   * calendar.todayEt()} at the top of the heartbeat) rather than a fresh Activity call, so this
   * adds NO command to the workflow's history. An unparseable OCC yields {@code null} from {@link
   * OccSymbol#expiryOf} and is treated as NOT expired — fail-safe, keeping the legacy
   * count-as-quote-failure behavior for anything we cannot positively date.
   */
  private boolean hasPhysicallyExpired(String contractSymbol) {
    LocalDate expiry = OccSymbol.expiryOf(contractSymbol);
    return expiry != null && tradingDay != null && !expiry.isAfter(tradingDay);
  }

  /**
   * PLAN-2026-07-22 (#591): caches the last-heartbeat open-book exposure for the reset banner
   * query. {@code book.listed()} (the whole book count) is stored ALWAYS; the SIGNED MTM is
   * refreshed ONLY when the WHOLE book priced — i.e. BOTH failure layers are clean: no {@code
   * positionState} read failures ({@code book.valueFailures() == 0}) AND no option-quote failures
   * ({@code valued.quoteFailures() == 0}). A value-failed position is dropped from {@code
   * book.positions()} and therefore silently missing from the MTM sum, so gating on {@code
   * quoteFailures} alone would cache a partial as the complete total — the exact "partial shown as
   * the total" mode this banner must never show. Mirrors the fail-closed trip's {@code
   * combinedFailures} (valueFailures + quoteFailures). A partial/thrown valuation leaves the prior
   * (or null) MTM untouched. Pure instance-field write (no command); safe at any replay version.
   */
  private void cacheOpenBookExposure(AccountOpenBook book, OpenBookMtm valued) {
    this.lastOpenPositions = book.listed();
    if (valued != null && book.valueFailures() == 0 && valued.quoteFailures() == 0) {
      this.lastOpenMtm = valued.openMtm();
    }
  }

  /**
   * PLAN-2026-07-22 in-tick quote re-fetch (v&gt;=1 primary defense). A momentary option-quote blip
   * on a SMALL unpriceable book usually clears within seconds; re-value the book up to {@link
   * #MTM_UNAVAILABLE_INTICK_REFETCHES} times WITHIN the heartbeat (short {@link Workflow#sleep}s)
   * and return the LAST valuation, so a blip that clears mid-tick never even reaches the cross-tick
   * debounce (no widened blind window). Only re-fetches while a QUOTE miss is the marginal cause of
   * the fail-close: a positionState-query failure ({@code valueFailures}) is fixed for the tick
   * (the book is read once) and can NEVER be cleared by re-quoting, so the loop is skipped when it
   * alone trips the bound (no futile quote dispatches / timers). The caller gates the call behind
   * the version marker, so the sleep + quote commands this issues are all behind {@code v>=1}.
   */
  private OpenBookMtm refetchSmallBookQuotes(AccountOpenBook book, OpenBookMtm valued) {
    if (failsClosed(book.listed(), book.valueFailures())) {
      return valued; // positionState failures alone trip the bound — re-quoting cannot clear them.
    }
    for (int attempt = 1;
        attempt <= MTM_UNAVAILABLE_INTICK_REFETCHES
            && failsClosed(book.listed(), book.valueFailures() + valued.quoteFailures());
        attempt++) {
      Workflow.getLogger(AccountKillSwitchWorkflowImpl.class)
          .warn(
              "account MTM unavailable (tenant={} listed={} failures={}) — in-tick re-fetch {}/{}",
              input.getTenantId(),
              book.listed(),
              book.valueFailures() + valued.quoteFailures(),
              attempt,
              MTM_UNAVAILABLE_INTICK_REFETCHES);
      Workflow.sleep(MTM_UNAVAILABLE_INTICK_REFETCH_DELAY);
      valued = valueOpenBook(book);
    }
    return valued;
  }

  /**
   * Phase 2b (risk C1) still-holding re-page. Called on every tripped tick (v&gt;=1). Re-pages at
   * most once every {@link #STILL_HOLDING_REPAGE_TICKS} while the cap stays tripped AND market-open
   * AND holding open positions. STOPS re-paging on market-close (counter reset), on holding-&gt;0
   * (empty book), and on reset/untrip (the heartbeat no longer reaches the tripped branch). A book
   * read failure or an unavailable quote degrade quietly (skip the page / omit the MTM) — never a
   * spurious alert.
   */
  private void maybeRepageWhileHolding() {
    // Only re-page during market hours (no overnight spam; a closed market also resets the cadence
    // so the first post-open re-page is a full window later, not immediate).
    if (!calendar.isMarketOpen()) {
      stillHoldingRepageTicks = 0;
      return;
    }
    stillHoldingRepageTicks++;
    if (stillHoldingRepageTicks < STILL_HOLDING_REPAGE_TICKS) {
      return;
    }
    // Throttle boundary reached — reset the window regardless of the outcome below (a failed read
    // or
    // a flat book waits another full window, never a per-tick retry storm).
    stillHoldingRepageTicks = 0;
    AccountOpenBook book;
    try {
      book = foldCondorReadFailures(accountPnl.accountOpenBook(input.getTenantId()));
    } catch (RuntimeException e) {
      return; // book read failed — degrade quietly, retry next window.
    }
    if (book.listed() <= 0) {
      // PLAN-2026-07-22 (#591, flatten-to-zero freshness): the book was flattened while still
      // tripped. Clear the cached exposure so the reset banner reads a flat book (0/null) instead
      // of the stale last-non-zero figure it would otherwise keep until the next reset+heartbeat.
      // cacheOpenBookExposure(0, null) alone would NOT null the MTM (it only refreshes it from a
      // present valuation), so zero BOTH fields explicitly. Pure field write (no command) —
      // replay-safe, no version gate.
      this.lastOpenPositions = 0;
      this.lastOpenMtm = null;
      return; // holding -> 0: nothing left to flatten, stop paging.
    }
    OpenBookMtm valued;
    try {
      valued = valueOpenBook(book);
    } catch (RuntimeException e) {
      valued = null; // quote activity threw — page the count/elapsed without an MTM figure.
    }
    // PLAN-2026-07-22 (#591): cache the still-holding exposure so the reset banner stays fresh to
    // within one STILL_HOLDING_REPAGE_TICKS re-page window (this call is throttled to the re-page
    // cadence, NOT every heartbeat — the figure an operator sees at reset can be up to one window
    // stale; the Phase-2 UI copy should say "as of last heartbeat/re-page", not "live"). This is
    // the reset-scenario value point — a tripped heartbeat never reaches the pre-trip cache above.
    cacheOpenBookExposure(book, valued);
    // Omit the MTM unless EVERY position priced: a partial (or thrown) valuation is unreliable, so
    // page the count + elapsed only rather than a misleading number.
    BigDecimal mtm = (valued != null && valued.quoteFailures() == 0) ? valued.openMtm() : null;
    emitStillHolding(book.listed(), mtm);
  }

  private void emitStillHolding(int openPositions, BigDecimal openMtm) {
    Map<String, Object> subj =
        subject(
            "reason", reason,
            "trading_day", tradingDay,
            "scope", "account",
            "open_positions", openPositions,
            "minutes_since_trip", minutesSinceTrip());
    if (openMtm != null) {
      subj.put("open_mtm", openMtm);
    }
    auditLog(KIND_ACCOUNT_STILL_HOLDING, subj);
  }

  private long minutesSinceTrip() {
    if (trippedAt == null) {
      return 0L;
    }
    return Duration.between(trippedAt, workflowNow()).toMinutes();
  }

  /**
   * Phase 2 (v&gt;=1): tenant-wide realized P&amp;L summed from broker-truth per-strategy reads.
   * The strategy list + per-strategy {@code broker_target} come from an Activity ({@code
   * tenantStrategyBrokerTargets}); the routed {@link DailyPnlExecActivity} stub per strategy is
   * built HERE, in workflow code, because {@code ExecActivitiesFactory.taskQueueFor} is workflow-
   * bound (the Spring bean has no Workflow context). Supports mixed broker_target tenants.
   *
   * <p><b>Guardrail G2 — account partial-sum FORBIDDEN, fail CLOSED.</b> If ANY per-strategy read
   * fails (exec down / queue backpressure / unroutable-bare broker_target) this returns {@code
   * null} (deferral) rather than defaulting that strategy to zero and summing a partial — a partial
   * would UNDER-count the loss and let the account cap under-protect. Also matches the existing
   * accountOpenBook propagate-don't-swallow discipline. The null deferral routes into G1 (skip-tick
   * + retry-in-options + bounded alert), never a spurious trip.
   */
  private BigDecimal execTenantRealized() {
    List<TenantStrategyBrokerTarget> strategies;
    try {
      strategies = accountPnl.tenantStrategyBrokerTargets(input.getTenantId());
    } catch (TemporalFailure e) {
      // The resolver throws fail-closed on an empty strategy set; treat any failure as a deferral.
      recordRealizedReadFailure(null, e.getMessage());
      return null;
    }
    this.realizedStrategies = strategies;
    BigDecimal total = BigDecimal.ZERO;
    for (TenantStrategyBrokerTarget s : strategies) {
      try {
        total =
            total.add(
                execRealized(s.brokerTarget())
                    .computeRealizedPnl(input.getTenantId(), s.strategyId(), tradingDay));
      } catch (TemporalFailure e) {
        // FAIL CLOSED (G2): a single unroutable/unavailable strategy defers the WHOLE tenant
        // compute
        // — never sum a partial. taskQueueFor(...) throws a non-retryable ApplicationFailure (a
        // TemporalFailure) synchronously on a null/bare broker_target, so an unroutable strategy is
        // caught here too.
        recordRealizedReadFailure(s.brokerTarget(), e.getMessage());
        return null;
      }
    }
    return total;
  }

  /**
   * #906 (v&gt;=3): sums each strategy's booked condor realized for today, read only when that
   * strategy's today's {@code CondorHoldWorkflow} is NOT in {@code book.condorHoldIds()}. While the
   * hold runs it is charged at its defined max loss instead, so the two never overlap: the charge
   * drops when the hold completes and the realized enters on the same tick. The book is read BEFORE
   * this, and a hold completes only after its flatten's closes are journaled, so a hold missing
   * from the book has its closes visible here. A null id list (an OLD pod answered mid-roll) skips
   * the read for the tick rather than risk double-counting a still-charged hold. A read failure
   * returns null (the caller defers, as for {@link #execTenantRealized}).
   *
   * <p>PAPER-scoped (same guard as {@code CondorSessionWorkflowImpl} / {@code
   * CondorScheduleBootstrapper}): a non-{@code -paper} strategy is read only at v&gt;=4 AND when
   * the operator has set {@code orchestrator.condor.live-realized-read-enabled} (#921 K3c). The
   * live exec worker is rolled by hand and may not register this activity; scheduling it there
   * before that roll would defer — and so disarm — a real-money cap on every tick.
   */
  private BigDecimal execCondorRealized(AccountOpenBook book) {
    if (book.condorHoldIds() == null) {
      return BigDecimal.ZERO;
    }
    BigDecimal total = BigDecimal.ZERO;
    for (TenantStrategyBrokerTarget s : realizedStrategies) {
      boolean paper = s.brokerTarget() != null && s.brokerTarget().endsWith("-paper");
      if (!paper && !(condorMaxLossVersion >= 4 && s.liveCondorRealizedRead())) {
        continue;
      }
      String todaysHold =
          WorkflowIds.condorHold(input.getTenantId(), s.strategyId(), tradingDay.toString());
      if (book.condorHoldIds().contains(todaysHold)) {
        continue;
      }
      try {
        total =
            total.add(
                execRealized(s.brokerTarget())
                    .computeCondorRealizedPnl(input.getTenantId(), s.strategyId(), tradingDay));
      } catch (TemporalFailure e) {
        recordRealizedReadFailure(s.brokerTarget(), e.getMessage());
        return null;
      }
    }
    return total;
  }

  /**
   * Builds the broker_target-routed {@link DailyPnlExecActivity} stub in WORKFLOW code (guardrail
   * G1 activity options: 12s start-to-close &lt; the 60s heartbeat cadence, up to 3 bounded retries
   * under a ~40s schedule-to-close ceiling, so a transient exec blip is absorbed by retry within
   * the tick; a genuine outage exhausts the budget and surfaces as a {@link TemporalFailure} the
   * caller turns into a deferred tick + bounded alert — never a trip). {@code taskQueueFor} is
   * deterministic/replay-safe.
   */
  private DailyPnlExecActivity execRealized(String brokerTarget) {
    return Workflow.newActivityStub(
        DailyPnlExecActivity.class,
        ActivityOptions.newBuilder()
            .setTaskQueue(ExecActivitiesFactory.taskQueueFor(brokerTarget))
            .setStartToCloseTimeout(Duration.ofSeconds(12))
            .setScheduleToCloseTimeout(Duration.ofSeconds(40))
            .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
            .build());
  }

  /**
   * Guardrail G1 bookkeeping for a deferred (failed/fail-closed) account-realized read: increments
   * the consecutive counter and, on crossing {@link #REALIZED_READ_FAILURE_ALERT_TICKS}, emits ONE
   * bounded alert with a DISTINCT reason (mirrors the {@code auto:account_mtm_unavailable}
   * precedent shape). Never calls {@code doTrip} — a missing/partial number is not a loss.
   */
  private void recordRealizedReadFailure(String brokerTarget, String err) {
    consecutiveRealizedReadFailures++;
    if (!realizedReadUnavailableAlerted
        && consecutiveRealizedReadFailures >= REALIZED_READ_FAILURE_ALERT_TICKS) {
      auditLog(
          KIND_REALIZED_READ_UNAVAILABLE,
          subject(
              "reason",
              "auto:account_realized_read_unavailable",
              "broker_target",
              brokerTarget,
              "consecutive_ticks",
              consecutiveRealizedReadFailures,
              "error",
              err,
              "trading_day",
              tradingDay,
              "scope",
              "account"));
      realizedReadUnavailableAlerted = true;
    }
  }

  /** Fetches the live bid for one contract; null when the quote is UNAVAILABLE/FAILED/absent. */
  private BigDecimal liveBid(String contractSymbol) {
    GetOptionQuoteRequest qreq = new GetOptionQuoteRequest();
    qreq.setSchemaVersion(1L);
    qreq.setTenantId(input.getTenantId());
    // The account scope has no single strategy; the quote read is symbol-only, but the request
    // schema requires a strategy_id. Use the account sentinel (the market-data read does not gate
    // on it).
    qreq.setStrategyId(ACCOUNT_SCOPE);
    qreq.setContractSymbol(contractSymbol);
    OptionQuoteResult quote = optionQuote.getOptionQuote(qreq);
    if (quote == null
        || quote.getStatus() != OptionQuoteResult.Status.OK
        || quote.getBid() == null) {
      return null;
    }
    return quote.getBid();
  }

  private static boolean failsClosed(int listed, int failures) {
    boolean exceedsRelative = (long) failures * RELATIVE_FAILURE_THRESHOLD_MULTIPLIER > listed;
    boolean tripsSmallBookFloor = listed <= SMALL_BOOK_MAX_POSITIONS && failures >= 1;
    return exceedsRelative || tripsSmallBookFloor;
  }

  /**
   * True when this tick's realized read resolved at least one strategy and every one trades on a
   * {@code -paper} broker target. Empty (legacy realized path, or an unread list) is not paper, so
   * an account that cannot be shown to be paper keeps the fail-closed trip.
   */
  private boolean allStrategiesOnPaper() {
    return !realizedStrategies.isEmpty()
        && realizedStrategies.stream()
            .allMatch(s -> s.brokerTarget() != null && s.brokerTarget().endsWith("-paper"));
  }

  /**
   * Resolves the effective account loss cap (v&gt;=1 only).
   *
   * <p>Precedence: when {@code account_daily_loss_pct} is set ({@code > 0}) the pct cap is
   * preferred over the absolute threshold. If start-of-day equity is known we return {@code pct x
   * sodEquity}; if not, we attempt to capture it ONCE for the day (lazily) and, on success, use it.
   *
   * <p><b>SOD-equity-unavailable degrade — fail SAFE, not fail loud.</b> If the pct cap is
   * configured but start-of-day equity cannot be read (null broker_target, or the equity snapshot
   * fails/returns ≤0), we do NOT trip on an unknown base and do NOT crash the heartbeat. Instead we
   * DEFER the pct evaluation this tick and FALL BACK to the absolute threshold only if one is also
   * configured (else return null => the cap is inert this tick). {@code sodEquity} stays null, so
   * the next heartbeat retries the capture until it succeeds. Rationale: the pct cap is an ADDITIVE
   * portfolio safety net — the per-strategy {@code daily_loss_threshold} and the notional cap still
   * protect — so an equity-read outage must not disable trading via a spurious account trip, nor
   * trip on a guessed base. (Distinct from {@code auto:account_mtm_unavailable}, which fail-CLOSES
   * on an OPEN-POSITION quote outage — a different condition; do not conflate.)
   */
  private BigDecimal resolveEffectiveThreshold(BigDecimal absolute, BigDecimal pct) {
    if (pct == null || pct.signum() <= 0) {
      return absolute; // pct cap not configured => legacy absolute path.
    }
    if (sodEquity == null) {
      // Capture SOD equity ONCE per day, lazily, on the first heartbeat that needs it. captureSod-
      // Equity sets capDeferReason (broker_target_unresolved / snapshot_failed) on a null return.
      sodEquity = captureSodEquity();
    }
    if (sodEquity == null || sodEquity.signum() <= 0) {
      // DEFER: equity unknown/non-positive this tick. Fall back to the absolute threshold if one
      // exists. Carry the typed defer reason so the cap-inactive page names WHY the net is off.
      if (sodEquity != null) {
        // Snapshot returned a non-positive equity (distinct from an unresolved target / failed
        // read).
        capDeferReason = DEFER_EQUITY_NONPOSITIVE;
      }
      return absolute;
    }
    // Armed: SOD-equity base resolved — clear any stale defer reason.
    capDeferReason = null;
    return pct.multiply(sodEquity);
  }

  /**
   * Reads the tenant's start-of-day account equity by dispatching the read-only {@link
   * AccountSnapshotActivity} (Alpaca {@code /v2/account} net-liquidation {@code equity}) to the
   * tenant's {@code broker-<target>} task queue — the SAME activity the dashboard's {@code
   * AccountSnapshotWorkflow} and the notional-cap sizing path already use (no exec/broker contract
   * change). Returns {@code null} when the broker_target cannot be resolved or the read fails — the
   * caller fails SAFE (defers). Determinism: the request is built from the resolved broker_target +
   * tenant id only (no clock/random reads).
   *
   * <p><b>"Start-of-day" = the equity at the FIRST market-open heartbeat that needs it that day</b>
   * (captured lazily, then frozen for the day and carried across continue-as-new), NOT the prior
   * session's close. On a mid-session pod restart the first post-restart heartbeat re-captures from
   * a now-null {@code sodEquity}, so the "SOD" base can drift to the intra-day equity at restart.
   * Accepted: {@code AccountSnapshotResult} exposes only current {@code equity} (no prior-close /
   * last_equity field), and the pct cap is an additive net where an approximate base is acceptable;
   * a drift on restart loosens/tightens the cap slightly rather than disabling it.
   *
   * <p><b>Degrade, do not throw.</b> The stub build ({@link ExecActivitiesFactory#taskQueueFor})
   * and {@link AccountSnapshotRequest.BrokerTarget#fromValue} are INSIDE the try: a legal-but-
   * unroutable {@code broker_target} (a bare {@code paper}/{@code live} in {@code
   * ExecActivitiesFactory.LEGACY_BARE_TARGETS}) throws {@code ApplicationFailure}/{@code
   * IllegalArgumentException} synchronously, and we want that to DEFER (return null) like every
   * other unavailable-equity path — NOT propagate to {@code run()} as a heartbeat error. This stays
   * inside the existing {@code v>=1} pct path and adds no command, so it needs no new version gate.
   */
  private BigDecimal captureSodEquity() {
    String brokerTarget = tenantConfig.tenantBrokerTarget(input.getTenantId());
    if (brokerTarget == null || brokerTarget.isBlank()) {
      // Fail-LOUD (PLAN-2026-07-22): a configured cap whose broker_target does not resolve is the
      // structural silent-unprotect (a DB-onboarded tenant absent from the enumeration source, or a
      // strategy with no routable target). WARN + a typed reason so the cap-inactive page names it
      // rather than deferring silently.
      capDeferReason = DEFER_BROKER_TARGET_UNRESOLVED;
      Workflow.getLogger(AccountKillSwitchWorkflowImpl.class)
          .warn(
              "SOD-equity capture: broker_target unresolved for tenant={} — pct cap NOT arming this"
                  + " tick (deferring; reason={})",
              input.getTenantId(),
              DEFER_BROKER_TARGET_UNRESOLVED);
      return null;
    }
    try {
      AccountSnapshotActivity accountStub =
          Workflow.newActivityStub(
              AccountSnapshotActivity.class,
              ActivityOptions.newBuilder()
                  .setTaskQueue(ExecActivitiesFactory.taskQueueFor(brokerTarget))
                  .setStartToCloseTimeout(Duration.ofSeconds(15))
                  .setScheduleToCloseTimeout(Duration.ofSeconds(60))
                  .setRetryOptions(RetryOptions.newBuilder().setMaximumAttempts(3).build())
                  .build());
      AccountSnapshotRequest request = new AccountSnapshotRequest();
      request.setSchemaVersion(1L);
      request.setBrokerTarget(AccountSnapshotRequest.BrokerTarget.fromValue(brokerTarget));
      request.setTenantId(input.getTenantId());
      request.setCorrelationId(input.getTenantId() + "/account/sod-equity");
      AccountSnapshotResult result = accountStub.accountSnapshot(request);
      if (result == null || result.getEquity() == null) {
        // A successful call that carried no equity is a failed read for cap purposes.
        capDeferReason = DEFER_SNAPSHOT_FAILED;
        return null;
      }
      return result.getEquity();
    } catch (TemporalFailure | IllegalArgumentException e) {
      // Fail SAFE: a broker/equity outage (after Temporal's own retries) OR an unroutable/bare
      // broker_target leaves sodEquity null so the pct check defers and retries next tick — it does
      // NOT trip on an unknown base and does NOT surface as a heartbeat error / cap-off audit spam.
      capDeferReason = DEFER_SNAPSHOT_FAILED;
      Workflow.getLogger(AccountKillSwitchWorkflowImpl.class)
          .warn(
              "SOD-equity snapshot failed; deferring pct cap this tick tenant={} broker_target={} err={}",
              input.getTenantId(),
              brokerTarget,
              e.getMessage());
      return null;
    }
  }

  @Override
  public void tripValidator(TripKillSwitchRequest request) {
    if (tripped) {
      // #668 scoping — DELIBERATELY no operator-takeover branch here, unlike
      // KillSwitchWorkflowImpl. The takeover exists because one-click Deactivate trips the
      // PER-STRATEGY switch and could land on its auto trip; the account cap has NO operator trip
      // route at all (its external surface is state-read + reset — AccountKillSwitchController —
      // and nothing else calls this update with an operator actor), so the
      // operator-over-auto case is structurally unreachable. If an operator trip surface is ever
      // added for the cap, port the takeover with it.
      throw new IllegalStateException("already_tripped");
    }
    if (request.getReason() == null || request.getReason().isBlank()) {
      throw new IllegalArgumentException("reason_required");
    }
    if (request.getActor() == null || request.getActor().isBlank()) {
      throw new IllegalArgumentException("actor_required");
    }
  }

  @Override
  public void trip(TripKillSwitchRequest request) {
    // Manual operator trip: no open-book context (and, at v>=1, an explicit operator trip still
    // flattens — the deliberate one-click flatten path).
    doTrip(request.getReason(), request.getActor(), request.getValue(), null, null);
  }

  @Override
  public void resetValidator(ResetKillSwitchRequest request) {
    if (!tripped) {
      throw new IllegalStateException("not_tripped");
    }
    String a1 = request.getApproverId1();
    if (a1 == null || a1.isBlank()) {
      throw new IllegalArgumentException("approver_id_1_required");
    }
  }

  @Override
  public void reset(ResetKillSwitchRequest request) {
    long cooldownSecs = DEFAULT_RESET_COOLDOWN_SECS;
    clearTrippedState();
    this.coolingDownUntil = workflowNow().plusSeconds(cooldownSecs);
    // PLAN-2026-07-22: clear the MTM-unavailable debounce so a later re-trip starts a fresh N-tick
    // count (else a post-cooldown unpriceable tick would immediately re-fail-close on the stale
    // counter). Pure workflow state; a no-op at DEFAULT_VERSION where the counter is always 0.
    // NOT part of clearTrippedState(): this counter accumulates on UNTRIPPED ticks (it is the
    // pre-trip debounce), and the rollover clear's branch already zeroes it for the new day.
    this.consecutiveMtmUnavailableTicks = 0;

    Map<String, Object> subj =
        subject(
            "approver_id_1",
            request.getApproverId1(),
            "via",
            "manual_reset",
            "cooling_down_until",
            coolingDownUntil,
            "cooldown_secs",
            cooldownSecs);
    if (request.getNote() != null && !request.getNote().isBlank()) {
      subj.put("note", request.getNote());
    }
    // PLAN-2026-07-22 (#591): enrich the reset audit with the open exposure the operator resumed on
    // (mirrors the doTrip / still-holding subjects) so a blind "reset to trade again" over an
    // underwater book is recorded. Cached last-heartbeat values; omitted when null. Payload only.
    if (lastOpenPositions != null) {
      subj.put("open_positions", lastOpenPositions);
    }
    if (lastOpenMtm != null) {
      subj.put("open_mtm", lastOpenMtm);
    }
    auditLog(KIND_KILL_SWITCH_RESET_APPROVED, subj);
  }

  /**
   * Clears the trip tuple as a UNIT — the four fields {@link #doTrip} sets together and that both
   * {@link #killswitchState()} and {@link #buildCarryForwardInput()} project together — plus the
   * still-holding re-page window, which only ever advances on a tripped tick and so is tripped
   * state too (leaving it stale would make the first re-page after a later re-trip fire immediately
   * instead of a full {@link #STILL_HOLDING_REPAGE_TICKS} window later). Shared by the two un-trip
   * paths ({@link #reset} and the trading-day rollover clear in {@link #heartbeat()}) so a field
   * added to the trip state can never be cleared by one and leaked by the other — {@code actor} in
   * particular is the rollover clear's own discriminator, so a stale value there would be
   * self-corrupting rather than cosmetic.
   *
   * <p>Deliberately does NOT touch {@code coolingDownUntil}: only {@link #reset} arms a cooldown. A
   * rollover clear that armed one would be inert for that window at {@code heartbeat()}'s cooldown
   * check AND have {@code RiskActivitiesImpl.checkAccountKillSwitch} reject entries with {@code
   * KILL_SWITCH_COOLING_DOWN} — for exactly the window the clear exists to end. Nor {@code
   * consecutiveMtmUnavailableTicks}, which is pre-trip (untripped-tick) state; see {@link #reset}.
   */
  private void clearTrippedState() {
    this.tripped = false;
    this.reason = "";
    this.actor = "";
    this.trippedAt = null;
    // #670: the trip's trading-day tag dies with the trip.
    this.trippedTradingDay = null;
    // Phase 2b: clear the still-holding re-page window so a later re-trip starts a fresh cadence.
    this.stillHoldingRepageTicks = 0;
  }

  @Override
  public KillSwitchState killswitchState() {
    KillSwitchState s = new KillSwitchState();
    s.setSchemaVersion(1L);
    s.setTripped(tripped);
    s.setReason(reason == null ? "" : reason);
    s.setActor(actor == null ? "" : actor);
    s.setTrippedAt(trippedAt);
    s.setCoolingDownUntil(coolingDownUntil);
    s.setTradingDay(tradingDay);
    // PLAN-2026-07-22 (#591): nullable pass-through of the cached last-heartbeat exposure so the
    // reset banner can show what the tenant still holds. Null on the per-strategy kill switch
    // (never
    // cached) and before the first valued heartbeat.
    s.setOpenPositions(lastOpenPositions == null ? null : lastOpenPositions.longValue());
    s.setOpenMtm(lastOpenMtm);
    return s;
  }

  /**
   * Core trip mutation. {@code openPositions} / {@code openMtm} are the open-book context computed
   * by the heartbeat right before an AUTO trip (null for a manual operator trip); they only enrich
   * the {@code flatten=manual} page and, being audit subject/activity-input payloads, are
   * replay-ignored (no version gate needed for them).
   *
   * <p>Phase 2 (PLAN-2026-07-15) no-auto-flatten policy, gated by {@link
   * #VERSION_ACCOUNT_TRIP_NO_AUTO_FLATTEN} and scoped to AUTO trips only: at {@code v>=1} an AUTO
   * trip (reason {@code auto:*} — the 10% cap breach or the fail-closed MTM-unavailable trip) HALTS
   * + PAGES but does NOT auto-flatten (skips the cascade, stamps {@code flatten=manual} + the
   * open-book context). An explicit MANUAL operator trip via {@link #trip} STILL flattens — the
   * deliberate one-click flatten path. At {@link Workflow#DEFAULT_VERSION} the cascade always fires
   * (byte-identical legacy replay), regardless of reason.
   */
  private void doTrip(
      String tripReason,
      String tripActor,
      BigDecimal tripValue,
      Integer openPositions,
      BigDecimal openMtm) {
    this.tripped = true;
    this.reason = tripReason;
    this.actor = tripActor;
    this.trippedAt = workflowNow();
    // #669: the trip itself pages loudly today — the daily still-tripped reminder starts TOMORROW.
    this.lastStillTrippedPageDay = tradingDay;
    // #670: which trading day this trip belongs to (see the field javadoc).
    this.trippedTradingDay = tradingDay;

    // Read the gate ONCE at a stable point before any command. The skip-flatten branch (and its
    // flatten=manual subject key) is strictly behind v>=1 AND an auto: reason; at DEFAULT_VERSION
    // the pre-change stream (no flatten key, cascade dispatched) replays byte-identically.
    int noAutoFlattenVersion =
        Workflow.getVersion(VERSION_ACCOUNT_TRIP_NO_AUTO_FLATTEN, Workflow.DEFAULT_VERSION, 1);
    // AUTO trips (auto:account_daily_loss / auto:account_mtm_unavailable) halt + page but no longer
    // flatten; a MANUAL operator trip still flattens.
    boolean autoTrip = tripReason != null && tripReason.startsWith("auto:");
    boolean skipFlatten = noAutoFlattenVersion >= 1 && autoTrip;

    Map<String, Object> subj =
        subject(
            "reason", tripReason,
            "actor", tripActor,
            "tripped_at", trippedAt,
            "trading_day", tradingDay,
            "scope", "account");
    if (tripValue != null) {
      subj.put("value", tripValue);
    }
    if (skipFlatten) {
      // auto_flatten=false: the operator flattens manually. Surfaced by KillSwitchAlerter as an
      // explicit "positions were NOT auto-flattened" page line, enriched with the open-book
      // context.
      subj.put("flatten", "manual");
      if (openPositions != null) {
        subj.put("open_positions", openPositions);
      }
      if (openMtm != null) {
        subj.put("open_mtm", openMtm);
      }
    }
    auditLog(KIND_KILL_SWITCH_TRIPPED, subj);

    if (!skipFlatten) {
      // MANUAL operator trip (deliberate flatten) OR legacy DEFAULT_VERSION replay: dispatch the
      // auto-flatten cascade. Best-effort async, fired detached so the trip update returns
      // promptly.
      String selfWfId = Workflow.getInfo().getWorkflowId();
      Async.function(
          cascade::cascadeAccountRiskBreach, input.getTenantId(), selfWfId, tripReason, tripActor);
    }
  }

  private void auditLog(String kind, Map<String, Object> subj) {
    audit.log(auditEvent(kind, subj));
  }

  private AuditEvent auditEvent(String kind, Map<String, ?> subj) {
    AuditEvent e = new AuditEvent();
    e.setSchemaVersion(1L);
    e.setTenantId(input.getTenantId());
    e.setStrategyId(ACCOUNT_SCOPE);
    e.setEventId(Workflow.randomUUID().toString());
    e.setOccurredAt(workflowNow());
    e.setKind(kind);
    e.setSubject(new LinkedHashMap<>(subj));
    e.setActor("workflow:AccountKillSwitchWorkflow");
    e.setWorkflowId(Workflow.getInfo().getWorkflowId());
    e.setCorrelationId(input.getTenantId() + "/account");
    return e;
  }

  private static Map<String, Object> subject(Object... kv) {
    if ((kv.length & 1) != 0) {
      throw new IllegalArgumentException("subject() requires an even number of key/value args");
    }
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
