"use client";

import { useEffect, useRef, useState } from "react";
// Type-only import (erased at compile): lib/bff is server-only, only its shape crosses here.
import type { WatchlistTodayResult } from "@/lib/bff";
import {
  engineNote,
  ideaLabel,
  outcomeText,
  outcomeTone,
  type EngineList,
  type LegOutcome,
  type WatchlistIdea,
  type WatchlistPastIdea,
} from "@/lib/watchlist";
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
  const [tab, setTab] = useState<Tab>("ttt");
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
      <WatchlistTabs tab={tab} onChange={setTab} />
      {result === null ? (
        <Note>Loading today&apos;s watchlist...</Note>
      ) : !result.ok ? (
        <Note>
          {result.kind === "disabled"
            ? "The watchlist is not enabled for this account."
            : "The watchlist is unavailable right now."}
        </Note>
      ) : tab === "replicated" ? (
        !result.replicated ? (
          <Note>No replicated watchlist yet.</Note>
        ) : (
          <>
            {result.replicated.today ? (
              <TodayHeading etDate={result.replicated.etDate} />
            ) : (
              <PreviousHeading
                what="replicated watchlist"
                today={result.etDate}
                shown={result.replicated.etDate}
              />
            )}
            <div className="px-1 pb-1 text-xs text-slate-500">
              The posted list&apos;s stocks and sides, plus SPY and QQQ both ways, at levels and
              strikes from our formula.
            </div>
            {result.replicated.today ? (
              <>
                <EngineNote engine={result.engineList} list="replicated" />
                <LiveRows ideas={result.replicated.ideas} buyIdea={buyIdea} />
              </>
            ) : (
              <PastRows ideas={result.replicated.ideas} />
            )}
          </>
        )
      ) : !result.posted && result.previous ? (
        <>
          <PreviousHeading what="watchlist" today={result.etDate} shown={result.previous.etDate} />
          <PastRows ideas={result.previous.ideas} />
        </>
      ) : !result.posted ? (
        <Note>No watchlist has been posted today.</Note>
      ) : (
        <>
          <TodayHeading etDate={result.etDate} />
          <EngineNote engine={result.engineList} list="posted" />
          <LiveRows ideas={result.ideas} buyIdea={buyIdea} />
        </>
      )}
    </div>
  );
}

type Tab = "ttt" | "replicated";

/** Same look as /live's Chart | Watchlist toggle (LiveAccount's ViewToggle). */
function WatchlistTabs({ tab, onChange }: { tab: Tab; onChange: (t: Tab) => void }) {
  const tabs: [Tab, string][] = [
    ["ttt", "TTT watchlist"],
    ["replicated", "Replicated watchlist"],
  ];
  return (
    <div role="tablist" className="mb-2 flex w-fit rounded border border-slate-700 p-0.5">
      {tabs.map(([t, label]) => (
        <button
          key={t}
          type="button"
          role="tab"
          aria-selected={tab === t}
          onClick={() => onChange(t)}
          className={`rounded px-2.5 py-0.5 text-sm ${
            tab === t
              ? "bg-slate-700 font-semibold text-slate-100"
              : "text-slate-400 hover:bg-slate-800 hover:text-slate-200"
          }`}
        >
          {label}
        </button>
      ))}
    </div>
  );
}

function TodayHeading({ etDate }: { etDate: string }) {
  return (
    <div className="px-1 pb-1 text-xs text-slate-500">
      Watchlist for {fmtListDate(etDate)} · price is the stock&apos;s last 1-minute close
    </div>
  );
}

function PreviousHeading({ what, today, shown }: { what: string; today: string; shown: string }) {
  return (
    <div className="px-1 pb-1 text-xs text-amber-300/90">
      No {what} posted for {fmtListDate(today)} · showing the list from {fmtListDate(shown)}
    </div>
  );
}

/** Why a live list's rows carry no engine outcome, when the reason is the engine, not the idea. */
function EngineNote({
  engine,
  list,
}: {
  engine: EngineList | null;
  list: "posted" | "replicated";
}) {
  const note = engineNote(engine, list);
  if (!note) return null;
  return (
    <div
      className={`px-1 pb-1 text-xs ${engine === "unknown" ? "text-amber-300/90" : "text-slate-500"}`}
    >
      {note}
    </div>
  );
}

const OUTCOME_TONE: Record<ReturnType<typeof outcomeTone>, string> = {
  gain: "text-emerald-400",
  loss: "text-rose-400",
  live: "text-sky-300",
  muted: "text-slate-500",
};

/** What the engine did with the idea: bought (open or closed, with the result) or why not. */
function OutcomeLine({ outcome }: { outcome: LegOutcome }) {
  return (
    <span className={`text-xs tabular-nums ${OUTCOME_TONE[outcomeTone(outcome)]}`}>
      {outcomeText(outcome)}
    </span>
  );
}

/**
 * Today's ideas: last price, crossing status, what the engine did and, when there is a panel to buy
 * through, Buy.
 */
function LiveRows({
  ideas,
  buyIdea,
}: {
  ideas: WatchlistIdea[];
  buyIdea: ReturnType<typeof useBuyIdea>;
}) {
  return (
    <ul>
      {ideas.map((idea) => (
        <li
          key={`${idea.ticker}${idea.right}${idea.strike}`}
          className={`grid ${buyIdea ? "grid-cols-[4.5rem_1fr_auto]" : "grid-cols-[4.5rem_1fr]"} items-center gap-2 border-t border-slate-800 px-1 py-1.5 text-sm`}
        >
          <span className="flex flex-col leading-tight">
            <span className="font-semibold text-slate-100">{idea.ticker}</span>
            <span className="text-xs tabular-nums text-slate-400">{fmtCurrency(idea.last)}</span>
          </span>
          <span className="flex flex-col gap-0.5">
            {/* Label and pill share a line so the pill drops under the label on a phone. */}
            <span className="flex flex-wrap items-center gap-x-3 gap-y-1">
              <span className="tabular-nums text-slate-300">{ideaLabel(idea)}</span>
              <IdeaStatusPill idea={idea} />
            </span>
            {idea.outcome && <OutcomeLine outcome={idea.outcome} />}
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
  );
}

/** An earlier day's ideas: the contract and level only, no status and no Buy. */
function PastRows({ ideas }: { ideas: WatchlistPastIdea[] }) {
  return (
    <ul>
      {ideas.map((idea) => (
        <li
          key={`${idea.ticker}${idea.right}${idea.strike}`}
          className="grid grid-cols-[4.5rem_1fr] items-center gap-2 border-t border-slate-800 px-1 py-1.5 text-sm"
        >
          <span className="font-semibold text-slate-300">{idea.ticker}</span>
          <span className="tabular-nums text-slate-400">{ideaLabel(idea)}</span>
        </li>
      ))}
    </ul>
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
