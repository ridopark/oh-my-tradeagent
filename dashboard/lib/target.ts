// Pure helpers for the /live "Target" control (sell the whole position when it gains N%).

// PositionWorkflowImpl.MAX_TARGET_PCT, as a percent. The workflow, the contract schema and the BFF
// all refuse anything above +1000%; offering a value they would reject teaches distrust.
export const MAX_TARGET_PERCENT = 1000;

/**
 * Parse what the operator typed ("50", "50%", " 12.5 ") into the FRACTION the workflow stores
 * (0.5, 0.5, 0.125). Returns null for anything that is not a gain in (0, 1000]%.
 */
export function parseTargetPercent(raw: string): number | null {
  const cleaned = raw.trim().replace(/%$/, "").trim();
  if (!/^\d+(\.\d+)?$/.test(cleaned)) return null;
  const percent = Number(cleaned);
  if (!Number.isFinite(percent) || percent <= 0 || percent > MAX_TARGET_PERCENT) {
    return null;
  }
  return percent / 100;
}

/**
 * The bid at which a target sells: entry * (1 + fraction), to the cent. MUST match
 * PositionWorkflowImpl.operatorTargetLevel so the confirm text is the truth. Null without an entry
 * price to anchor on — the caller then shows the percentage alone.
 */
export function targetPriceFor(
  entryPremium: number | null | undefined,
  fraction: number,
): number | null {
  if (entryPremium == null || !Number.isFinite(entryPremium) || entryPremium <= 0) {
    return null;
  }
  return Math.round(entryPremium * (1 + fraction) * 100) / 100;
}

/** "+50%" / "+12.5%" for a stored fraction. */
export function formatTargetPercent(fraction: number): string {
  return `+${Number((fraction * 100).toFixed(2))}%`;
}
