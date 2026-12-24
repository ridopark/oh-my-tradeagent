// Run: cd dashboard && npm run test:lib   (or: node --experimental-strip-types --test lib/bounce.test.mjs)
import { test } from "node:test";
import assert from "node:assert/strict";
import {
  ctClock,
  ctDateTime,
  checkPlaceholderText,
  sessionSkipText,
  decisionText,
  decisionReasonText,
  sizeReasonText,
  entryStateText,
  pct,
  fmtPrice,
} from "./bounce.ts";

// Pin the runner's zone to UTC so CT helpers are proven to convert explicitly.
process.env.TZ = "UTC";

// ---------------------------------------------------------------------------
// ctClock
// ---------------------------------------------------------------------------

test("ctClock: standard time (CST = UTC-6)", () => {
  // 2026-12-24T14:45:00Z = 08:45 CST
  assert.equal(ctClock("2026-12-24T14:45:00Z"), "08:45 CT");
});

test("ctClock: daylight time (CDT = UTC-5)", () => {
  // 2026-07-01T13:45:00Z = 08:45 CDT
  assert.equal(ctClock("2026-07-01T13:45:00Z"), "08:45 CT");
});

test("ctClock: afternoon", () => {
  // 2026-12-24T20:55:00Z = 14:55 CST
  assert.equal(ctClock("2026-12-24T20:55:00Z"), "14:55 CT");
});

// ---------------------------------------------------------------------------
// ctDateTime
// ---------------------------------------------------------------------------

test("ctDateTime: standard time", () => {
  // 2026-12-24T14:45:00Z = 08:45 CST
  assert.equal(ctDateTime("2026-12-24T14:45:00Z"), "12-24 08:45 CT");
});

test("ctDateTime: daylight time (DST check)", () => {
  // 2026-07-01T13:45:00Z = 08:45 CDT
  assert.equal(ctDateTime("2026-07-01T13:45:00Z"), "07-01 08:45 CT");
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

test("checkPlaceholderText: between 14:55 and 15:05 CT → null (in progress)", () => {
  // Wednesday 2026-12-23 at 15:00 CST = 21:00 UTC
  const result = checkPlaceholderText(new Date("2026-12-23T21:00:00Z"));
  assert.equal(result, null);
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

test("entryStateText: skipped – risk", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "risk", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Blocked by a risk gate.",
  );
});

test("entryStateText: skipped – too_late", () => {
  assert.equal(
    entryStateText({ state: "skipped", reason: "too_late", reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Past the entry window, no order.",
  );
});

test("entryStateText: skipped – cancel_rejected_order_live", () => {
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

test("entryStateText: unfilled – default (no reason)", () => {
  assert.equal(
    entryStateText({ state: "unfilled", reason: null, reason_code: null, qty: null, limit_price: null, fill_price: null, scheduled_exit_at: null, at: null }),
    "Not filled by 2:59 PM, cancelled.",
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
