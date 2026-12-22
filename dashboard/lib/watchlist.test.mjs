// Run: node --experimental-strip-types --test dashboard/lib/watchlist.test.mjs   (Node 22)
// Not part of tsc (tsconfig includes *.ts/*.tsx only) or the Next build (nothing imports it).
import { test } from "node:test";
import assert from "node:assert/strict";
import {
  engineNote,
  ideaExpiration,
  ideaStatusText,
  outcomeText,
  outcomeTone,
} from "./watchlist.ts";

const listed = ["2026-10-16", "2026-10-19", "2026-10-21", "2026-10-23", "2026-11-20"];

test("mid-week picks this Friday, even when Monday/Wednesday expirations are listed", () => {
  assert.equal(ideaExpiration("2026-10-14", listed), "2026-10-16"); // Wednesday
});

test("Friday picks today; the weekend picks next Friday", () => {
  assert.equal(ideaExpiration("2026-10-16", listed), "2026-10-16");
  assert.equal(ideaExpiration("2026-10-17", listed), "2026-10-23"); // Saturday
  assert.equal(ideaExpiration("2026-10-18", listed), "2026-10-23"); // Sunday
});

test("a holiday Friday falls back to the last listed day before it", () => {
  // Good Friday 2026-04-03: Thursday is the listed weekly.
  assert.equal(ideaExpiration("2026-03-31", ["2026-04-02", "2026-04-10"]), "2026-04-02");
});

test("nothing listed this week is null, never a later week", () => {
  assert.equal(ideaExpiration("2026-10-14", ["2026-11-20"]), null);
});

const idea = { status: "waiting", crossed_at: null, distance_pct: -0.64 };

test("status text: triggered time is New York time, distance is unsigned", () => {
  assert.equal(
    ideaStatusText({ ...idea, status: "crossed", crossed_at: "2026-10-15T14:42:00Z" }),
    "TRIGGERED 10:42",
  );
  assert.equal(ideaStatusText(idea), "0.6% away");
  assert.equal(ideaStatusText({ ...idea, status: "unknown" }), "status unavailable");
});

// ---------- engine outcomes (BFF WatchlistLegOutcomes), from staging_paper on 2026-12-21 ----------

const none = {
  at: null,
  reason: null,
  detail: null,
  reason_code: null,
  bid: null,
  ask: null,
  tick: null,
  option_symbol: null,
  qty: null,
  limit_price: null,
  entry_price: null,
  exits: [],
  result_pct: null,
};
const rejected = (reason, more = {}) => ({
  ...none,
  state: "rejected",
  at: "2026-12-21T14:54:01Z",
  reason,
  ...more,
});

test("bought and stopped out: order time, true qty, exit price and result", () => {
  const aapl = {
    ...none,
    state: "closed",
    at: "2026-12-21T14:42:33Z",
    option_symbol: "AAPL  261224C00345000",
    qty: 37,
    limit_price: 1.6,
    entry_price: 1.59,
    exits: [{ rule: "stop_loss", qty: 37, price: 1.1, at: "2026-12-21T14:53:03Z" }],
    result_pct: -30.82,
  };
  assert.equal(outcomeText(aapl), "Bought 37 @ $1.59 at 09:42 · stopped out @ $1.10 (−30.8%)");
  assert.equal(outcomeTone(aapl), "loss");
});

test("closed at the scheduled exit names its time", () => {
  const spy = {
    ...none,
    state: "closed",
    at: "2026-12-21T18:20:34Z",
    qty: 25,
    entry_price: 1.98,
    exits: [{ rule: "eod", qty: 25, price: 1.76, at: "2026-12-21T20:30:01Z" }],
    result_pct: -11.11,
  };
  assert.equal(
    outcomeText(spy),
    "Bought 25 @ $1.98 at 13:20 · closed at the 15:30 exit @ $1.76 (−11.1%)",
  );
});

test("open: what is left, and any partial sale with its own result", () => {
  const open = { ...none, state: "open", at: "2026-12-21T18:20:34Z", qty: 25, entry_price: 1.98 };
  assert.equal(outcomeText(open), "Open: 25 @ $1.98 since 13:20");
  assert.equal(outcomeTone(open), "live");
  const partial = {
    ...open,
    exits: [{ rule: "target", qty: 8, price: 6.93, at: "2026-12-21T19:02:00Z" }],
    result_pct: 250,
  };
  assert.equal(
    outcomeText(partial),
    "Open: 17 of 25 @ $1.98 since 13:20 · 8 sold at the target @ $6.93 (+250.0%)",
  );
  assert.equal(outcomeTone(partial), "live");
});

test("several exits: each with its size, and the overall result", () => {
  const closed = {
    ...none,
    state: "closed",
    at: "2026-12-21T15:00:00Z",
    qty: 10,
    entry_price: 2,
    exits: [
      { rule: "target", qty: 3, price: 7, at: "2026-12-21T16:00:00Z" },
      { rule: "chandelier_trail", qty: 7, price: 1.7571, at: "2026-12-21T19:00:00Z" },
    ],
    result_pct: 66.5,
  };
  assert.equal(
    outcomeText(closed),
    "Bought 10 @ $2.00 at 10:00 · 3 sold at the target @ $7.00 · 7 sold on the trailing stop @ $1.76 (+66.5% overall)",
  );
  assert.equal(outcomeTone(closed), "gain");
});

test("not bought: every reject reason in plain words, with the numbers the audit carries", () => {
  const cases = [
    [rejected("entry_filter", { detail: "option_volume_below_min" }), "option volume under the minimum"],
    [rejected("entry_filter", { detail: "option_volume_unavailable" }), "option volume unavailable"],
    [rejected("entry_filter", { detail: "not_large_cap" }), "not a large company"],
    [rejected("entry_filter", { detail: "stock_volume_below_min" }), "stock's dollar volume under the minimum"],
    [rejected("entry_filter", { detail: "stock_volume_unavailable" }), "stock's dollar volume unavailable"],
    [
      rejected("entry_veto", { detail: "spread_too_wide", bid: 3.05, ask: 3.5 }),
      "bid/ask spread too wide ($3.05 / $3.50)",
    ],
    [
      rejected("entry_veto", { detail: "premium_below_min", bid: 0.12, ask: 0.15 }),
      "option price under the minimum ($0.12 / $0.15)",
    ],
    [rejected("entry_veto", { detail: "no_bid" }), "no bid on the option"],
    [rejected("entry_veto", { detail: "no_ask" }), "no ask on the option"],
    [rejected("event_day"), "scheduled event day"],
    [rejected("event_day", { detail: "fomc" }), "scheduled event day (Fed decision)"],
    [rejected("event_day", { detail: "cpi" }), "scheduled event day (inflation report)"],
    [rejected("event_day", { detail: "jobs" }), "scheduled event day (jobs report)"],
    [rejected("event_day", { detail: "event_calendar_expired" }), "the event calendar is out of date"],
    [rejected("too_close_to_eod"), "too close to the end of the day"],
    [rejected("fire_decider", { detail: "cooldown" }), "the fire check said no (cooldown)"],
    [rejected("capital_unavailable"), "account cash unavailable"],
    [rejected("no_option_quote"), "no quote for the option"],
    [rejected("risk", { reason_code: "MAX_POSITIONS_EXCEEDED", detail: "open=3" }), "too many open positions"],
    [rejected("risk", { reason_code: "KILL_SWITCH_TRIPPED" }), "the kill switch is on"],
    [rejected("risk", { reason_code: "NEW_GATE" }), "risk check (NEW_GATE)"],
    [rejected("sizing_skip", { detail: "below-min" }), "position size under the minimum"],
    [
      rejected("confirm_failed", { tick: 726.8977, bid: 730.36, ask: 730.37 }),
      "price not confirmed (fired on $726.90, quote $730.36 / $730.37)",
    ],
    [rejected("confirm_failed"), "price not confirmed"],
    [
      rejected("confirm_unavailable", { tick: 726.8977 }),
      "no quote to confirm the price (fired on $726.90)",
    ],
    // An unknown reason shows its raw code rather than a guess.
    [rejected("brand_new_gate", { detail: "x_y" }), "brand_new_gate (x_y)"],
    [rejected("brand_new_gate"), "brand_new_gate"],
  ];
  for (const [outcome, why] of cases) {
    assert.equal(outcomeText(outcome), `Not bought: ${why}`);
    assert.equal(outcomeTone(outcome), "muted");
  }
});

test("skipped, never fired, ordered and unfilled", () => {
  assert.equal(outcomeText({ ...none, state: "skipped" }), "Skipped: gapped past the level");
  assert.equal(
    outcomeText({ ...none, state: "cancelled", reason: "eod", at: "2026-12-21T20:55:00Z" }),
    "Not bought: did not fire before 15:55",
  );
  assert.equal(
    outcomeText({ ...none, state: "cancelled", at: "2026-12-21T17:00:00Z" }),
    "Not bought: watch cancelled at 12:00",
  );
  const ordered = { ...none, state: "ordered", at: "2026-12-21T15:00:00Z", qty: 10, limit_price: 2 };
  assert.equal(outcomeText(ordered), "Ordered 10 @ $2.00 at 10:00 · waiting for the fill");
  assert.equal(outcomeTone(ordered), "live");
  assert.equal(
    outcomeText({ ...ordered, state: "unfilled" }),
    "Not bought: the order for 10 @ $2.00 did not fill",
  );
});

test("engine note: only on a live list the engine is not trading, or when it is unknown", () => {
  assert.equal(engineNote("posted", "posted"), null);
  assert.equal(engineNote("replicated", "replicated"), null);
  assert.equal(engineNote(null, "posted"), null);
  assert.match(engineNote("replicated", "posted"), /trades the replicated watchlist today/);
  assert.match(engineNote("posted", "replicated"), /trades the TTT watchlist today/);
  assert.match(engineNote("none", "posted"), /not trading a watchlist today/);
  assert.match(engineNote("unknown", "replicated"), /unavailable/);
});
