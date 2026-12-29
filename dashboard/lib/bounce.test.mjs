// Run: cd dashboard && npm run test:lib   (or: node --experimental-strip-types --test lib/bounce.test.mjs)
import { test } from "node:test";
import assert from "node:assert/strict";
import {
  ctClock,
  ctDateTime,
  checkPlaceholderText,
  todayPlaceholderText,
  sessionSkipText,
  decisionText,
  decisionReasonText,
  sizeReasonText,
  entryStateText,
  changePctText,
  fmtDate,
  pct,
  fmtPrice,
} from "./bounce.ts";

// Pin the runner's zone to UTC so CT helpers are proven to convert explicitly.
process.env.TZ = "UTC";

// ---------------------------------------------------------------------------
// ctClock — 12-hour format with AM/PM, no leading zero: "8:45 AM CT"
// ---------------------------------------------------------------------------

test("ctClock: standard time (CST = UTC-6)", () => {
  // 2026-12-24T14:45:00Z = 8:45 AM CST
  assert.equal(ctClock("2026-12-24T14:45:00Z"), "8:45 AM CT");
});

test("ctClock: daylight time (CDT = UTC-5)", () => {
  // 2026-07-01T13:45:00Z = 8:45 AM CDT
  assert.equal(ctClock("2026-07-01T13:45:00Z"), "8:45 AM CT");
});

test("ctClock: afternoon", () => {
  // 2026-12-24T20:55:00Z = 2:55 PM CST
  assert.equal(ctClock("2026-12-24T20:55:00Z"), "2:55 PM CT");
});

// ---------------------------------------------------------------------------
// ctDateTime — "Dec 24 8:45 AM CT" format
// ---------------------------------------------------------------------------

test("ctDateTime: standard time", () => {
  // 2026-12-24T14:45:00Z = 8:45 AM CST → "Dec 24 8:45 AM CT"
  assert.equal(ctDateTime("2026-12-24T14:45:00Z"), "Dec 24 8:45 AM CT");
});

test("ctDateTime: daylight time (DST check)", () => {
  // 2026-07-01T13:45:00Z = 8:45 AM CDT → "Jul 1 8:45 AM CT"
  assert.equal(ctDateTime("2026-07-01T13:45:00Z"), "Jul 1 8:45 AM CT");
});

// ---------------------------------------------------------------------------
// checkPlaceholderText
// ---------------------------------------------------------------------------

test("checkPlaceholderText: weekday before 14:55 CT → upcoming message", () => {
  // Wednesday 2026-12-23 at 14:00 CST = 20:00 UTC
  const result = checkPlaceholderText(new Date("2026-12-23T20:00:00Z"));
  assert.equal(result, "Today's check runs at 2:55 PM Central.");
});

test("checkPlaceholderText: weekday at or after 15:05 CT → missed message", () => {
  // Wednesday 2026-12-23 at 15:10 CST = 21:10 UTC
  const result = checkPlaceholderText(new Date("2026-12-23T21:10:00Z"));
  assert.equal(result, "No check was recorded today.");
});

test("checkPlaceholderText: weekend → null", () => {
  // Saturday 2026-12-26 at 14:00 CST = 20:00 UTC
  const result = checkPlaceholderText(new Date("2026-12-26T20:00:00Z"));
  assert.equal(result, null);
});

test("checkPlaceholderText: between 14:55 and 15:05 CT → running message", () => {
  // Wednesday 2026-12-23 at 15:00 CST = 21:00 UTC
  const result = checkPlaceholderText(new Date("2026-12-23T21:00:00Z"));
  assert.equal(result, "Today's check is running.");
});

// ---------------------------------------------------------------------------
// todayPlaceholderText — uses ET date (not CT) to match et_date from BFF
// ---------------------------------------------------------------------------

test("todayPlaceholderText: same ET date, before 14:55 CT → upcoming message", () => {
  // Wednesday 2026-12-23T20:00:00Z = 15:00 ET = 14:00 CT (before 14:55 CT)
  assert.equal(
    todayPlaceholderText("2026-12-23", new Date("2026-12-23T20:00:00Z")),
    "Today's check runs at 2:55 PM Central.",
  );
});

test("todayPlaceholderText: different ET date → null", () => {
  // et_date is 2026-12-24, but now is in 2026-12-23 ET → null
  assert.equal(
    todayPlaceholderText("2026-12-24", new Date("2026-12-23T20:00:00Z")),
    null,
  );
});

test("todayPlaceholderText: same ET date, in-progress window → running message", () => {
  // Wednesday 2026-12-23T21:00:00Z = 16:00 ET = 15:00 CT (in-progress)
  assert.equal(
    todayPlaceholderText("2026-12-23", new Date("2026-12-23T21:00:00Z")),
    "Today's check is running.",
  );
});

// ---------------------------------------------------------------------------
// sessionSkipText
// ---------------------------------------------------------------------------

test("sessionSkipText: fomc", () => {
  assert.equal(sessionSkipText("fomc"), "Fed decision day, no trade.");
});

test("sessionSkipText: cpi", () => {
  assert.equal(sessionSkipText("cpi"), "Inflation report day, no trade.");
});

test("sessionSkipText: jobs", () => {
  assert.equal(sessionSkipText("jobs"), "Jobs report day, no trade.");
});

test("sessionSkipText: half_day", () => {
  assert.equal(sessionSkipText("half_day"), "Early close, no trade.");
});

test("sessionSkipText: market_closed", () => {
  assert.equal(sessionSkipText("market_closed"), "Market closed.");
});

test("sessionSkipText: unknown code falls back to itself", () => {
  assert.equal(sessionSkipText("some_unknown_code"), "some_unknown_code");
});

test("sessionSkipText: null returns empty string", () => {
  assert.equal(sessionSkipText(null), "");
});

// ---------------------------------------------------------------------------
// decisionText
// ---------------------------------------------------------------------------

test("decisionText: C → Buy a call", () => {
  assert.equal(decisionText("C"), "Buy a call");
});

test("decisionText: P → Buy a put", () => {
  assert.equal(decisionText("P"), "Buy a put");
});

test("decisionText: null → No trade", () => {
  assert.equal(decisionText(null), "No trade");
});

// ---------------------------------------------------------------------------
// decisionReasonText
// ---------------------------------------------------------------------------

test("decisionReasonText: null → null", () => {
  assert.equal(decisionReasonText(null), null);
});

test("decisionReasonText: stale_price", () => {
  assert.equal(decisionReasonText("stale_price"), "Price data was stale.");
});

test("decisionReasonText: stale_closes", () => {
  assert.equal(decisionReasonText("stale_closes"), "Recent close data was stale.");
});

test("decisionReasonText: no_chain", () => {
  assert.equal(decisionReasonText("no_chain"), "No contract with a two-sided quote.");
});

test("decisionReasonText: stale_quote", () => {
  assert.equal(decisionReasonText("stale_quote"), "Quote data was stale.");
});

test("decisionReasonText: late_price", () => {
  assert.equal(decisionReasonText("late_price"), "Price arrived too late.");
});

test("decisionReasonText: activity_failed", () => {
  assert.equal(decisionReasonText("activity_failed"), "Couldn't read market data.");
});

test("decisionReasonText: vix_above_19", () => {
  assert.equal(decisionReasonText("vix_above_19"), "VIX above 19, no put");
});

test("decisionReasonText: a put skipped because VIX is missing or old", () => {
  assert.equal(decisionReasonText("vix_missing"), "VIX unavailable, no put");
  assert.equal(decisionReasonText("vix_stale"), "VIX unavailable, no put");
});

test("decisionReasonText: earnings_list_unreadable", () => {
  assert.equal(decisionReasonText("earnings_list_unreadable"), "Earnings list could not be read");
});

test("decisionReasonText: earnings_tonight", () => {
  assert.equal(decisionReasonText("earnings_tonight"), "Earnings tonight, no trade");
});

test("decisionReasonText: earnings_unknown", () => {
  assert.equal(decisionReasonText("earnings_unknown"), "Earnings date not checked — update the list");
});

test("decisionReasonText: earnings_calendar_expired", () => {
  assert.equal(decisionReasonText("earnings_calendar_expired"), "Earnings list has run out — update the list");
});

test("decisionReasonText: no_ratio", () => {
  assert.equal(decisionReasonText("no_ratio"), "Couldn't compute the move ratio");
});

test("decisionReasonText: no_expiry", () => {
  assert.equal(decisionReasonText("no_expiry"), "No weekly expiry found");
});

test("decisionReasonText: unknown code falls back to itself", () => {
  assert.equal(decisionReasonText("unknown_xyz"), "unknown_xyz");
});

// ---------------------------------------------------------------------------
// sizeReasonText
// ---------------------------------------------------------------------------

test("sizeReasonText: null → null (full size, no note)", () => {
  assert.equal(sizeReasonText(null), null);
});

test("sizeReasonText: vix_above_22", () => {
  assert.equal(sizeReasonText("vix_above_22"), "half size: VIX above 22");
});

test("sizeReasonText: vix_missing", () => {
  assert.equal(sizeReasonText("vix_missing"), "half size: VIX unavailable");
});

test("sizeReasonText: vix_stale", () => {
  assert.equal(sizeReasonText("vix_stale"), "half size: VIX unavailable");
});

test("sizeReasonText: vix_below_13", () => {
  assert.equal(sizeReasonText("vix_below_13"), "half size: VIX below 13");
});

// ---------------------------------------------------------------------------
// changePctText — change_pct is already a percent (e.g. 0.17286 = 0.17%)
// ---------------------------------------------------------------------------

test("changePctText: positive value (up 0.17%)", () => {
  assert.equal(changePctText(0.17286), "up 0.17%");
});

test("changePctText: negative value (down 0.50%)", () => {
  assert.equal(changePctText(-0.5), "down 0.50%");
});

test("changePctText: exact zero (up 0.00%)", () => {
  assert.equal(changePctText(0), "up 0.00%");
});

test("changePctText: null → null", () => {
  assert.equal(changePctText(null), null);
});

// ---------------------------------------------------------------------------
// fmtDate — formats "YYYY-MM-DD" as "Mon D"
// ---------------------------------------------------------------------------

test("fmtDate: December 28", () => {
  assert.equal(fmtDate("2026-12-28"), "Dec 28");
});

test("fmtDate: July 1", () => {
  assert.equal(fmtDate("2026-07-01"), "Jul 1");
});

// ---------------------------------------------------------------------------
// entryStateText
// ---------------------------------------------------------------------------

test("entryStateText: recording_only", () => {
  assert.equal(
    entryStateText({ state: "recording_only", reason: null, reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Recording only, no order.",
  );
});

test("entryStateText: skipped – no_exit_time_configured", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "no_exit_time_configured", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Sale time not set, recording only.",
  );
});

test("entryStateText: skipped – non_paper_broker_target", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "non_paper_broker_target", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Not a paper account, no order.",
  );
});

test("entryStateText: skipped – already_held", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "already_held", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Account already holds this contract.",
  );
});

test("entryStateText: skipped – already_ordering", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "already_ordering", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Account is already ordering this contract.",
  );
});

test("entryStateText: skipped – below_min", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "below_min", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Too small for one contract.",
  );
});

test("entryStateText: skipped – risk with reason_code", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "risk", reason_code: "MAX_POSITIONS_EXCEEDED", qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Blocked by a risk check: MAX_POSITIONS_EXCEEDED.",
  );
});

test("entryStateText: skipped – risk without reason_code", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "risk", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Blocked by a risk check.",
  );
});

test("entryStateText: skipped – too_late", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "too_late", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Past the entry window, no order.",
  );
});

test("entryStateText: skipped – disabled", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "disabled", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Strategy is disabled.",
  );
});

test("entryStateText: skipped – bounce_place_orders_not_true", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "bounce_place_orders_not_true", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Recording only, no order.",
  );
});

test("entryStateText: skipped – activity_failed", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "activity_failed", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "A check failed, so no order was placed.",
  );
});

test("entryStateText: skipped – cancel_rejected_order_live falls back to raw", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "cancel_rejected_order_live", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Skipped: cancel_rejected_order_live.",
  );
});

test("entryStateText: filled", () => {
  assert.equal(
    entryStateText({ state: "filled", reason: null, reason_code: null, qty: 10, limit_price: 1.20, fill_price: 1.21, scheduled_exit_at: null, at: null }),
    "Filled.",
  );
});

test("entryStateText: ordered", () => {
  assert.equal(
    entryStateText({ state: "ordered", reason: null, reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Order placed, waiting for fill.",
  );
});

test("entryStateText: unfilled – default (no reason) includes Central", () => {
  assert.equal(
    entryStateText({ state: "unfilled", reason: null, reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Not filled by 2:59 PM Central, cancelled.",
  );
});

test("entryStateText: unfilled – an unknown code is shown as it is", () => {
  assert.equal(
    entryStateText({ state: "unfilled", reason: "broker_error", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Not filled: broker_error.",
  );
});

test("entryStateText: unfilled – fill_unknown", () => {
  assert.equal(
    entryStateText({ state: "unfilled", reason: "fill_unknown", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Fill status unknown after cancel.",
  );
});

test("entryStateText: unfilled – rejected", () => {
  assert.equal(
    entryStateText({ state: "unfilled", reason: "rejected", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Order was rejected.",
  );
});

test("entryStateText: unfilled – cancel_rejected_order_live", () => {
  assert.equal(
    entryStateText({ state: "unfilled", reason: "cancel_rejected_order_live", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Cancel was refused; order still open.",
  );
});

test("entryStateText: unknown state falls back to raw state", () => {
  assert.equal(
    entryStateText({ state: "some_future_state", reason: null, reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "some_future_state",
  );
});

// ---------------------------------------------------------------------------
// pct
// ---------------------------------------------------------------------------

test("pct: positive value", () => {
  assert.equal(pct(0.0317), "+3.17%");
});

test("pct: negative value", () => {
  assert.equal(pct(-0.05), "-5.00%");
});

test("pct: zero", () => {
  assert.equal(pct(0), "+0.00%");
});

test("pct: null → em-dash", () => {
  assert.equal(pct(null), "—");
});

test("pct: undefined → em-dash", () => {
  assert.equal(pct(undefined), "—");
});

// ---------------------------------------------------------------------------
// fmtPrice
// ---------------------------------------------------------------------------

test("fmtPrice: normal value", () => {
  assert.equal(fmtPrice(1.21), "$1.21");
});

test("fmtPrice: null → em-dash", () => {
  assert.equal(fmtPrice(null), "—");
});
