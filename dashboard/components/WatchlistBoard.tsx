"use client";

import { useEffect, useRef, useState } from "react";
// Type-only import (erased at compile): lib/bff is server-only, only its shape crosses here.
import type { WatchlistTodayResult } from "@/lib/bff";
import { ideaLabel } from "@/lib/watchlist";
import { IdeaStatusPill } from "./OptionChain";
import { fmtCurrency } from "./Pnl";
import { useBuyIdea } from "./WatchlistBuyBridge";

// The BFF caches bars 30s, so a faster poll would only re-read the same answer.
const POLL_MS = 60_000;

/**
 * Today's watchlist as /live's alternative to the account chart: each idea with its stock's last
 * price and whether it has triggered. Context only, like the picker's copy — it places nothing.
 * Polls only while mounted, i.e. while the operator has the Watchlist view open.
 */
export function WatchlistBoard({
  action,
}: {
  action: () => Promise<WatchlistTodayResult>;
}) {
  const [result, setResult] = useState<WatchlistTodayResult | null>(null);
  // Null when /live has no manual-entry panel to buy through: then rows have no Buy button.
  const buyIdea = useBuyIdea();
  // /live's 15s refresh can hand a new action reference each time; read the latest through a ref so
  // a refresh does not restart the poll.
  const actionRef = useRef(action);
  actionRef.current = action;

  useEffect(() => {
    let active = true;
    let timer: ReturnType<typeof setTimeout>;
    const poll = async () => {
      const r = await actionRef.current().catch(() => ({ ok: false, kind: "error" }) as const);
      if (!active) return;
      // Keep the last good list through a transient failure rather than blanking it.
      setResult((prev) => (r.ok || !prev?.ok ? r : prev));
      timer = setTimeout(poll, POLL_MS);
    };
    void poll();
    return () => {
      active = false;
      clearTimeout(timer);
    };
  }, []);

  return (
    <div className="min-h-64 w-full rounded border border-slate-800 bg-slate-900 p-2">
      {result === null ? (
        <Note>Loading today&apos;s watchlist...</Note>
      ) : !result.ok ? (
        <Note>
          {result.kind === "disabled"
            ? "The watchlist is not enabled for this account."
            : "The watchlist is unavailable right now."}
        </Note>
      ) : !result.posted && result.previous ? (
        <>
          <div className="px-1 pb-1 text-xs text-amber-300/90">
            No watchlist posted for {fmtListDate(result.etDate)} · showing the list from{" "}
            {fmtListDate(result.previous.etDate)}
          </div>
          <ul>
            {result.previous.ideas.map((idea) => (
              <li
                key={`${idea.ticker}${idea.right}${idea.strike}`}
                className="grid grid-cols-[4.5rem_1fr] items-center gap-2 border-t border-slate-800 px-1 py-1.5 text-sm"
              >
                <span className="font-semibold text-slate-300">{idea.ticker}</span>
                <span className="tabular-nums text-slate-400">{ideaLabel(idea)}</span>
              </li>
            ))}
          </ul>
        </>
      ) : !result.posted ? (
        <Note>No watchlist has been posted today.</Note>
      ) : (
        <>
          <div className="px-1 pb-1 text-xs text-slate-500">
            Watchlist for {fmtListDate(result.etDate)} · price is the stock&apos;s last 1-minute
            close
          </div>
          <ul>
            {result.ideas.map((idea) => (
              <li
                key={`${idea.ticker}${idea.right}${idea.strike}`}
                className={`grid ${buyIdea ? "grid-cols-[4.5rem_1fr_auto]" : "grid-cols-[4.5rem_1fr]"} items-center gap-2 border-t border-slate-800 px-1 py-1.5 text-sm`}
              >
                <span className="flex flex-col leading-tight">
                  <span className="font-semibold text-slate-100">{idea.ticker}</span>
                  <span className="text-xs tabular-nums text-slate-400">
                    {fmtCurrency(idea.last)}
                  </span>
                </span>
                {/* Label and pill share a cell so the pill drops under the label on a phone. */}
                <span className="flex flex-wrap items-center gap-x-3 gap-y-1">
                  <span className="tabular-nums text-slate-300">{ideaLabel(idea)}</span>
                  <IdeaStatusPill idea={idea} />
                </span>
                {buyIdea && (
                  <button
                    type="button"
                    disabled={buyIdea.busy}
                    onClick={() => buyIdea.buy(idea)}
                    aria-label={`Buy ${idea.ticker} ${idea.strike}${idea.right}`}
                    title={
                      buyIdea.busy
                        ? "Your last entry is still in flight; see Manual entry for its outcome."
                        : undefined
                    }
                    className="rounded border border-emerald-500/50 bg-emerald-600/10 px-2.5 py-0.5 text-xs font-medium text-emerald-300 hover:bg-emerald-600/20 disabled:cursor-not-allowed disabled:border-slate-700 disabled:bg-transparent disabled:text-slate-600"
                  >
                    Buy
                  </button>
                )}
              </li>
            ))}
          </ul>
        </>
      )}
    </div>
  );
}

/** "2026-12-18" -> "Fri, Dec 18, 2026". The date is an ET calendar day, so it is read as UTC. */
function fmtListDate(etDate: string): string {
  const d = new Date(`${etDate}T00:00:00Z`);
  return Number.isNaN(d.getTime())
    ? etDate
    : d.toLocaleDateString("en-US", {
        weekday: "short",
        month: "short",
        day: "numeric",
        year: "numeric",
        timeZone: "UTC",
      });
}

function Note({ children }: { children: React.ReactNode }) {
  return (
    <div className="flex min-h-60 items-center justify-center text-sm text-slate-500">
      {children}
    </div>
  );
}
