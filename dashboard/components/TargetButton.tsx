"use client";

import { useEffect, useRef, useState } from "react";
import { usePanelOpen } from "./LiveRefresh";
import {
  formatTargetPercent,
  parseTargetPercent,
  targetPriceFor,
} from "@/lib/target";

// Client island for the per-position "Target" button on /live: sell the WHOLE position when it has
// gained a percentage the operator types. Clicking it sells nothing — it stores a level on the
// position's workflow, which sells when the bid reaches entry * (1 + target %).
//
// Same interaction model as its siblings (inline, no modal), with a typed value instead of presets:
//   "Target" -> a % field showing the price it implies
//            -> "Confirm — sells all N when bid ≥ $X"
// Once set, the button becomes a badge; clicking the badge offers Change / Remove.

// Result the server action threads back. `rejected` carries the workflow's own reason: the bid is
// already at or above the level (already_above_target), there is no price feed to watch
// (subscription_failed), or the position is gone (position_drained).
export type TargetActionResult =
  | { ok: true; cleared: boolean }
  | { ok: false; kind: "rejected" | "disabled" | "error"; reason?: string };

// How long an open editor/confirm stays primed before closing itself (ms). Longer than the 5s its
// siblings use because this one has a field to type in; every keystroke restarts it.
const IDLE_TIMEOUT_MS = 15000;

const REJECTION_TEXT: Record<string, string> = {
  already_above_target: "Price is already at or above that target",
  subscription_failed: "No price feed — target not set",
  position_drained: "Already closed",
};

export function TargetButton({
  workflowId,
  symbol,
  qty,
  entryPremium,
  targetPct,
  targetPrice,
  action,
}: {
  workflowId: string;
  symbol: string;
  qty: number;
  // What the lot cost per contract, as rendered on the row. Used only to preview the price a typed
  // percentage implies; the workflow computes the real level from its own fill price.
  entryPremium: number | null;
  // The target in force, straight off the position's workflow; null/absent => none set.
  targetPct?: number | null;
  targetPrice?: number | null;
  // `fraction` null removes the target.
  action: (
    workflowId: string,
    fraction: number | null,
  ) => Promise<TargetActionResult>;
}) {
  // Explicit in-flight lock rather than useTransition — see TrimButton for why.
  const [submitting, setSubmitting] = useState(false);
  const [mode, setMode] = useState<"idle" | "menu" | "edit" | "confirm">("idle");
  const [text, setText] = useState("");
  const [result, setResult] = useState<TargetActionResult | null>(null);
  usePanelOpen(mode !== "idle" || submitting);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);

  const clearTimer = () => {
    if (timerRef.current) {
      clearTimeout(timerRef.current);
      timerRef.current = null;
    }
  };
  useEffect(() => clearTimer, []);

  const close = () => {
    clearTimer();
    setMode("idle");
  };
  const armTimer = () => {
    clearTimer();
    timerRef.current = setTimeout(close, IDLE_TIMEOUT_MS);
  };
  const open = (next: "menu" | "edit" | "confirm") => {
    setResult(null);
    setMode(next);
    armTimer();
  };

  // Close only when focus leaves the control, not when it moves between elements inside it (the
  // TrimButton focusout lesson).
  const handleBlur = (e: React.FocusEvent<HTMLDivElement>) => {
    if (!e.currentTarget.contains(e.relatedTarget as Node | null)) {
      close();
    }
  };
  // Stops a click on a BUTTON moving focus (Safari/Firefox do not focus buttons on click, which
  // would read as "focus left the control"). Not applied to the text field, which must take focus.
  const keepFocus = (e: React.MouseEvent) => e.preventDefault();

  const fraction = parseTargetPercent(text);
  const previewPrice = fraction == null ? null : targetPriceFor(entryPremium, fraction);

  const fire = (value: number | null) => {
    clearTimer();
    setMode("idle");
    setSubmitting(true);
    action(workflowId, value)
      .then(setResult)
      .catch(() => setResult({ ok: false, kind: "error" }))
      .finally(() => setSubmitting(false));
  };

  const cancelButton = (
    <button
      type="button"
      onMouseDown={keepFocus}
      onClick={close}
      className="rounded border border-slate-600/60 px-2 py-1 text-xs text-slate-300 hover:bg-slate-700/30"
    >
      Cancel
    </button>
  );

  if (submitting) {
    return (
      <span className="text-xs font-medium text-slate-300" role="status" aria-live="polite">
        Saving target…
      </span>
    );
  }

  // A failure stays on screen until the operator acts again; a success needs no note of its own
  // because the row re-renders with (or without) the badge.
  if (result && !result.ok) {
    const message =
      result.kind === "disabled"
        ? "Not enabled"
        : result.kind === "rejected"
          ? (REJECTION_TEXT[result.reason ?? ""] ?? "Target refused — not set")
          : "Failed — refresh to check";
    return (
      <span className="flex flex-wrap items-center justify-end gap-2">
        <span className="text-xs font-medium text-rose-300" role="alert">
          {message}
        </span>
        <button
          type="button"
          onClick={() => setResult(null)}
          className="rounded border border-slate-600/60 px-2 py-1 text-xs text-slate-300 hover:bg-slate-700/30"
        >
          OK
        </button>
      </span>
    );
  }

  if (mode === "confirm" && fraction != null) {
    return (
      <div className="flex flex-wrap items-center justify-end gap-2" onBlur={handleBlur}>
        <button
          type="button"
          autoFocus
          onMouseDown={keepFocus}
          onClick={() => fire(fraction)}
          className="rounded border border-sky-500/60 bg-sky-600/20 px-2 py-1 text-xs font-medium text-sky-100 hover:bg-sky-600/30"
        >
          Confirm — sells all {qty} {symbol} at {formatTargetPercent(fraction)}
          {previewPrice != null && ` (bid ≥ ≈ $${previewPrice.toFixed(2)})`}
        </button>
        {cancelButton}
      </div>
    );
  }

  if (mode === "edit") {
    return (
      <div className="flex flex-wrap items-center justify-end gap-1.5" onBlur={handleBlur}>
        <span className="text-[11px] text-slate-400">Sell all at +</span>
        <input
          type="text"
          inputMode="decimal"
          autoFocus
          value={text}
          placeholder="50"
          aria-label={`Target gain percent for ${symbol}`}
          onChange={(e) => {
            setText(e.target.value);
            armTimer();
          }}
          onKeyDown={(e) => {
            if (e.key === "Enter" && fraction != null) open("confirm");
            if (e.key === "Escape") close();
          }}
          className="w-16 rounded border border-slate-600 bg-slate-900 px-2 py-1 text-xs text-slate-100"
        />
        <span className="text-[11px] text-slate-400">%</span>
        {previewPrice != null && (
          <span className="text-[11px] text-slate-400">
            ≈ ${previewPrice.toFixed(2)}
          </span>
        )}
        <button
          type="button"
          disabled={fraction == null}
          onMouseDown={keepFocus}
          onClick={() => open("confirm")}
          className="rounded border border-sky-500/50 bg-sky-600/10 px-2 py-1 text-xs font-medium text-sky-200 hover:bg-sky-600/20 disabled:cursor-not-allowed disabled:opacity-40"
        >
          Set
        </button>
        {cancelButton}
      </div>
    );
  }

  if (mode === "menu") {
    return (
      <div className="flex flex-wrap items-center justify-end gap-1.5" onBlur={handleBlur}>
        <button
          type="button"
          autoFocus
          onMouseDown={keepFocus}
          onClick={() => {
            setText("");
            open("edit");
          }}
          className="rounded border border-sky-500/50 bg-sky-600/10 px-2 py-1 text-xs font-medium text-sky-200 hover:bg-sky-600/20"
        >
          Change
        </button>
        <button
          type="button"
          onMouseDown={keepFocus}
          onClick={() => fire(null)}
          className="rounded border border-amber-500/50 bg-amber-600/10 px-2 py-1 text-xs font-medium text-amber-200 hover:bg-amber-600/20"
        >
          Remove target
        </button>
        {cancelButton}
      </div>
    );
  }

  // A target is in force: show it instead of the button. Clicking opens Change / Remove.
  if (targetPct != null) {
    return (
      <button
        type="button"
        onClick={() => open("menu")}
        // Too long for half of the desktop table's 2x2 action grid: /live gives it the full row.
        data-wide
        title="Sells the whole position when the bid reaches this price. Click to change or remove."
        className="rounded border border-sky-500/40 px-2 py-1 text-xs font-medium text-sky-300 hover:bg-sky-600/10"
      >
        Target {formatTargetPercent(targetPct)}
        {targetPrice != null && ` · $${targetPrice.toFixed(2)}`}
      </button>
    );
  }

  return (
    <button
      type="button"
      onClick={() => {
        setText("");
        open("edit");
      }}
      className="rounded border border-sky-500/50 bg-sky-600/10 px-2 py-1 text-xs font-medium text-sky-300 hover:bg-sky-600/20"
    >
      Target
    </button>
  );
}
