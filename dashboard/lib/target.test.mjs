// Run: node --experimental-strip-types --test dashboard/lib/target.test.mjs   (Node 22)
import { test } from "node:test";
import assert from "node:assert/strict";
import { formatTargetPercent, parseTargetPercent, targetPriceFor } from "./target.ts";

test("parses a typed percent into the fraction the workflow stores", () => {
  assert.equal(parseTargetPercent("50"), 0.5);
  assert.equal(parseTargetPercent(" 50% "), 0.5);
  assert.equal(parseTargetPercent("12.5"), 0.125);
  assert.equal(parseTargetPercent("1000"), 10);
});

test("refuses anything that is not a gain within the workflow's bound", () => {
  for (const bad of ["", "0", "-20", "1000.1", "abc", "5e2", "50%%", "."]) {
    assert.equal(parseTargetPercent(bad), null, bad);
  }
});

test("target price is entry * (1 + fraction), to the cent", () => {
  assert.equal(targetPriceFor(2.3, 0.5), 3.45);
  assert.equal(targetPriceFor(3.54, 0.25), 4.43);
  assert.equal(targetPriceFor(null, 0.5), null);
  assert.equal(targetPriceFor(0, 0.5), null);
});

test("formats a stored fraction for display", () => {
  assert.equal(formatTargetPercent(0.5), "+50%");
  assert.equal(formatTargetPercent(0.125), "+12.5%");
});
