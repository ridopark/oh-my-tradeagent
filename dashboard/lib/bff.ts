import "server-only";
import { finite, parseSubject, type Trade } from "@/lib/trades";
import type {
  AccountKillSwitch,
  LiveConnection,
  LiveMarksResponse,
  Order,
  Portfolio,
  PortfolioHistory,
  Position,
  UnmanagedPosition,
} from "@/lib/types";
import { auth } from "@/auth";
import { occFromParts } from "@/lib/occ";
import type {
  EngineList,
  WatchlistIdea,
  WatchlistPastIdea,
  WatchlistReplica,
} from "@/lib/watchlist";
import type { DarkpoolPrintsPage, DarkpoolSummary } from "@/lib/darkpool";

// Server-ONLY client for the off-ingress tenant-dashboard BFF. Never import this from a client
// component. It reads the verified tenant_id from the session and injects it as X-Tenant-Id behind
// the shared service token — the BFF trusts that header precisely because the only thing that can
// reach it (network isolation) is this server, which sets the header only after Auth.js verified
// the identity.
// Exported so the operator admin client (lib/adminBff.ts) shares the SAME base URL, token, and the
// timeout-ordering invariant below rather than re-declaring them (and risking drift).
export const BFF_URL = process.env.BFF_INTERNAL_URL ?? "http://localhost:8083";
export const BFF_TOKEN = process.env.BFF_SHARED_TOKEN ?? "";
// Upper bound on a single BFF call so an unreachable/slow BFF can't hang a page render. Top rung of
// an ordering invariant that keeps /status degrading (not 500-ing) under an orchestrator stall:
//   AccountEquityClient.RESULT_TIMEOUT_SECONDS (8s inner worker wait)
//     <= bff.portfolio.subread-timeout-seconds (9s BFF per-section budget)
//     <= this (12s). Lowering this below the BFF budget re-introduces the 500 it was meant to kill.
export const BFF_TIMEOUT_MS = 12_000;

if (!BFF_TOKEN) {
  // Misconfiguration: without the shared token every BFF call gets a 401. Surface it loudly rather
  // than letting it look like an auth bug at request time.
  console.error(
    "BFF_SHARED_TOKEN is empty — all tenant-dashboard-bff calls will be rejected (401).",
  );
}

export class NotAuthenticatedError extends Error {}

// `timeoutMs` defaults to the page-render budget above. Only the /live client polls pass a shorter
// one: a 1s poll whose request hangs for 12s just stacks up behind itself.
async function bffGet<T>(path: string, timeoutMs: number = BFF_TIMEOUT_MS): Promise<T> {
  const session = await auth();
  const tenantId = session?.tenantId;
  if (!tenantId) {
    throw new NotAuthenticatedError("no tenant in session");
  }
  const res = await fetch(`${BFF_URL}${path}`, {
    headers: {
      Authorization: `Bearer ${BFF_TOKEN}`,
      "X-Tenant-Id": tenantId,
    },
    // Dashboard reads are always live — never serve a cached tenant's data.
    cache: "no-store",
    // Abort a hung/unreachable BFF rather than block the server-rendered page indefinitely.
    signal: AbortSignal.timeout(timeoutMs),
  });
  if (!res.ok) {
    throw new Error(`BFF ${path} -> ${res.status}`);
  }
  return (await res.json()) as T;
}

// Non-throwing sibling of bffGet: returns the raw status + parsed body so a caller can branch on
// an EXPECTED non-2xx instead of catching. bffGet's throw-on-error is right for a page render (a
// failed read is a data outage); it is wrong for the manual-entry reads, where 400/404/503 are
// each a distinct thing to tell the operator.
async function bffGetRaw(path: string): Promise<{ status: number; body: unknown }> {
  const session = await auth();
  const tenantId = session?.tenantId;
  if (!tenantId) {
    throw new NotAuthenticatedError("no tenant in session");
  }
  const res = await fetch(`${BFF_URL}${path}`, {
    headers: {
      Authorization: `Bearer ${BFF_TOKEN}`,
      "X-Tenant-Id": tenantId,
    },
    cache: "no-store",
    signal: AbortSignal.timeout(BFF_TIMEOUT_MS),
  });
  let parsed: unknown = null;
  try {
    parsed = await res.json();
  } catch {
    parsed = null;
  }
  return { status: res.status, body: parsed };
}

export interface Envelope<T> {
  tenant_id: string;
  count: number;
  items: T[];
}

// Server-ONLY POST to the BFF. Mirrors bffGet (same X-Tenant-Id injection behind the shared token)
// but sends a JSON body and, crucially, DOES NOT throw on a non-2xx — it returns the raw status +
// parsed body so the caller can branch on the BFF's typed 409 envelopes (circuit_breaker_active /
// not_tripped) rather than treating an expected "please wait" as a 500.
async function bffPost(
  path: string,
  body: unknown,
  // Optional attribution-only headers threaded onto the request (e.g. X-Operator-Id carrying the
  // verified session email for per-human audit). NEVER an auth boundary — the BFF authorizes on the
  // injected X-Tenant-Id + its own dark flags; these are recorded, not trusted for access.
  extraHeaders?: Record<string, string>,
): Promise<{ status: number; body: unknown }> {
  const session = await auth();
  const tenantId = session?.tenantId;
  if (!tenantId) {
    throw new NotAuthenticatedError("no tenant in session");
  }
  const res = await fetch(`${BFF_URL}${path}`, {
    method: "POST",
    // extraHeaders is spread FIRST so the injected Authorization / X-Tenant-Id / Content-Type always
    // win — a caller's attribution headers can never override the fail-closed tenant boundary.
    headers: {
      ...extraHeaders,
      Authorization: `Bearer ${BFF_TOKEN}`,
      "X-Tenant-Id": tenantId,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(body),
    cache: "no-store",
    signal: AbortSignal.timeout(BFF_TIMEOUT_MS),
  });
  let parsed: unknown = null;
  try {
    parsed = await res.json();
  } catch {
    parsed = null; // empty/non-JSON body — the status alone drives the branch.
  }
  return { status: res.status, body: parsed };
}

export const getAccountKillSwitch = () =>
  bffGet<AccountKillSwitch>("/api/account-killswitch");

// Whether this tenant's LIVE strategies are actually cleared to place real-money orders.
//
// The orchestrator refuses a live BTO unless a non-stale LivePromotionApproved exists, and that
// approval EXPIRES (30 days). In 2026-09 it lapsed on all three live tenants and every entry was
// refused for seven days while /live looked completely normal — this is the state that makes that
// visible. `expiring` is as important as `stale`: the outage was an expiry, not an absence.
//
// `overall` is the most severe status across the tenant's live strategies, ranked server-side:
//   stale | absent | deactivated | config_changed
//                    — orders are being refused RIGHT NOW (the gate's own classification)
//   unknown          — the state could not be read; never treat as cleared
//   expiring         — still trading, but the approval lapses within 7 days
//   active           — cleared
//   none             — the tenant has no live strategies (paper-only); render nothing
export type LivePromotionStatus =
  | "active"
  | "expiring"
  | "stale"
  | "absent"
  | "deactivated"
  | "config_changed"
  | "unknown";
export interface LivePromotionStrategy {
  strategy_id: string;
  broker_target: string;
  status: LivePromotionStatus;
  expires_at: string | null;
  days_remaining: number | null;
}
export interface LivePromotion {
  tenant_id: string;
  overall: LivePromotionStatus | "none";
  strategies: LivePromotionStrategy[];
}
export const getLivePromotion = () =>
  bffGet<LivePromotion>("/api/live-promotion");

// Typed result of a reset attempt. Never throws on the expected 409s — the UI needs to SHOW the wait
// (circuit_breaker_active, with the resettableAt to resync its countdown) or the no-op (not_tripped)
// rather than crash. `ok` is the 200 RESET path.
export type ResetAccountKillSwitchResult =
  | { ok: true }
  | { ok: false; error: "circuit_breaker_active"; resettableAt: string | null }
  | { ok: false; error: "not_tripped" }
  | { ok: false; error: "unauthorized" }
  | { ok: false; error: "unknown"; status: number };

export async function resetAccountKillSwitch(): Promise<ResetAccountKillSwitchResult> {
  const { status, body } = await bffPost("/api/account-killswitch/reset", {});
  if (status === 200) {
    return { ok: true };
  }
  if (status === 409) {
    const err = (body as { error?: string } | null)?.error;
    if (err === "circuit_breaker_active") {
      const b = body as { resettableAt?: string | null };
      return {
        ok: false,
        error: "circuit_breaker_active",
        resettableAt: b.resettableAt ?? null,
      };
    }
    // The only other documented 409 is not_tripped (already reset / never tripped).
    return { ok: false, error: "not_tripped" };
  }
  if (status === 401) {
    return { ok: false, error: "unauthorized" };
  }
  return { ok: false, error: "unknown", status };
}

// Typed result of a per-position force-exit (POST /api/positions/force-close). Like the kill-switch
// reset it never throws on the expected non-2xx — the /live button needs to SHOW the outcome:
//   ok            — 202 ACCEPTED (exit placed) or 200 (benign no-op / phantom cleared).
//   disabled      — 404 {"error":"force_close_disabled"}: the BFF dark flag is off (should be
//                   unreachable when the paired UI flag gates the button, but handled defensively).
//   alreadyClosed — 409 {"error":"position_already_closed"}: the workflow terminated between render
//                   and click (self-heal / EOD flatten / already-cleared phantom).
// Any other status (403 cross-tenant, 401, 400) falls through as ok:false with no branch flag.
export type ForcePositionExitResult = {
  ok: boolean;
  disabled?: boolean;
  alreadyClosed?: boolean;
};

// Drive the EXISTING PositionWorkflow.force_close Update via the dark-gated BFF endpoint. `operatorId`
// (the verified session email) is threaded as X-Operator-Id for per-human audit attribution — the BFF
// records operator_id = "tenant:<tenant>:<email>"; it is attribution-only, never an authz principal
// (the BFF authorizes on the injected X-Tenant-Id + the tenant-prefix guard + its own dark flag).
export async function forcePositionExit(
  workflowId: string,
  reason: string,
  operatorId?: string,
): Promise<ForcePositionExitResult> {
  const { status, body } = await bffPost(
    "/api/positions/force-close",
    { workflow_id: workflowId, reason },
    operatorId ? { "X-Operator-Id": operatorId } : undefined,
  );
  const err = (body as { error?: string } | null)?.error;
  if (status === 404 && err === "force_close_disabled") {
    return { ok: false, disabled: true };
  }
  if (status === 409 && err === "position_already_closed") {
    return { ok: false, alreadyClosed: true };
  }
  if (status === 200 || status === 202) {
    return { ok: true };
  }
  return { ok: false };
}

// Typed result of POST /api/positions/adopt. Non-throwing, like its siblings:
//   ADOPTED        — a PositionWorkflow now manages the lot.
//   ALREADY_OWNED  — something already manages it; nothing changed.
//   PENDING        — the adoption is still running; the next refresh shows the outcome.
//   REFUSED_*      — nothing changed; `reason` says why for REFUSED_UNSAFE.
//   disabled       — 404 {"error":"adopt_disabled"}: the BFF dark flag is off.
export type AdoptResult = {
  outcome:
    | "ADOPTED"
    | "ALREADY_OWNED"
    | "PENDING"
    | "REFUSED_NOT_HELD"
    | "REFUSED_NO_ANCHOR"
    | "REFUSED_UNSAFE"
    | "disabled"
    | "error";
  reason?: string | null;
  qty?: number | null;
};

// Hand an unmanaged broker lot to a PositionWorkflow under `strategyId`'s config.
export async function adoptPosition(
  occ: string,
  strategyId: string,
  operatorId?: string,
): Promise<AdoptResult> {
  const { status, body } = await bffPost(
    "/api/positions/adopt",
    { occ, strategy_id: strategyId },
    operatorId ? { "X-Operator-Id": operatorId } : undefined,
  );
  const b = (body ?? {}) as { error?: string; outcome?: string; reason?: string; qty?: number };
  if (status === 404 && b.error === "adopt_disabled") {
    return { outcome: "disabled" };
  }
  const known = [
    "ADOPTED",
    "ALREADY_OWNED",
    "PENDING",
    "REFUSED_NOT_HELD",
    "REFUSED_NO_ANCHOR",
    "REFUSED_UNSAFE",
  ] as const;
  const outcome = known.find((k) => k === b.outcome);
  if (outcome && (status === 200 || status === 202 || status === 409)) {
    return { outcome, reason: b.reason ?? null, qty: b.qty ?? null };
  }
  return { outcome: "error" };
}

// Typed result of arming a per-position trailing stop (POST /api/positions/arm-trail). Same
// non-throwing contract as its siblings, with one extra outcome that matters more here than
// anywhere else on the page:
//   ok           — 202 ARMED. `givebackPct`/`stopPrice` echo what the WORKFLOW resolved (it picks
//                  the anchor itself), not what was requested.
//   alreadyArmed — 200 ALREADY_ARMED: a trail was already running and this did not loosen it.
//   rejected     — 422: the workflow REFUSED. Nothing is armed and the position is unprotected, so
//                  this must never be reported as success. `reason` is the workflow's own
//                  (subscription_failed / anchor_unresolvable / invalid_giveback).
//   disabled     — 404 {"error":"arm_trail_disabled"}: the BFF dark flag is off.
export type ArmTrailResult = {
  ok: boolean;
  disabled?: boolean;
  alreadyArmed?: boolean;
  rejected?: boolean;
  reason?: string;
  givebackPct?: number;
  stopPrice?: number | null;
};

// Drive PositionWorkflow.arm_trail via the dark-gated BFF endpoint: arm the existing chandelier
// trail on THIS position only. `givebackPct` must be in (0, 0.5]; the BFF pre-validates it so an
// out-of-range value is a 400 rather than a Temporal update-rejected 409.
//
// `peakPremium` (#778) is sent ONLY when the operator explicitly chose the "peak since entry"
// anchor offered by fetchArmAnchors — never a page-rendered CURRENT premium, which is already
// seconds stale. Omitted, the workflow resolves the anchor from its own bid / a fresh quote,
// exactly as before.
export async function armPositionTrail(
  workflowId: string,
  givebackPct: number,
  operatorId?: string,
  peakPremium?: number,
): Promise<ArmTrailResult> {
  const { status, body } = await bffPost(
    "/api/positions/arm-trail",
    {
      workflow_id: workflowId,
      giveback_pct: givebackPct,
      ...(peakPremium != null ? { peak_premium: peakPremium } : {}),
    },
    operatorId ? { "X-Operator-Id": operatorId } : undefined,
  );
  const b = body as {
    error?: string;
    reason?: string;
    giveback_pct?: number;
    stop_price?: number | null;
  } | null;
  if (status === 404 && b?.error === "arm_trail_disabled") {
    return { ok: false, disabled: true };
  }
  // 422 is the load-bearing case: a refused arm must not read as success anywhere up the stack.
  if (status === 422) {
    return { ok: false, rejected: true, reason: b?.reason };
  }
  // 202 ⟺ ARMED, 200 ⟺ ALREADY_ARMED. Branch on the STATUS for the same reason trimPosition does:
  // collapsing them would paint a green "stop set" over a request that changed nothing.
  if (status === 202) {
    return { ok: true, givebackPct: b?.giveback_pct, stopPrice: b?.stop_price ?? null };
  }
  if (status === 200) {
    return {
      ok: false,
      alreadyArmed: true,
      givebackPct: b?.giveback_pct,
      stopPrice: b?.stop_price ?? null,
    };
  }
  return { ok: false };
}

// Typed result of setting/removing a per-position profit target (POST /api/positions/set-target).
// Same non-throwing contract as its siblings:
//   ok       — 202 SET or CLEARED (`cleared` says which), or 200 NOT_SET (a remove that found no
//              target — the end state the operator asked for).
//   rejected — 422: the workflow REFUSED and nothing changed. `reason` is the workflow's own
//              (already_above_target / subscription_failed / position_drained).
//   disabled — 404 {"error":"set_target_disabled"}: the BFF flag is off.
export type SetTargetResult = {
  ok: boolean;
  cleared?: boolean;
  disabled?: boolean;
  rejected?: boolean;
  reason?: string;
};

// Drive PositionWorkflow.set_target: sell the WHOLE position when the bid reaches
// entry * (1 + targetPct). `targetPct` is a fraction in (0, 10]; null REMOVES the target.
export async function setPositionTarget(
  workflowId: string,
  targetPct: number | null,
  operatorId?: string,
): Promise<SetTargetResult> {
  const { status, body } = await bffPost(
    "/api/positions/set-target",
    {
      workflow_id: workflowId,
      ...(targetPct != null ? { target_pct: targetPct } : {}),
    },
    operatorId ? { "X-Operator-Id": operatorId } : undefined,
  );
  const b = body as { error?: string; reason?: string; status?: string } | null;
  if (status === 404 && b?.error === "set_target_disabled") {
    return { ok: false, disabled: true };
  }
  if (status === 422) {
    return { ok: false, rejected: true, reason: b?.reason };
  }
  if (status === 202 || status === 200) {
    return { ok: true, cleared: b?.status !== "SET" };
  }
  return { ok: false };
}

// The "peak since entry" candidate anchor for arming a trail (#778), from GET
// /api/positions/arm-anchors — sourced server-side from the #783 trade_context recorder's
// mfe_premium. `stop` is the fire threshold the BFF computed for the REQUESTED giveback.
export type TruePeakAnchor = { peak: number; stop: number };

// Fetch the true-peak anchor candidate for one position. FAIL-SOFT BY DESIGN: any non-200, a null
// true_peak_anchor (recorder dark, table not yet migrated, row absent, unusable mfe), or a thrown
// fetch resolves to null — the caller then renders exactly today's arm UI. The endpoint's
// recent_anchor is deliberately not surfaced: "recent" is represented client-side as "the workflow
// resolves it" (peak omitted from the arm), the same contract as before.
export async function fetchArmAnchors(
  workflowId: string,
  givebackPct: number,
): Promise<TruePeakAnchor | null> {
  try {
    const { status, body } = await bffGetRaw(
      `/api/positions/arm-anchors?workflow_id=${encodeURIComponent(workflowId)}&giveback_pct=${givebackPct}`,
    );
    if (status !== 200) return null;
    const b = body as {
      true_peak_anchor?: { peak?: number; stop?: number } | null;
    } | null;
    const a = b?.true_peak_anchor;
    if (a == null || a.peak == null || a.stop == null) return null;
    if (!Number.isFinite(a.peak) || a.peak <= 0) return null;
    return { peak: a.peak, stop: a.stop };
  } catch {
    // An anchor preview must never break the arm flow — degrade to recent-only.
    return null;
  }
}

// Typed result of a per-position partial close / "Trim" (POST /api/positions/partial-close). Same
// shape and non-throwing contract as forcePositionExit — the /live button needs to SHOW the outcome:
//   ok            — 202 ACCEPTED (trim placed) or 200 (benign no-op on an already-drained position).
//   disabled      — 404 {"error":"partial_close_disabled"}: the BFF dark flag is off (unreachable
//                   when the paired UI flag gates the button, but handled defensively).
//   alreadyClosed — 409 {"error":"position_already_closed"}: the workflow terminated between render
//                   and click.
export type TrimPositionResult = {
  ok: boolean;
  disabled?: boolean;
  alreadyClosed?: boolean;
};

// Drive PositionWorkflow.partial_close via the dark-gated BFF endpoint: sell `fraction` of the
// position's REMAINING qty at market and leave the rest running. `fraction` must be in (0,1)
// exclusive — the BFF and the workflow validator both reject 1.0, since a full close is
// forcePositionExit's job. `operatorId` is threaded as X-Operator-Id for audit attribution only.
export async function trimPosition(
  workflowId: string,
  fraction: number,
  reason: string,
  operatorId?: string,
): Promise<TrimPositionResult> {
  const { status, body } = await bffPost(
    "/api/positions/partial-close",
    { workflow_id: workflowId, reason, fraction },
    operatorId ? { "X-Operator-Id": operatorId } : undefined,
  );
  const err = (body as { error?: string } | null)?.error;
  if (status === 404 && err === "partial_close_disabled") {
    return { ok: false, disabled: true };
  }
  if (status === 409 && err === "position_already_closed") {
    return { ok: false, alreadyClosed: true };
  }
  // 202 ⟺ ACCEPTED (a sell is queued); 200 ⟺ NOOP_ALREADY_CLOSED (the position drained before the
  // Update landed — nothing was enqueued). Branch on the STATUS, not "any 2xx": collapsing them
  // would paint a green "Trim placed" over a trim that sold nothing, and the operator would
  // reasonably click again.
  if (status === 202) {
    return { ok: true };
  }
  if (status === 200) {
    return { ok: false, alreadyClosed: true };
  }
  return { ok: false };
}

// PLAN-2026-08-10-live-manual-bto ------------------------------------------------------------
// The /live manual-entry panel's three calls. All follow trimPosition's contract: never throw on
// an expected non-2xx, return a typed result the UI can branch on, because every one of these
// statuses is something the operator needs to SEE (a silent failure on a real-money entry is the
// failure mode this whole feature has to avoid).

// Parsed contract + live NBBO for the confirm step. `ask` is what anchors the marketable limit,
// so it is non-null by construction — the BFF 503s rather than returning a quote without one.
export interface OptionQuote {
  occ: string;
  underlying: string;
  expiry: string;
  strike: number;
  right: "C" | "P";
  bid: number | null;
  mid: number | null;
  ask: number;
  quoted_at: string;
}

export type OptionQuoteResult =
  | { ok: true; quote: OptionQuote }
  | { ok: false; kind: "invalid-occ"; detail: string }
  | { ok: false; kind: "unavailable" | "disabled" | "error" };

export async function getOptionQuote(occ: string): Promise<OptionQuoteResult> {
  const { status, body } = await bffGetRaw(
    `/api/entries/quote?occ=${encodeURIComponent(occ)}`,
  );
  const err = (body as { error?: string; detail?: string } | null) ?? {};
  if (status === 200) {
    return { ok: true, quote: body as OptionQuote };
  }
  if (status === 400 && err.error === "invalid_occ") {
    return { ok: false, kind: "invalid-occ", detail: err.detail ?? "not a valid contract" };
  }
  if (status === 503) {
    return { ok: false, kind: "unavailable" };
  }
  if (status === 404) {
    return { ok: false, kind: "disabled" };
  }
  return { ok: false, kind: "error" };
}

// The /live chain picker's two reads. Display-only: a picked row still goes through
// getOptionQuote before the confirm step, so nothing here prices an order. `spot` is null when
// the underlying's last trade is unavailable; every market field on a row may be null (a listed
// strike with no quote).
export interface OptionChainRow {
  occ: string;
  strike: number;
  bid: number | null;
  mid: number | null;
  ask: number | null;
  iv: number | null;
  delta: number | null;
  volume: number | null;
}

export type { WatchlistIdea };

export type ChainReadFailure = { ok: false; kind: "invalid" | "unavailable" | "disabled" | "error" };

export type ChainExpirationsResult =
  | { ok: true; underlying: string; spot: number | null; expirations: string[] }
  | ChainReadFailure;

export type OptionChainResult =
  | { ok: true; spot: number | null; contracts: OptionChainRow[] }
  | ChainReadFailure;

function chainFailure(status: number): ChainReadFailure {
  if (status === 400) return { ok: false, kind: "invalid" };
  if (status === 503) return { ok: false, kind: "unavailable" };
  if (status === 404) return { ok: false, kind: "disabled" };
  return { ok: false, kind: "error" };
}

export async function getChainExpirations(underlying: string): Promise<ChainExpirationsResult> {
  const { status, body } = await bffGetRaw(
    `/api/entries/chain/expirations?underlying=${encodeURIComponent(underlying)}`,
  );
  if (status !== 200) return chainFailure(status);
  const b = body as { underlying: string; spot: number | null; expirations: string[] };
  return { ok: true, underlying: b.underlying, spot: b.spot, expirations: b.expirations };
}

export async function getOptionChain(
  underlying: string,
  expiration: string,
  right: "C" | "P",
): Promise<OptionChainResult> {
  const q = new URLSearchParams({ underlying, expiration, right });
  const { status, body } = await bffGetRaw(`/api/entries/chain?${q}`);
  if (status !== 200) return chainFailure(status);
  const b = body as { spot: number | null; contracts: OptionChainRow[] };
  return { ok: true, spot: b.spot, contracts: b.contracts };
}

// Today's shared watchlist for the chain picker. `posted:false` = no list today (a real answer);
// a read failure is `unavailable`, never an empty list that would look like "no ideas".
export type WatchlistTodayResult =
  | {
      ok: true;
      etDate: string;
      posted: boolean;
      ideas: WatchlistIdea[];
      // Only when nothing is posted today: the most recent earlier list, for display. Kept out of
      // `ideas`, which the entry picker reads as today's.
      previous: { etDate: string; ideas: WatchlistPastIdea[] } | null;
      // The replicated list (today's, else the most recent earlier one); null when there is none or
      // the BFF could not read it. Also kept out of `ideas`.
      replicated: WatchlistReplica | null;
      // The list this account's engine armed today, whose live ideas carry `outcome`; null from a
      // BFF that predates it.
      engineList: EngineList | null;
    }
  | ChainReadFailure;

export async function getWatchlistToday(): Promise<WatchlistTodayResult> {
  const { status, body } = await bffGetRaw("/api/entries/watchlist");
  if (status !== 200) return chainFailure(status);
  const b = body as {
    et_date: string;
    posted: boolean;
    ideas: WatchlistIdea[];
    previous_et_date?: string;
    previous_ideas?: WatchlistPastIdea[];
    replicated_et_date?: string;
    // Live status (WatchlistIdea) when it is today's list, static rows otherwise.
    replicated_ideas?: WatchlistIdea[];
    engine_list?: EngineList | null;
  };
  return {
    ok: true,
    etDate: b.et_date,
    posted: b.posted,
    ideas: b.ideas,
    previous:
      b.previous_et_date && b.previous_ideas
        ? { etDate: b.previous_et_date, ideas: b.previous_ideas }
        : null,
    replicated:
      b.replicated_et_date && b.replicated_ideas
        ? b.replicated_et_date === b.et_date
          ? { etDate: b.replicated_et_date, today: true, ideas: b.replicated_ideas }
          : { etDate: b.replicated_et_date, today: false, ideas: b.replicated_ideas }
        : null,
    engineList: b.engine_list ?? null,
  };
}

// Outcome of a submit. `quote-moved` carries both prices so the operator can see WHY it refused
// rather than being told to try again with no explanation.
export type ManualEntryResult =
  | { ok: true; signalId: string; anchorAsk: number | null }
  | { ok: false; kind: "quote-moved"; confirmedAsk: number; currentAsk: number }
  | {
      ok: false;
      kind:
        | "quote-stale"
        | "quote-unavailable"
        | "duplicate"
        | "unknown-strategy"
        | "invalid-occ"
        | "disabled"
        | "error";
    };

export async function submitManualEntry(
  occ: string,
  strategyId: string,
  qty: number,
  quotedAsk: number,
  quotedAt: string,
  idempotencyKey: string,
  operatorId?: string,
): Promise<ManualEntryResult> {
  const { status, body } = await bffPost(
    "/api/entries/manual",
    {
      occ,
      strategy_id: strategyId,
      qty,
      quoted_ask: quotedAsk,
      quoted_at: quotedAt,
      idempotency_key: idempotencyKey,
    },
    operatorId ? { "X-Operator-Id": operatorId } : undefined,
  );
  const b = (body as Record<string, unknown> | null) ?? {};
  const err = b.error as string | undefined;
  if (status === 202) {
    return {
      ok: true,
      signalId: String(b.signal_id ?? ""),
      anchorAsk: b.anchor_ask == null ? null : Number(b.anchor_ask),
    };
  }
  if (status === 409 && err === "quote_moved") {
    return {
      ok: false,
      kind: "quote-moved",
      confirmedAsk: Number(b.confirmed_ask),
      currentAsk: Number(b.current_ask),
    };
  }
  if (status === 409 && err === "quote_stale") return { ok: false, kind: "quote-stale" };
  if (status === 409 && err === "duplicate_submission") return { ok: false, kind: "duplicate" };
  if (status === 403 && err === "unknown_strategy") {
    return { ok: false, kind: "unknown-strategy" };
  }
  if (status === 400 && err === "invalid_occ") return { ok: false, kind: "invalid-occ" };
  if (status === 503) return { ok: false, kind: "quote-unavailable" };
  if (status === 404) return { ok: false, kind: "disabled" };
  return { ok: false, kind: "error" };
}

// Mirrors the CopytradeEntryStatus contract DTO. PENDING is transient (the gates are still
// running); everything else is terminal for the entry.
export interface EntryStatus {
  state: "PENDING" | "REJECTED" | "SUBMITTED" | "FILLED" | "EXPIRED" | "ABORTED" | "FAILED";
  reason_code: string | null;
  reason_detail: string | null;
  option_symbol: string | null;
  contracts: number | null;
  broker_order_id: string | null;
  filled_qty: number | null;
  avg_fill_price: string | number | null;
}

export async function getEntryStatus(
  signalId: string,
  strategyId: string,
): Promise<EntryStatus | null> {
  const { status, body } = await bffGetRaw(
    `/api/entries/${encodeURIComponent(signalId)}/status?strategy_id=${encodeURIComponent(strategyId)}`,
  );
  return status === 200 ? (body as EntryStatus) : null;
}

/**
 * An entry signal — received (whether or not it passed the risk gates) or accepted (the system
 * resolved a contract and decided to buy it, whether or not the entry ever filled). Backs the /live
 * manual-entry contract picker.
 */
export interface Signal {
  occurred_at: string;
  strategy_id: string;
  subject: string | null;
}

/** A numeric field off an accepted signal's subject (ref_premium, contracts), or null. */
export function signalNumber(s: Signal, field: string): number | null {
  return finite(parseSubject(s.subject)[field]);
}

/**
 * The contract a signal names, or null. A SignalAccepted subject carries the resolved
 * `option_symbol`; a SignalReceived one (e.g. a BTO rejected on MAX_POSITIONS before resolution)
 * carries only ticker/expiry/strike/right, so the OCC is derived from those.
 */
export function signalOcc(s: Signal): string | null {
  const subj = parseSubject(s.subject);
  const occ = subj.option_symbol;
  if (typeof occ === "string" && occ.trim()) {
    return occ;
  }
  return occFromParts(subj.ticker, subj.expiry, subj.strike, subj.right);
}

// UI-P2-b: non-secret broker-credential status surfaced by the BFF. Contains NO secret material —
// broker_account_id is a non-secret brokerage account identifier; the api_key_id / api_secret_key
// are NEVER returned by the status endpoint.
export interface BrokerCredentialStatus {
  provider: string;
  configured: boolean;
  version: number;
  broker_account_id: string | null;
  updated_at: string | null;
  updated_by: string | null;
}

// UI-P3-a: a tenant's editable strategy config(s) + version (for the future write path's optimistic
// CAS) + field-class metadata. No secret material (broker keys live in a separate table). The
// `config` is the raw strategy-config object; `field_classes` lists the non-SAFE fields so the UI
// can render IDENTITY/DANGEROUS read-only and EXPOSURE tighten-only — any field not listed is SAFE.
export interface StrategyConfigItem {
  strategy_id: string;
  version: number;
  config: Record<string, unknown>;
}
export interface StrategyConfigResponse {
  tenant_id: string;
  count: number;
  field_classes: { IDENTITY: string[]; DANGEROUS: string[]; EXPOSURE: string[] };
  items: StrategyConfigItem[];
}
export const getStrategyConfig = () =>
  bffGet<StrategyConfigResponse>("/api/strategy-config");

// UI-P2: the tenant's ACCOUNT-level daily-loss cap (tenant-wide, realized + open P&L) — distinct
// from the per-strategy `daily_loss_threshold`. Two mutually-independent knobs, either or both may
// be null (unset): `account_daily_loss_threshold` is absolute USD; `account_daily_loss_pct` is a
// FRACTION of start-of-day equity (0.40 == 40%). `version` backs the future write path's CAS.
// `field_classes` marks both fields EXPOSURE (tighten-only) for the read-only badge.
export interface TenantConfig {
  account_daily_loss_threshold: number | null;
  account_daily_loss_pct: number | null;
  version: number | null;
  field_classes: { EXPOSURE: string[] };
}
export const getTenantConfig = () => bffGet<TenantConfig>("/api/tenant-config");

// Live proximity (/live view). last_tick_age_ms is -1 before the first tick; status is "ok" when
// the market-data actuator answered, "unknown" when it was unreachable (the tables still render).
export interface FeedState {
  connected: boolean;
  lastTickAgeMs: number;
}
export interface FeedLiveness {
  status: string;
  equity?: FeedState;
  option?: FeedState;
}
export interface WatchlistProximity {
  workflow_id: string;
  strategy_id: string;
  ticker: string;
  direction: string;
  trigger_level: string | number | null;
  band_low: string | number | null;
  band_high: string | number | null;
  last_price: string | number | null;
  state: string;
  distance_to_trigger_pct: number | null;
  option_symbol: string | null;
  option_premium: string | number | null;
}
export interface PositionProximity {
  workflow_id: string;
  strategy_id: string;
  contract_symbol: string;
  underlying: string | null;
  underlying_price: string | number | null;
  entry_premium: string | number | null;
  stop_level: string | number | null;
  target_level: string | number | null;
  last_bid: string | number | null;
  peak_premium: string | number | null;
  trailing_armed: boolean;
  distance_to_stop_pct: number | null;
  distance_to_target_pct: number | null;
}
export interface ProximityResponse {
  tenant_id: string;
  liveness: FeedLiveness;
  watchlist: WatchlistProximity[];
  positions: PositionProximity[];
}
export const getProximity = () => bffGet<ProximityResponse>("/api/proximity");

// PLAN-2026-10-01-live-realtime-holdings: the /live 1s marks poll and 5s connection strip.
// Both are cache-only reads on the BFF side (no broker call), polled through app/api/live-marks and
// app/api/live-connection. Short timeouts: a slow answer is a stale answer for a 1s poll.
//
// `occ` is the row's contract_symbol exactly as /api/portfolio carries it. Every price is null when
// unknown; `warming` = first sight before the first poll landed; `capped` = over the 25-OCC display
// cap, prices null. None of those may be rendered as live — see lib/liveMarks.ts.
// The shapes (LiveMark, LiveMarksResponse, LivePart, LiveConnection) live in lib/types.ts, which
// client components and the public demo can import without pulling in this server-only module.
export const getLiveMarks = () => bffGet<LiveMarksResponse>("/api/live/marks", 3_000);
// The BFF runs each part with its own <=2s timeout, concurrently; leave headroom above that.
export const getLiveConnection = () =>
  bffGet<LiveConnection>("/api/live/connection", 4_000);

// Per-position trailing-stop liveness (#717) for the /live badge's pulse + feed dot.
//
// `feed_status` has THREE states and the third is load-bearing:
//   live     — market-data holds a subscription and polled it within the last 10s
//   orphaned — market-data answered and has no live/fresh subscription for this contract
//   unknown  — market-data could not be reached, so we cannot say either way
// Never collapse `unknown` into `orphaned`. An operator's response to a red badge is to re-arm a
// stop on a real-money position; a monitoring hop failing must not trigger that.
//
// `ticks_received` is the PULSE driver — the client blinks when it INCREMENTS between polls. Its
// absolute value carries little meaning: the 1% emit band means an armed trail sees ~50 ticks a
// DAY, which is exactly why the steady dot reads `feed_status` (a 2/sec POLL clock) instead.
export interface TrailLivenessPosition {
  workflow_id: string;
  contract_symbol: string;
  trailing_armed: boolean;
  trail_giveback_pct: number | null;
  trail_stop_price: number | null;
  ticks_received: number;
  last_tick_observed_at: string | null;
  feed_status: "live" | "orphaned" | "unknown";
}
export interface TrailLivenessResponse {
  tenant_id: string;
  market_data_reachable: boolean;
  positions: TrailLivenessPosition[];
}
export const getTrailLiveness = () =>
  bffGet<TrailLivenessResponse>("/api/trail-liveness");

// Per-position floor-breach state (#779) for the /live red "FLOOR BREACH -NN%" badge.
//
// `floor_status` has THREE states and the third is load-bearing (same rule as trail-liveness):
//   breach  — the live BID sits at/below entry x (1 - floor_breach_alert_pct); default -50%
//   ok      — the bid sits above the line
//   unknown — the quote could not be read, so we cannot say either way (renders "FLOOR ?")
// Never collapse `unknown` into `ok`: a monitoring failure must not read as an all-clear.
// ALERT-ONLY: this endpoint renders state; it never places, modifies, or cancels anything.
export interface FloorBreachPosition {
  workflow_id: string;
  contract_symbol: string;
  floor_status: "breach" | "ok" | "unknown";
  loss_pct: number | null;
  entry_premium: number | null;
  current_bid: number | null;
  floor_line: number | null;
}
export interface FloorBreachResponse {
  tenant_id: string;
  positions: FloorBreachPosition[];
}
export const getFloorBreach = () =>
  bffGet<FloorBreachResponse>("/api/floor-breach");

// Account portfolio history (/live equity chart). Parallel arrays indexed by `timestamps` (epoch
// seconds): `equity` is the chart line, `profit_loss`/`profit_loss_pct` the range-aware headline,
// `base_value` the dashed baseline / range start. Account-level / shared scope (same caveat as
// account_equity_scope) — `account_scope` carries the label. Empty arrays = unavailable; the chart
// degrades, never crashes.
// PortfolioHistory lives in lib/types.ts (see the re-export at the end of this file).
export const getPortfolioHistory = (range: string) =>
  bffGet<PortfolioHistory>(`/api/portfolio-history?range=${range}`);

export const getTrades = (limit = 100) =>
  bffGet<Envelope<Trade>>(`/api/trades?limit=${limit}`);
export const getSignals = (limit = 50) =>
  bffGet<Envelope<Signal>>(`/api/signals?limit=${limit}`);
export const getOrders = (limit = 100) =>
  bffGet<Envelope<Order>>(`/api/orders?limit=${limit}`);
export const getPortfolio = () => bffGet<Portfolio>("/api/portfolio");
export const getBrokerCredentialStatus = () =>
  bffGet<Envelope<BrokerCredentialStatus>>("/api/broker-credentials/status");

// --- /options-chat Discord mirror (PLAN-2026-08-12) -------------------------------------------
//
// DELIBERATELY TENANT-INDEPENDENT: the BFF returns identical bytes for every tenant, because the
// mirror is one shared room rather than per-tenant trading data. bffGet still injects X-Tenant-Id
// and still throws without a session — the header is the authentication assertion, not a scope.
//
// Snowflake ids are STRINGS on the wire. They exceed 2^53, so typing them as `number` here would
// silently corrupt every id the moment JSON.parse ran.

export interface OptionsChatAttachment {
  id: string;
  kind: string;
  filename: string | null;
  content_type: string | null;
  width: number | null;
  height: number | null;
  /** pending | ok | failed | skipped_too_large — bytes exist only once this is "ok" (Phase 4). */
  fetch_state: string;
}

export interface OptionsChatEmbed {
  title: string | null;
  description: string | null;
  url: string | null;
  author: string | null;
  footer: string | null;
  thumbnail_url: string | null;
}

export interface OptionsChatMessage {
  message_id: string;
  author_name: string;
  /**
   * Discord role colour as `#rrggbb`, or null when the author has none. Validated at ingest.
   *
   * OPTIONAL, not merely nullable: during a rolling deploy — or against a BFF that predates the
   * column — the key is ABSENT rather than null, which a non-optional type claims is impossible.
   */
  author_color?: string | null;
  author_avatar_url: string | null;
  posted_at: string | null;
  /** PLAIN TEXT — never HTML. Render it through DiscordMarkdown, never as markup. */
  content: string;
  reply_to_id: string | null;
  edited: boolean;
  deleted: boolean;
  attachments: OptionsChatAttachment[];
  embeds: OptionsChatEmbed[];
}

/** One mirrored channel, as the page's tab. Labels come from BFF config, not the page. */
export interface OptionsChatChannel {
  id: string;
  label: string;
}

export interface OptionsChatPage {
  channel_id: string;
  /** Optional: absent when talking to a BFF that predates multi-channel. */
  channels?: OptionsChatChannel[];
  count: number;
  items: OptionsChatMessage[];
}

/**
 * Fetch a page, distinguishing "the feature is switched off" from "the read failed".
 *
 * Uses the non-throwing bffGetRaw because a 404 here is an EXPECTED state, not an outage: the BFF
 * gates both options-chat routes on a two-name @ConditionalOnProperty, so until an operator sets
 * OPTIONS_CHAT_ENABLED the controller bean does not exist and there is no route at all. Collapsing
 * that into a generic failure is what made the page report "Unable to reach the mirror" when in
 * fact the mirror was fine and the feature simply was not enabled yet.
 */
export const getOptionsChatMessages = async (
  opts: { before?: string; limit?: number; channel?: string } = {},
): Promise<{ page: OptionsChatPage | null; disabled: boolean }> => {
  const params = new URLSearchParams();
  if (opts.channel) params.set("channel", opts.channel);
  if (opts.before) params.set("before", opts.before);
  if (opts.limit) params.set("limit", String(opts.limit));
  const qs = params.toString();
  const { status, body } = await bffGetRaw(
    `/api/options-chat/messages${qs ? `?${qs}` : ""}`,
  );
  if (status === 404) {
    return { page: null, disabled: true };
  }
  if (status < 200 || status >= 300) {
    throw new Error(`BFF options-chat -> ${status}`);
  }
  return { page: body as OptionsChatPage, disabled: false };
};

/**
 * Raw upstream response for one mirrored attachment's bytes.
 *
 * Returns the {@link Response} rather than parsed data because the caller streams the body straight
 * through — buffering an image in the route handler would double its memory for no reason.
 *
 * Deliberately built on the shared {@link BFF_URL}/{@link BFF_TOKEN} rather than re-reading the env
 * in the route handler: a second copy drifts, and the copy this replaced had a WEAKER fallback
 * (defaulting the shared token to a well-known dev value instead of failing loudly like the
 * module-level check above).
 */
export const fetchOptionsChatMedia = async (attachmentId: string): Promise<Response> => {
  const session = await auth();
  const tenantId = session?.tenantId;
  if (!tenantId) {
    throw new NotAuthenticatedError("no tenant in session");
  }
  return fetch(`${BFF_URL}/api/options-chat/media/${attachmentId}`, {
    headers: { Authorization: `Bearer ${BFF_TOKEN}`, "X-Tenant-Id": tenantId },
    cache: "no-store",
    signal: AbortSignal.timeout(BFF_TIMEOUT_MS),
  });
};

// --- /dark-pool off-exchange prints (PLAN-2026-10-29-darkpool-prints) -------------------------
//
// TENANT-INDEPENDENT shared market data, like /options-chat: X-Tenant-Id is the authentication
// assertion, not a scope. The wire shapes live in lib/darkpool.ts so the client islands can import
// them without touching this server-only module.

export type DarkpoolRead<T> =
  | { kind: "ok"; body: T }
  /** BFF 404: no /api/darkpool route — DARKPOOL_ENABLED is off, or the image predates it. */
  | { kind: "disabled" }
  /** BFF 400: a malformed symbol/date/min_notional reached it. */
  | { kind: "invalid" };

async function darkpoolGet<T>(path: string, qs: string): Promise<DarkpoolRead<T>> {
  const { status, body } = await bffGetRaw(`/api/darkpool/${path}${qs ? `?${qs}` : ""}`);
  if (status === 404) return { kind: "disabled" };
  if (status === 400) return { kind: "invalid" };
  if (status < 200 || status >= 300) {
    throw new Error(`BFF darkpool/${path} -> ${status}`);
  }
  return { kind: "ok", body: body as T };
}

export const getDarkpoolPrints = (qs: string) => darkpoolGet<DarkpoolPrintsPage>("prints", qs);
export const getDarkpoolSummary = (qs: string) => darkpoolGet<DarkpoolSummary>("summary", qs);

// --- /api/mcp/grants — Connected AI apps (PLAN-2026-11-13-mcp-remote-oauth, PR 4) -----------
//
// Identity comes from the verified session, never from the browser. The dashboard server injects
// X-Identity-Provider and X-Identity-Subject from session.identity, which is stamped in the jwt
// callback at sign-in time. Dark by default: the BFF routes 404 until the flags are enabled.

export interface McpGrant {
  id: string;
  client_name: string | null;
  client_id: string;
  tenants: string[];
  created_at: string;
  last_used_at: string | null;
  revoked_at: string | null;
}

/**
 * Lists the caller's own connected AI app grants from the BFF.
 * Returns null when the BFF is disabled (404) or the session has no identity.
 */
export async function getConnectedApps(): Promise<McpGrant[] | null> {
  const session = await auth();
  const identity = session?.identity;
  if (!identity) return null;
  const { status, body } = await fetch(`${BFF_URL}/api/mcp/grants`, {
    headers: {
      Authorization: `Bearer ${BFF_TOKEN}`,
      "X-Identity-Provider": identity.provider,
      "X-Identity-Subject": identity.subject,
    },
    cache: "no-store",
    signal: AbortSignal.timeout(BFF_TIMEOUT_MS),
  }).then(async (r) => ({ status: r.status, body: await r.json().catch(() => null) }));
  if (status === 404) return null; // feature disabled
  if (status < 200 || status >= 300) {
    throw new Error(`BFF /api/mcp/grants -> ${status}`);
  }
  return (body as { grants: McpGrant[] }).grants;
}

/**
 * Revokes a connected AI app grant by id.
 * Returns "ok" on 204, "not_found" on 404, "disabled" on 404 from the feature flag.
 */
export async function revokeConnectedApp(
  id: string,
): Promise<"ok" | "not_found" | "disabled"> {
  const session = await auth();
  const identity = session?.identity;
  if (!identity) return "not_found";
  const res = await fetch(`${BFF_URL}/api/mcp/grants/${encodeURIComponent(id)}/revoke`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${BFF_TOKEN}`,
      "X-Identity-Provider": identity.provider,
      "X-Identity-Subject": identity.subject,
    },
    cache: "no-store",
    signal: AbortSignal.timeout(BFF_TIMEOUT_MS),
  });
  if (res.status === 204) return "ok";
  if (res.status === 404) return "not_found";
  throw new Error(`BFF /api/mcp/grants/${id}/revoke -> ${res.status}`);
}

// ---------------------------------------------------------------------------
// Closing Bell Bounce
// ---------------------------------------------------------------------------

import type { BounceResponse } from "@/lib/bounce";

/**
 * Reads the Closing Bell Bounce view for today: decisions, open lots and history.
 * Returns null when the BFF reports no bounce strategies for this tenant (the section
 * is hidden). Throws on network/auth errors (the caller catches and shows "unavailable").
 */
export async function getBounce(): Promise<BounceResponse | null> {
  const data = await bffGet<BounceResponse>("/api/bounce");
  if (!data.strategies || data.strategies.length === 0) {
    return null;
  }
  return data;
}

// Fill helpers live in lib/trades.ts (no server-only imports) so client-rendered views can use
// them; re-exported here so existing imports keep working.
export { tradeFill, tradePnl } from "@/lib/trades";
export type { Trade, TradeFill } from "@/lib/trades";
// The shapes the view components render live in lib/types.ts (no imports at all) so a build that
// only renders views never has to load this server-only module; re-exported for existing imports.
export type {
  AccountKillSwitch,
  LiveConnection,
  LiveMark,
  LiveMarksResponse,
  LivePart,
  LivePartStatus,
  Order,
  Portfolio,
  PortfolioHistory,
  Position,
  UnmanagedPosition,
} from "@/lib/types";
