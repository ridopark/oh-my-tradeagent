"use client";

import { useTransition } from "react";

// Enable / Disable button for a PAPER strategy row on /admin/tenants. It flips the strategy's
// `enabled` setting through the page's server action: Disable stops new entries and leaves open
// positions to their own exits (it is not the kill switch). Mirrors ActivateButton's shape
// (useTransition + dark-launch gate).
export function StrategyOnOffButton({
  tenantId,
  strategyId,
  intent,
  writeEnabled,
  action,
}: {
  tenantId: string;
  strategyId: string;
  intent: "enable" | "disable";
  writeEnabled: boolean;
  action: (formData: FormData) => void | Promise<void>;
}) {
  const [pending, startTransition] = useTransition();
  const disabled = !writeEnabled || pending;
  const enable = intent === "enable";
  const verb = enable ? "Enable" : "Disable";

  return (
    <button
      type="button"
      disabled={disabled}
      aria-label={`${verb} ${tenantId}/${strategyId}`}
      title={
        enable
          ? "Turn the strategy on"
          : "Stop new entries. Open positions keep running to their own exits."
      }
      onClick={() => {
        if (disabled) return;
        const formData = new FormData();
        formData.set("tenant_id", tenantId);
        formData.set("strategy_id", strategyId);
        formData.set("intent", intent);
        startTransition(async () => {
          await action(formData);
        });
      }}
      className={`rounded border px-2 py-1 text-xs font-medium transition-colors disabled:cursor-not-allowed disabled:opacity-50 ${
        enable
          ? "border-emerald-500/60 bg-emerald-600/20 text-emerald-300 hover:bg-emerald-600/30"
          : "border-slate-500/60 bg-slate-700/40 text-slate-200 hover:bg-slate-700/70"
      }`}
    >
      {pending ? "…" : verb}
    </button>
  );
}
