/**
 * Closing Bell Bounce read-only section for /live.
 * Server-rendered only: no buttons, no client islands, no server actions.
 */
import type { ReactNode } from "react";
import type {
  BounceResponse,
  BounceStrategyEntry,
  BounceFundRow,
  BounceOpenLot,
  BounceHistoryRow,
} from "@/lib/bounce";
import {
  sessionSkipText,
  decisionText,
  decisionReasonText,
  sizeReasonText,
  entryStateText,
  todayPlaceholderText,
  changePctText,
  ctDateTime,
  fmtDate,
  pct,
  fmtPrice,
} from "@/lib/bounce";
import { ContractLink } from "@/components/ContractLink";

// ---------------------------------------------------------------------------
// Public API
// ---------------------------------------------------------------------------

/**
 * Renders "Bounce view unavailable" when `data` is "unavailable" (the fetch failed).
 * Renders nothing when `data` is null or has no strategies (section is hidden).
 */
export function BounceBoard({
  data,
  now,
}: {
  data: BounceResponse | null | "unavailable";
  /** Pass the server-render time so today-check placeholder text is deterministic. */
  now: Date;
}) {
  if (data === "unavailable") {
    return <BounceUnavailable />;
  }
  if (data === null || data.strategies.length === 0) {
    return null;
  }

  return (
    <section>
      <h2 className="mb-3 text-sm font-semibold text-slate-200">
        Closing Bell Bounce (paper)
      </h2>
      <div className="flex flex-col gap-6">
        {data.strategies.map((s) => (
          <StrategySection key={s.strategy_id} entry={s} now={now} />
        ))}
      </div>
    </section>
  );
}

// ---------------------------------------------------------------------------
// Private sub-components
// ---------------------------------------------------------------------------

function BounceUnavailable() {
  return (
    <section>
      <h2 className="mb-1 text-sm font-semibold text-slate-200">
        Closing Bell Bounce (paper)
      </h2>
      <p className="text-sm text-slate-400">Bounce view unavailable.</p>
    </section>
  );
}

function StrategySection({ entry, now }: { entry: BounceStrategyEntry; now: Date }) {
  const isUnknown = entry.status === "unknown";

  if (isUnknown) {
    return (
      <div className="rounded border border-slate-800 bg-slate-900 px-4 py-3">
        <p className="text-sm text-amber-300">
          Bounce view unavailable — too many rows.
        </p>
      </div>
    );
  }

  return (
    <div className="rounded border border-slate-800 bg-slate-900 px-4 py-3 text-sm">
      <TodaySection entry={entry} now={now} />
      <OpenSection lots={entry.open} openStatus={entry.open_status} />
      <HistorySection rows={entry.history} />
    </div>
  );
}

// ---------------------------------------------------------------------------
// Today section
// ---------------------------------------------------------------------------

function TodaySection({ entry, now }: { entry: BounceStrategyEntry; now: Date }) {
  const hasSkipReason = entry.session_skip_reason != null;
  const hasFunds = entry.funds.length > 0;

  return (
    <div className="mb-4">
      <div className="mb-1 flex items-baseline gap-2">
        <span className="font-medium text-slate-100">Today</span>
        <span className="text-xs text-slate-500">{fmtDate(entry.et_date)}</span>
      </div>

      {hasSkipReason && (
        <p className="text-slate-400">{sessionSkipText(entry.session_skip_reason)}</p>
      )}

      {!hasSkipReason && !hasFunds && (
        <TodayPlaceholder etDate={entry.et_date} now={now} />
      )}

      {hasFunds && (
        <div className="flex flex-col gap-3">
          {entry.funds.map((f) => (
            <FundSection key={f.symbol} fund={f} />
          ))}
        </div>
      )}
    </div>
  );
}

function TodayPlaceholder({ etDate, now }: { etDate: string; now: Date }) {
  const msg = todayPlaceholderText(etDate, now);
  if (msg == null) {
    return null;
  }
  return <p className="text-slate-500">{msg}</p>;
}

function FundSection({ fund }: { fund: BounceFundRow }) {
  const hasDecision = fund.decision !== null;
  const ema10Rel =
    fund.price != null && fund.ema10 != null
      ? fund.price >= fund.ema10
        ? "above"
        : "below"
      : null;
  const sizeNote = sizeReasonText(fund.size_reason);
  const reasonNote = decisionReasonText(fund.reason);
  const changeText = changePctText(fund.change_pct);

  // When there is no decision, only show the fund name and "No trade" with a reason.
  if (!hasDecision) {
    const noTradeReason = reasonNote ?? "No signal today.";
    const ruleDirection =
      fund.rule_signal === "C" ? "call" : fund.rule_signal === "P" ? "put" : null;
    return (
      <div>
        <p className="text-slate-300">
          <strong className="font-medium text-slate-100">{fund.symbol}</strong>
          {fund.price != null && <> {fmtPrice(fund.price)}</>}
          {changeText != null && fund.price != null && (
            <>, {changeText} from yesterday</>
          )}
        </p>
        <p className="mt-0.5 text-slate-400">
          {ruleDirection != null
            ? `Rule said buy a ${ruleDirection}${noTradeReason ? ` — ${noTradeReason}` : ""}`
            : `No trade${noTradeReason ? ` — ${noTradeReason}` : ""}`}
        </p>
      </div>
    );
  }

  // When a contract pick failed (occ is null, pick_reason is set), show pick_reason words.
  const pickReasonNote = fund.pick_reason ? decisionReasonText(fund.pick_reason) : null;

  return (
    <div>
      {/* Inputs line */}
      <p className="text-slate-300">
        <strong className="font-medium text-slate-100">{fund.symbol}</strong>{" "}
        {fmtPrice(fund.price)}
        {changeText != null && (
          <>
            {", "}
            {changeText} from yesterday
          </>
        )}
        {ema10Rel && fund.ema10 != null && (
          <>
            {", "}
            {ema10Rel} its 10-day average {fmtPrice(fund.ema10)}
          </>
        )}
        {fund.vix_close != null && (
          <>
            {", VIX "}
            {fund.vix_close.toFixed(1)}
            {sizeNote ? ` → ${sizeNote}` : fund.size_multiplier != null && " → full size"}
          </>
        )}
        {fund.target_premium != null && fund.ratio != null && (
          <>
            {", target "}
            {fmtPrice(fund.target_premium)}
            {fund.ratio !== 1 && ` (ratio ${fund.ratio})`}
          </>
        )}
      </p>

      {/* Decision line */}
      <p className="mt-0.5 text-slate-400">
        {decisionText(fund.decision)}
        {reasonNote && <span className="ml-1 text-slate-500">({reasonNote})</span>}
        {fund.occ && fund.decision !== null && (
          <span className="ml-2 text-slate-500">
            <ContractLink occ={fund.occ} compact stack={false} />
            {fund.ask != null && <span className="ml-1">ask {fmtPrice(fund.ask)}</span>}
          </span>
        )}
        {/* When contract pick failed, show why */}
        {!fund.occ && pickReasonNote && (
          <span className="ml-1 text-slate-500">({pickReasonNote})</span>
        )}
      </p>

      {/* Entry outcome */}
      {!(pickReasonNote && fund.entry.state === "recording_only") && (
        <p className="mt-0.5 text-slate-500">
          {entryStateText(fund.entry)}
          {fund.entry.fill_price != null && (
            <span className="ml-1">Fill {fmtPrice(fund.entry.fill_price)}</span>
          )}
          {fund.entry.scheduled_exit_at != null && (
            <span className="ml-1">
              · Sells {ctDateTime(fund.entry.scheduled_exit_at)}
            </span>
          )}
        </p>
      )}
    </div>
  );
}

// ---------------------------------------------------------------------------
// Open section
// ---------------------------------------------------------------------------

function OpenSection({
  lots,
  openStatus,
}: {
  lots: BounceOpenLot[];
  openStatus: string | null | undefined;
}) {
  const isUnknown = openStatus === "unknown";

  if (isUnknown) {
    return (
      <div className="mb-4">
        <SectionLabel>Open overnight</SectionLabel>
        <p className="text-slate-400">Couldn&apos;t read open positions.</p>
      </div>
    );
  }

  if (lots.length === 0) {
    return null; // nothing held — section is hidden, not "none held"
  }

  return (
    <div className="mb-4">
      <SectionLabel>Open overnight</SectionLabel>
      <div className="flex flex-col gap-1">
        {lots.map((lot) => (
          <OpenLotRow key={lot.workflow_id} lot={lot} />
        ))}
      </div>
    </div>
  );
}

function OpenLotRow({ lot }: { lot: BounceOpenLot }) {
  return (
    <p className="text-slate-300">
      <ContractLink occ={lot.contract_symbol} compact stack={false} />{" "}
      <span className="text-slate-400">
        ×{lot.qty} @ {fmtPrice(lot.entry_premium)}
      </span>
      {lot.scheduled_exit_at && (
        <span className="ml-2 text-slate-500">
          Sells {ctDateTime(lot.scheduled_exit_at)}
        </span>
      )}
    </p>
  );
}

// ---------------------------------------------------------------------------
// History section
// ---------------------------------------------------------------------------

function HistorySection({ rows }: { rows: BounceHistoryRow[] }) {
  if (rows.length === 0) {
    return null;
  }

  // Hide the paper-result columns (Bought at, Sold at, Paper result) until a paper trade exists.
  const hasPaperTrade = rows.some((r) => r.fill_price != null);

  return (
    <div>
      <SectionLabel>Past signals</SectionLabel>
      <div className="overflow-x-auto">
        <table className="w-full text-xs text-slate-400">
          <thead>
            <tr className="border-b border-slate-800 text-slate-500">
              <th className="pb-1 pr-4 text-left font-normal">Date</th>
              <th className="pb-1 pr-4 text-left font-normal">Contract</th>
              <th className="pb-1 pr-4 text-right font-normal">Buy quote</th>
              <th className="pb-1 pr-4 text-right font-normal">Sell quote</th>
              <th className="pb-1 pr-4 text-right font-normal">Quoted result</th>
              {hasPaperTrade && (
                <>
                  <th className="pb-1 pr-4 text-right font-normal">Bought at</th>
                  <th className="pb-1 pr-4 text-right font-normal">Sold at</th>
                  <th className="pb-1 text-right font-normal">Paper result</th>
                </>
              )}
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <HistoryRowTr key={`${r.et_date}-${r.symbol}`} row={r} hasPaperTrade={hasPaperTrade} />
            ))}
          </tbody>
        </table>
      </div>
      <p className="mt-2 text-xs text-slate-600">
        Quoted result = buying at the ask at 2:55 PM and selling at the bid at 8:45 AM CT the next
        trading day.
      </p>
    </div>
  );
}

function HistoryRowTr({
  row,
  hasPaperTrade,
}: {
  row: BounceHistoryRow;
  hasPaperTrade: boolean;
}) {
  const traded = row.state === "traded";

  return (
    <tr className="border-b border-slate-800/60">
      <td className="py-1 pr-4">{fmtDate(row.et_date)}</td>
      <td className="py-1 pr-4">
        {row.occ ? (
          <ContractLink occ={row.occ} compact stack={false} />
        ) : (
          <span>{row.symbol}</span>
        )}
      </td>
      <td className="py-1 pr-4 text-right">{fmtPrice(row.ask_entry)}</td>
      <td className="py-1 pr-4 text-right">{fmtPrice(row.bid_next_open)}</td>
      <td className="py-1 pr-4 text-right">
        {row.quote_pct != null ? pct(row.quote_pct) : "—"}
      </td>
      {hasPaperTrade && (
        <>
          <td className="py-1 pr-4 text-right">
            {traded ? fmtPrice(row.fill_price) : "—"}
          </td>
          <td className="py-1 pr-4 text-right">
            {traded ? fmtPrice(row.sell_price) : "—"}
          </td>
          <td className="py-1 text-right">
            {traded && row.fill_pct != null ? pct(row.fill_pct) : "—"}
          </td>
        </>
      )}
    </tr>
  );
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function SectionLabel({ children }: { children: ReactNode }) {
  return (
    <p className="mb-1 text-xs font-medium text-slate-500 uppercase tracking-wide">
      {children}
    </p>
  );
}
