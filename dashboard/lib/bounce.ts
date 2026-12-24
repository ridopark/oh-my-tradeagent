/**
 * Pure helpers for the Closing Bell Bounce /live section.
 * No imports from Next.js or server-only modules — safe in tests.
 */

// ---------------------------------------------------------------------------
// Types (mirrors BounceController JSON)
// ---------------------------------------------------------------------------

export interface BounceEntryState {
  state: "recording_only" | "skipped" | "ordered" | "filled" | "unfilled" | string;
  reason: string | null;
  reason_code: string | null;
  qty: number | null;
  limit_price: number | null;
  fill_price: number | null;
  scheduled_exit_at: string | null;
  at: string | null;
}

export interface BounceFundRow {
  symbol: string;
  decision: "C" | "P" | null;
  reason: string | null;
  price: number | null;
  prev_close: number | null;
  change_pct: number | null;
  ema10: number | null;
  vix_close: number | null;
  size_multiplier: number | null;
  size_reason: string | null;
  occ: string | null;
  bid: number | null;
  ask: number | null;
  expiry: string | null;
  entry: BounceEntryState;
}

export interface BounceOpenLot {
  workflow_id: string;
  contract_symbol: string;
  qty: number;
  entry_premium: number;
  scheduled_exit_at: string | null;
}

export interface BounceHistoryRow {
  et_date: string;
  symbol: string;
  occ: string;
  ask_entry: number | null;
  bid_next_open: number | null;
  quote_pct: number | null;
  fill_price: number | null;
  sell_price: number | null;
  fill_pct: number | null;
  state: "untraded" | "traded" | string;
}

export interface BounceStrategyEntry {
  strategy_id: string;
  et_date: string;
  status: "ok" | "unknown" | string;
  session_skip_reason: string | null;
  open_status: "ok" | "unknown" | string | null;
  funds: BounceFundRow[];
  open: BounceOpenLot[];
  history: BounceHistoryRow[];
}

export interface BounceResponse {
  tenant_id: string;
  strategies: BounceStrategyEntry[];
}

// ---------------------------------------------------------------------------
// Time helpers (America/Chicago = CT; never use system TZ)
// ---------------------------------------------------------------------------

const CT = "America/Chicago";

/**
 * Formats an ISO instant as "HH:MM CT" in the America/Chicago zone.
 * Example: "2026-12-24T14:45:00Z" → "08:45 CT"
 */
export function ctClock(iso: string): string {
  return (
    new Intl.DateTimeFormat("en-US", {
      timeZone: CT,
      hour: "2-digit",
      minute: "2-digit",
      hour12: false,
    }).format(new Date(iso)) + " CT"
  );
}

/**
 * Formats an ISO instant as "MM-DD HH:MM CT" in the America/Chicago zone.
 * Example: "2026-12-24T14:45:00Z" → "12-24 08:45 CT"
 */
export function ctDateTime(iso: string): string {
  const d = new Date(iso);
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: CT,
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).formatToParts(d);
  const get = (t: string) => parts.find((p) => p.type === t)?.value ?? "??";
  return `${get("month")}-${get("day")} ${get("hour")}:${get("minute")} CT`;
}

/**
 * Returns whether the given Date is a weekday in CT (Mon–Fri).
 */
function isWeekdayCt(now: Date): boolean {
  const dow = new Intl.DateTimeFormat("en-US", {
    timeZone: CT,
    weekday: "short",
  }).format(now);
  return dow !== "Sat" && dow !== "Sun";
}

/**
 * Returns the CT "HHMM" numeric time-of-day for the given Date.
 */
function ctHHMM(now: Date): number {
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: CT,
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).formatToParts(now);
  const h = Number(parts.find((p) => p.type === "hour")?.value ?? 0);
  const m = Number(parts.find((p) => p.type === "minute")?.value ?? 0);
  return h * 100 + m;
}

/**
 * Text shown when today's check has not yet run.
 * - On a weekday before 14:55 CT: "Today's check runs at 2:55 PM Central."
 * - On a weekday at or after 15:05 CT: "No check was recorded today."
 * - On a weekend or if `now` is not provided: null (don't show placeholder text).
 */
export function checkPlaceholderText(now: Date): string | null {
  if (!isWeekdayCt(now)) return null;
  const hhmm = ctHHMM(now);
  if (hhmm < 1455) return "Today's check runs at 2:55 PM Central.";
  if (hhmm >= 1505) return "No check was recorded today.";
  return null; // between 14:55 and 15:05 — check may be in progress
}

// ---------------------------------------------------------------------------
// Code → plain-words mappings
// ---------------------------------------------------------------------------

/**
 * Session-level skip reason code → plain English.
 * Falls back to the raw code for unknown values.
 */
export function sessionSkipText(reason: string | null): string {
  if (reason === null) return "";
  switch (reason) {
    case "fomc":
      return "Fed decision day, no trade.";
    case "cpi":
      return "Inflation report day, no trade.";
    case "jobs":
      return "Jobs report day, no trade.";
    case "half_day":
      return "Early close, no trade.";
    case "market_closed":
      return "Market closed.";
    case "event_calendar_expired":
      return "Event calendar expired — check the data file.";
    case "strategy_disabled":
      return "Strategy is disabled.";
    case "dark_config":
      return "Strategy is in dark mode.";
    case "non_paper_broker_target":
      return "Not a paper broker target.";
    case "late_start":
      return "Session started too late.";
    case "no_calendar":
      return "No trading calendar available.";
    default:
      return reason;
  }
}

/**
 * Per-fund decision code → plain English.
 * `null` means the rules decided no trade today.
 */
export function decisionText(decision: "C" | "P" | null): string {
  switch (decision) {
    case "C":
      return "Buy a call";
    case "P":
      return "Buy a put";
    default:
      return "No trade";
  }
}

/**
 * Per-fund decision reason (why no trade / why stale).
 * Returns null when reason is null (no extra explanation needed).
 */
export function decisionReasonText(reason: string | null): string | null {
  if (reason === null) return null;
  switch (reason) {
    case "stale_price":
      return "Price data was stale.";
    case "stale_closes":
      return "Recent close data was stale.";
    case "no_closes":
      return "No close data available.";
    case "no_calendar":
      return "No trading calendar.";
    case "no_chain":
      return "No contract with a two-sided quote.";
    case "stale_quote":
      return "Quote data was stale.";
    default:
      return reason;
  }
}

/**
 * Size reason code → plain English note (half-size explanations).
 * Returns null when sizeReason is null (full size, no note needed).
 */
export function sizeReasonText(sizeReason: string | null): string | null {
  if (sizeReason === null) return null;
  switch (sizeReason) {
    case "vix_above_22":
      return "half size: VIX above 22";
    case "vix_missing":
      return "half size: VIX unavailable";
    case "vix_stale":
      return "half size: VIX unavailable";
    default:
      return `half size: ${sizeReason}`;
  }
}

/**
 * Entry state code → plain English.
 */
export function entryStateText(state: BounceEntryState): string {
  switch (state.state) {
    case "recording_only":
      return "Recording only, no order.";
    case "skipped":
      return entrySkipText(state.reason);
    case "ordered":
      return "Order placed, waiting for fill.";
    case "filled":
      return "Filled.";
    case "unfilled":
      return entryUnfilledText(state.reason);
    default:
      return state.state;
  }
}

function entrySkipText(reason: string | null): string {
  switch (reason) {
    case "no_exit_time_configured":
      return "Sale time not set, recording only.";
    case "no_exit_time":
      return "Sale time could not be computed.";
    case "non_paper_broker_target":
      return "Not a paper account, no order.";
    case "already_held":
      return "Account already holds this contract.";
    case "already_ordering":
      return "Account is already ordering this contract.";
    case "below_min":
      return "Too small for one contract.";
    case "risk":
      return "Blocked by a risk gate.";
    case "capital_unavailable":
      return "Account equity unavailable.";
    case "capital_source_not_account_equity":
      return "Capital source is not account equity.";
    case "already_started_today":
      return "Entry already started today.";
    case "child_start_failed":
      return "Entry workflow failed to start.";
    case "too_late":
      return "Past the entry window, no order.";
    case "no_chain":
      return "No contract with a two-sided quote.";
    case "stale_quote":
      return "Quote data was stale, no order.";
    default:
      return reason !== null ? `Skipped: ${reason}.` : "Skipped.";
  }
}

function entryUnfilledText(reason: string | null): string {
  switch (reason) {
    case "fill_unknown":
      return "Fill status unknown after cancel.";
    case "rejected":
      return "Order was rejected.";
    case "cancel_rejected_order_live":
      return "Cancel was refused; order still open.";
    default:
      return reason !== null ? `Not filled: ${reason}.` : "Not filled by 2:59 PM, cancelled.";
  }
}

// ---------------------------------------------------------------------------
// Percent formatting
// ---------------------------------------------------------------------------

/**
 * Formats a decimal fraction as a signed percent string to 2 decimal places.
 * Example: 0.0317 → "+3.17%", -0.05 → "-5.00%".
 * Returns "—" for null/undefined.
 */
export function pct(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return "—";
  const signed = value >= 0 ? "+" : "";
  return `${signed}${(value * 100).toFixed(2)}%`;
}

/**
 * Formats a price as a currency string to 2 decimal places.
 */
export function fmtPrice(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return "—";
  return `$${value.toFixed(2)}`;
}
