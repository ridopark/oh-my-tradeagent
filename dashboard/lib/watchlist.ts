// Today's shared watchlist as the /live chain picker uses it. Pure helpers, kept free of React so
// watchlist.test.mjs can run them under `node --test`.

export interface WatchlistIdea {
  ticker: string;
  right: "C" | "P";
  strike: number;
  direction: "ABOVE" | "BELOW";
  level: number;
  /** "crossed": the stock reached the level today; "unknown": its bars could not be read. */
  status: "crossed" | "waiting" | "unknown";
  /** ISO instant of the first regular-session minute that reached the level. */
  crossed_at: string | null;
  last: number | null;
  /** (last - level) / level, in percent, signed. */
  distance_pct: number | null;
  /**
   * What this account's engine did with the idea today; null when it has not acted on it (or it
   * trades the other list, see EngineList). Absent from a BFF that predates it.
   */
  outcome?: LegOutcome | null;
}

/** One exit order's fills: the rule that sold, how many, their average price, the last fill. */
export interface LegExit {
  rule: string | null;
  qty: number;
  price: number | null;
  at: string | null;
}

/** BFF WatchlistLegOutcomes: codes and numbers only, worded by outcomeText. */
export interface LegOutcome {
  state: "rejected" | "skipped" | "cancelled" | "ordered" | "unfilled" | "open" | "closed";
  /** ISO instant the engine acted: the order, the rejection, the skip or the cancel. */
  at: string | null;
  reason: string | null;
  detail: string | null;
  /** The risk gate's code, for reason "risk". */
  reason_code: string | null;
  bid: number | null;
  ask: number | null;
  /** The stock price the leg fired on, for a refused confirm. */
  tick: number | null;
  option_symbol: string | null;
  /** Contracts ordered; once bought, the true entered quantity. */
  qty: number | null;
  limit_price: number | null;
  entry_price: number | null;
  exits: LegExit[];
  /** Result in percent on the contracts sold so far. */
  result_pct: number | null;
}

/**
 * The list this account's engine armed today; only that list's ideas carry outcomes. "none": it
 * armed neither; "unknown": the outcomes could not be read.
 */
export type EngineList = "posted" | "replicated" | "none" | "unknown";

/**
 * The expiry a watchlist idea trades, as the watchlist strategy picks it (ExpirySelector): this
 * week's Friday — today when today is Friday, next Friday from a weekend — moved back to the last
 * LISTED expiration on or before it, which is how a holiday Friday becomes Thursday. Null when
 * nothing listed falls between today and that Friday.
 */
export function ideaExpiration(etDate: string, listed: string[]): string | null {
  const [y, m, d] = etDate.split("-").map(Number);
  const day = new Date(Date.UTC(y, m - 1, d));
  const dow = day.getUTCDay(); // 0 = Sunday … 5 = Friday, 6 = Saturday
  const toFriday = dow === 6 ? 6 : (5 - dow + 7) % 7;
  const friday = new Date(day.getTime() + toFriday * 86_400_000).toISOString().slice(0, 10);
  const candidates = listed.filter((e) => e >= etDate && e <= friday).sort();
  return candidates.length > 0 ? candidates[candidates.length - 1] : null;
}

/** "10:42" in New York time. */
export function etClock(iso: string): string {
  return new Date(iso).toLocaleTimeString("en-US", {
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
    timeZone: "America/New_York",
  });
}

/** The status pill's text: "TRIGGERED 10:42", "0.6% away", or "status unavailable". */
export function ideaStatusText(idea: WatchlistIdea): string {
  if (idea.status === "crossed" && idea.crossed_at) return `TRIGGERED ${etClock(idea.crossed_at)}`;
  if (idea.status === "unknown" || idea.distance_pct === null) return "status unavailable";
  return `${Math.abs(idea.distance_pct).toFixed(1)}% away`;
}

/** An idea from an earlier day's list: the posted contract and level only, no live status. */
export type WatchlistPastIdea = Pick<
  WatchlistIdea,
  "ticker" | "right" | "strike" | "direction" | "level"
>;

/**
 * The replicated watchlist: today's carries live status like today's posted ideas; an earlier one
 * is static rows like a previous posted list.
 */
export type WatchlistReplica =
  | { etDate: string; today: true; ideas: WatchlistIdea[] }
  | { etDate: string; today: false; ideas: WatchlistPastIdea[] };

/** "185C above $181.00". */
export function ideaLabel(idea: WatchlistPastIdea): string {
  return `${idea.strike}${idea.right} ${idea.direction === "ABOVE" ? "above" : "below"} $${idea.level.toFixed(2)}`;
}

// ---------- the engine's outcome, in plain words ----------
// Codes are the orchestrator's: WatchlistTriggerWorkflowImpl.fire() reject reasons, its entry
// filter / veto details, RiskActivitiesImpl rejection reasons, PositionWorkflowImpl exit rules. A
// code missing here shows raw rather than as a guess.

const ENTRY_FILTER = new Map([
  ["option_volume_below_min", "option volume under the minimum"],
  ["option_volume_unavailable", "option volume unavailable"],
  ["not_large_cap", "not a large company"],
  ["stock_volume_below_min", "stock's dollar volume under the minimum"],
  ["stock_volume_unavailable", "stock's dollar volume unavailable"],
]);

const ENTRY_VETO = new Map([
  ["spread_too_wide", "bid/ask spread too wide"],
  ["premium_below_min", "option price under the minimum"],
  ["no_bid", "no bid on the option"],
  ["no_ask", "no ask on the option"],
]);

const EVENT_DAY = new Map([
  ["fomc", "Fed decision"],
  ["cpi", "inflation report"],
  ["jobs", "jobs report"],
]);

const RISK = new Map([
  ["KILL_SWITCH_TRIPPED", "the kill switch is on"],
  ["KILL_SWITCH_COOLING_DOWN", "the kill switch is cooling down"],
  ["KILL_SWITCH_UNAVAILABLE", "kill switch state unavailable"],
  ["MAX_POSITIONS_EXCEEDED", "too many open positions"],
  ["NOTIONAL_CAP_EXCEEDED", "over the account's exposure cap"],
  ["SAME_UNDERLYING_LIMIT", "already holding this stock"],
  ["SECTOR_CONCENTRATION_EXCEEDED", "sector limit reached"],
  ["DAILY_TRADE_COUNT_EXCEEDED", "daily trade limit reached"],
  ["DRAWDOWN_VELOCITY_EXCEEDED", "losing money too fast today"],
  ["PRE_TRADE_CHECK_FAILED", "the broker's pre-trade check failed"],
]);

const SIZING = new Map([
  ["below-min", "position size under the minimum"],
  ["decider-zero", "sized to zero"],
]);

/** Exit rules, worded so they also read after a contract count ("3 sold at the target"). */
const EXIT_RULE = new Map([
  ["stop_loss", "stopped out"],
  ["target", "sold at the target"],
  ["time_stop", "closed by the time stop"],
  ["chandelier_trail", "sold on the trailing stop"],
  ["expiry", "closed before expiry"],
  ["expiry_lead", "closed before expiry"],
  ["force_close", "force-exited"],
  ["operator_target", "sold at your target"],
  ["trim", "trimmed"],
  ["risk_breach", "closed by a risk limit"],
]);

function money(v: number | null): string {
  return v === null ? "—" : `$${v.toFixed(2)}`;
}

function count(v: number | null): string {
  return v === null ? "—" : String(v);
}

/** "+30.8%", "−30.8%" (a true minus), "0.0%". */
function signedPct(v: number): string {
  const s = Math.abs(v).toFixed(1);
  const sign = s === "0.0" ? "" : v < 0 ? "−" : "+";
  return `${sign}${s}%`;
}

/** "label (code)", or the label alone without a code. */
function withCode(label: string, code: string | null): string {
  return code ? `${label} (${code})` : label;
}

function quote(o: LegOutcome): string {
  return o.bid !== null && o.ask !== null ? `${money(o.bid)} / ${money(o.ask)}` : "";
}

function rejectionText(o: LegOutcome): string {
  const d = o.detail;
  switch (o.reason) {
    case "too_close_to_eod":
      return "too close to the end of the day";
    case "event_day":
      if (d === "event_calendar_expired") return "the event calendar is out of date";
      return d && EVENT_DAY.has(d) ? `scheduled event day (${EVENT_DAY.get(d)})` : "scheduled event day";
    case "entry_filter":
      return (d && ENTRY_FILTER.get(d)) || withCode("entry filter", d);
    case "fire_decider":
      return withCode("the fire check said no", d);
    case "capital_unavailable":
      return "account cash unavailable";
    case "no_option_quote":
      return "no quote for the option";
    case "entry_veto": {
      const q = quote(o);
      return `${(d && ENTRY_VETO.get(d)) || withCode("entry check", d)}${q ? ` (${q})` : ""}`;
    }
    case "risk":
      return (o.reason_code && RISK.get(o.reason_code)) || withCode("risk check", o.reason_code);
    case "sizing_skip":
      return (d && SIZING.get(d)) || withCode("sizing", d);
    case "confirm_failed": {
      const seen = [
        o.tick !== null ? `fired on ${money(o.tick)}` : "",
        quote(o) ? `quote ${quote(o)}` : "",
      ].filter(Boolean);
      return `price not confirmed${seen.length ? ` (${seen.join(", ")})` : ""}`;
    }
    case "confirm_unavailable":
      return `no quote to confirm the price${o.tick !== null ? ` (fired on ${money(o.tick)})` : ""}`;
    default:
      return withCode(o.reason ?? "unknown reason", d);
  }
}

function exitWords(e: LegExit): string {
  if (e.rule === "eod") return e.at ? `closed at the ${etClock(e.at)} exit` : "closed at the day's exit";
  return (e.rule && EXIT_RULE.get(e.rule)) || withCode("sold", e.rule);
}

/** "Bought 37 @ $1.59 at 09:42 · stopped out @ $1.10 (−30.8%)", "Open: 25 @ $1.98 since 13:20". */
function boughtText(o: LegOutcome): string {
  const at = o.at ? etClock(o.at) : null;
  const sold = o.exits.reduce((n, e) => n + e.qty, 0);
  const left = o.qty === null ? null : o.qty - sold;
  const open = o.state === "open" && left !== 0;
  const lot = `${sold > 0 && open ? `${count(left)} of ` : ""}${count(o.qty)} @ ${money(o.entry_price)}`;
  const head = open ? `Open: ${lot}${at ? ` since ${at}` : ""}` : `Bought ${lot}${at ? ` at ${at}` : ""}`;
  if (o.exits.length === 0) return o.state === "closed" ? `${head} · closed` : head;
  // A partial exit says how many it sold; a single exit of the whole lot does not need to.
  const exits = o.exits.map(
    (e) => `${e.qty !== o.qty ? `${e.qty} ` : ""}${exitWords(e)} @ ${money(e.price)}`,
  );
  const result =
    o.result_pct === null
      ? ""
      : ` (${signedPct(o.result_pct)}${o.exits.length > 1 ? (open ? " so far" : " overall") : ""})`;
  return `${head} · ${exits.join(" · ")}${result}`;
}

/** The engine's outcome as one short line, in New York times like the status pill. */
export function outcomeText(o: LegOutcome): string {
  const at = o.at ? etClock(o.at) : null;
  switch (o.state) {
    case "open":
    case "closed":
      return boughtText(o);
    case "ordered":
      return `Ordered ${count(o.qty)} @ ${money(o.limit_price)}${at ? ` at ${at}` : ""} · waiting for the fill`;
    case "unfilled":
      return `Not bought: the order for ${count(o.qty)} @ ${money(o.limit_price)} did not fill`;
    case "rejected":
      return `Not bought: ${rejectionText(o)}`;
    case "skipped":
      return "Skipped: gapped past the level";
    case "cancelled":
      if (o.reason === "eod") return `Not bought: did not fire before ${at ?? "the close"}`;
      return `Not bought: watch cancelled${at ? ` at ${at}` : ""}`;
    default:
      return `Engine: ${String(o.state)}`;
  }
}

/** loss / gain colour a closed trade; live = still working (open, or an order resting). */
export function outcomeTone(o: LegOutcome): "gain" | "loss" | "live" | "muted" {
  if (o.state === "open" || o.state === "ordered") return "live";
  if (o.state === "closed" && o.result_pct !== null) return o.result_pct < 0 ? "loss" : "gain";
  return "muted";
}

/**
 * The line a live list shows above its rows when they carry no engine outcome because of the
 * engine, not the idea: it trades the other list, no list, or its outcomes could not be read. Null
 * when the list's own rows say it (the engine trades this list), or the BFF predates the field.
 */
export function engineNote(
  engine: EngineList | null,
  list: "posted" | "replicated",
): string | null {
  if (engine === "unknown") return "What the engine did today is unavailable right now.";
  if (engine === "none") return "This account's engine is not trading a watchlist today.";
  if (engine === "replicated" && list === "posted")
    return "This account's engine trades the replicated watchlist today, so these ideas show no engine outcome.";
  if (engine === "posted" && list === "replicated")
    return "This account's engine trades the TTT watchlist today, so these ideas show no engine outcome.";
  return null;
}
