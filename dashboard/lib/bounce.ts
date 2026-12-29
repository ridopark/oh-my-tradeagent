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
  pick_reason: string | null;
  rule_signal: "C" | "P" | null;
  ratio: number | null;
  target_premium: number | null;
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
const ET = "America/New_York";

/**
 * Formats an ISO instant as "H:MM AM CT" in the America/Chicago zone.
 * Example: "2026-12-24T14:45:00Z" → "8:45 AM CT"
 */
export function ctClock(iso: string): string {
  const d = new Date(iso);
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: CT,
    hour: "numeric",
    minute: "2-digit",
    hour12: true,
  }).formatToParts(d);
  const hour = parts.find((p) => p.type === "hour")?.value ?? "?";
  const minute = parts.find((p) => p.type === "minute")?.value ?? "??";
  const dayPeriod = parts.find((p) => p.type === "dayPeriod")?.value ?? "";
  return `${hour}:${minute} ${dayPeriod} CT`;
}

/**
 * Formats an ISO instant as "Mon D H:MM AM CT" in the America/Chicago zone.
 * Example: "2026-12-24T14:45:00Z" → "Dec 24 8:45 AM CT"
 */
export function ctDateTime(iso: string): string {
  const d = new Date(iso);
  const parts = new Intl.DateTimeFormat("en-US", {
    timeZone: CT,
    month: "short",
    day: "numeric",
    hour: "numeric",
    minute: "2-digit",
    hour12: true,
  }).formatToParts(d);
  const month = parts.find((p) => p.type === "month")?.value ?? "?";
  const day = parts.find((p) => p.type === "day")?.value ?? "?";
  const hour = parts.find((p) => p.type === "hour")?.value ?? "?";
  const minute = parts.find((p) => p.type === "minute")?.value ?? "??";
  const dayPeriod = parts.find((p) => p.type === "dayPeriod")?.value ?? "";
  return `${month} ${day} ${hour}:${minute} ${dayPeriod} CT`;
}

/**
 * Formats an ISO date string "YYYY-MM-DD" as "Mon D".
 * Example: "2026-12-28" → "Dec 28"
 */
export function fmtDate(etDate: string): string {
  // Parse as midnight UTC so the month/day are taken from the literal date.
  const d = new Date(etDate + "T00:00:00Z");
  return new Intl.DateTimeFormat("en-US", {
    timeZone: "UTC",
    month: "short",
    day: "numeric",
  }).format(d);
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
 * Text shown when today's check has not yet run or is in progress.
 * - On a weekday before 14:55 CT: "Today's check runs at 2:55 PM Central."
 * - On a weekday 14:55–15:05 CT: "Today's check is running."
 * - On a weekday at or after 15:05 CT: "No check was recorded today."
 * - On a weekend: null (don't show placeholder text).
 */
export function checkPlaceholderText(now: Date): string | null {
  if (!isWeekdayCt(now)) return null;
  const hhmm = ctHHMM(now);
  if (hhmm < 1455) return "Today's check runs at 2:55 PM Central.";
  if (hhmm < 1505) return "Today's check is running.";
  return "No check was recorded today.";
}

/**
 * Returns the placeholder text for today's check window, comparing against
 * the ET-date `etDate` (from the BFF). Returns null when etDate is not today
 * in ET or when no placeholder text applies.
 */
export function todayPlaceholderText(etDate: string, now: Date): string | null {
  // Compute today in ET to match the BFF's et_date field.
  const etParts = new Intl.DateTimeFormat("en-US", {
    timeZone: ET,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(now);
  const getP = (t: string) => etParts.find((p) => p.type === t)?.value ?? "??";
  const todayEt = `${getP("year")}-${getP("month")}-${getP("day")}`;
  if (etDate !== todayEt) return null;
  return checkPlaceholderText(now);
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
 * Per-fund decision reason (why no trade / why stale / why no contract).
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
    case "late_price":
      return "Price arrived too late.";
    case "activity_failed":
      return "Couldn't read market data.";
    case "vix_above_19":
      return "VIX above 19, no put";
    case "vix_missing":
    case "vix_stale":
      return "VIX unavailable, no put";
    case "earnings_tonight":
      return "Earnings tonight, no trade";
    case "earnings_unknown":
      return "Earnings date not checked — update the list";
    case "earnings_list_unreadable":
      return "Earnings list could not be read";
    case "earnings_calendar_expired":
      return "Earnings list has run out — update the list";
    case "no_ratio":
      return "Couldn't compute the move ratio";
    case "no_expiry":
      return "No weekly expiry found";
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
    case "vix_below_13":
      return "half size: VIX below 13";
    case "vix_missing":
      return "half size: VIX unavailable";
    case "vix_stale":
      return "half size: VIX unavailable";
    default:
      return `half size: ${sizeReason}`;
  }
}

/**
 * Formats a change_pct value (already a percent, e.g. 0.17 means 0.17%) as
 * "up 0.17%" or "down 0.17%". Returns null for null input.
 *
 * Note: change_pct from the BounceDecision emitter is already multiplied by 100
 * (BounceRules.changePct does the multiplication). Do NOT multiply again.
 */
export function changePctText(changePct: number | null): string | null {
  if (changePct == null) return null;
  const direction = changePct >= 0 ? "up" : "down";
  return `${direction} ${Math.abs(changePct).toFixed(2)}%`;
}

/**
 * Entry state code → plain English.
 */
export function entryStateText(state: BounceEntryState): string {
  switch (state.state) {
    case "recording_only":
      return "Recording only, no order.";
    case "skipped":
      return entrySkipText(state);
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

function entrySkipText(state: BounceEntryState): string {
  switch (state.reason) {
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
      return state.reason_code
        ? `Blocked by a risk check: ${state.reason_code}.`
        : "Blocked by a risk check.";
    case "capital_unavailable":
      return "Account equity unavailable.";
    case "capital_source_not_account_equity":
      return "Capital source is not account equity.";
    case "already_started_today":
      return "Entry already started today.";
    case "child_start_failed":
      return "The order step failed to start.";
    case "too_late":
      return "Past the entry window, no order.";
    case "no_chain":
      return "No contract with a two-sided quote.";
    case "stale_quote":
      return "Quote data was stale, no order.";
    case "disabled":
      return "Strategy is disabled.";
    case "bounce_place_orders_not_true":
      return "Recording only, no order.";
    case "activity_failed":
      return "A check failed, so no order was placed.";
    default:
      return state.reason !== null ? `Skipped: ${state.reason}.` : "Skipped.";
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
    case null:
    case "unfilled":
      return "Not filled by 2:59 PM Central, cancelled.";
    default:
      return `Not filled: ${reason}.`;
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
