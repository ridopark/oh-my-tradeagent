# PLAN 2026-12-21 — watchlist false fire on non-market prints, confirm before buying, leg outcomes on /live

Forensics: `_workspace/01_forensics_watchlist_2026-12-21.md` (git-ignored; key facts restated here). Operator approved all three
fixes on 2026-12-21 ("do all three"). Ship as three independent PRs. Merging deploys (deploy.yml runs on main after the image
build), so **no PR is merged without the operator's go-ahead**, and the team never deploys.

## What happened (staging_paper, Mon 2026-12-21)
- 13:20:32.256 ET the SPY "put below 728" leg received tick `last=726.8977` and fired; 17 ms later the next tick was 730.365. It
  bought 25 SPY 261224P00727000 @ 1.98 and the 15:30 ET close-out sold them @ 1.76 (−$550). SPY's SIP low that day was 728.35.
- The print: `2026-12-21T18:20:32.223324878Z SPY p=726.8977 s=127084 x=D c=[' ','7','V']` (qualified contingent trade). Such trades
  never set the consolidated last sale, high or low. `AlpacaMarketData.isHaltedOrStale` (market-data, ~line 1218) drops only H, P, Z.
- The engine's QQQ stream the same morning also carried `c=['@','4','I']` at 676.3347 and `c=['@','4','W']` at 675.497 while QQQ
  traded ~675.15. Off-market prints reach the triggers every minute; on 2026-12-20 21% of Oct–Dec fires were measured >0.1% from the
  level.
- Evidence for the code set: six 1-minute bars of 2026-12-21 (SPY 13:20, 13:21; QQQ 09:49, 09:50; MSFT 10:19; AAPL 09:42 ET) rebuilt
  from all SIP trades. Dropping every trade that carries any of `B C G H I M N P Q R T U V W Z 4 7` reproduces Alpaca's bar
  (open, high, low, close) exactly in all six; today's H/P/Z set reproduces none (e.g. SPY 13:20 low 726.898 vs the bar's 730.275).
- /live shows "TRIGGERED hh:mm" from 1-minute bars but not what the engine did, so a stopped-out or rejected leg looks like a missed
  entry (AAPL bought 09:42 and stopped 09:53; QQQ put rejected: option traded 150 of 500 contracts; MSFT call rejected: spread
  3.05 / 3.50 over the 10% limit).

## Phase 1 — market-data: count only trades that can set the last sale price
- Anchor: `services/market-data/src/main/java/com/ohmytradeagent/marketdata/provider/alpaca/AlpacaMarketData.java`,
  `isHaltedOrStale` (~1213–1230), called from `recordToEquityTick` (~1057).
- Drop a trade when its condition list contains any of `B C G H I M N P Q R T U V W Z 4 7` (CTA + UTP codes that are not eligible
  to update the consolidated last sale: average price, cash, bunched sold, price variation, odd lot, official close/open, next day,
  prior reference, seller, form T / extended hours, out of sequence, contingent, derivatively priced, qualified contingent).
  Everything else passes (`' '`, `@`, A, D, E, F, K, L, O, S, X, Y, 1, 5, 6, 8, 9).
- No workflow change, no version gate (activity-side only). Odd lots are dropped too, matching the bars the page and research use.
- Tests: the exact SPY 7/V print and QQQ 4/W, 4/I prints are dropped; `@`, `' '`, `@ F` pass; `@ F I` is dropped.

## Phase 2 — orchestrator: confirm the cross against the live quote before firing; keep watching if it fails
- Anchor: `services/orchestrator/.../workflows/WatchlistTriggerWorkflowImpl.java` tick loop, `if (decision == Decision.FIRE)`
  (~554, just before `return fire(...)`). BREAKOUT mode only (RETEST unchanged).
- New market-data activity (follow `GetOptionQuoteActivity`: contract interface, market-data impl, worker registration,
  orchestrator stub): latest SIP NBBO for the underlying (bid, ask, quote time); fail-closed result, never throws to the workflow.
- Rule: mid = (bid + ask) / 2. BELOW confirmed when mid ≤ level × 1.001; ABOVE when mid ≥ level × 0.999 (0.1% tolerance, a
  constant). Unavailable when the call fails, bid or ask ≤ 0, ask < bid, or the quote is older than 15 s.
- On a failed or unavailable confirm: audit `TriggerFireRejected` with `reason=confirm_failed|confirm_unavailable` plus the firing
  tick, bid, ask, level; NO order; re-seed the machine `seed(ARMED, mid)` (or `seed(ARMED, null)` when unavailable) and continue
  the loop, so a later genuine cross can still fire. Today a rejected leg ends; this one keeps watching.
- Gate: `Workflow.getVersion("watchlist-confirm-on-fire-v1", DEFAULT_VERSION, 1)`; pre-fix histories replay with no new command.
- Tests: incident reproduction (726.8977 tick vs quote 730.36/730.37 → rejected, no PlaceOrder, then a real cross with a confirming
  quote fires exactly once); agreeing quote → one order; within tolerance → proceeds; unavailable → rejected and needs a fresh
  cross; replay of a pre-fix history green (and proven able to fail).

## Phase 3 — tenant-dashboard-bff + dashboard: each leg's engine outcome on the /live watchlist tab
- Anchors: `services/tenant-dashboard-bff/.../watchlist/WatchlistToday.java` (IdeaView), readers that already query `audit_log`
  (e.g. `positions/PositionLifecycleReader.java`), `dashboard/components/WatchlistBoard.tsx`, `dashboard/lib/watchlist.ts`,
  `dashboard/lib/bff.ts`.
- Per idea, from the tenant's `watchlist-trigger-v1` audit rows for the ET date (leg workflow
  `t-<tenant>/s-watchlist-trigger-v1/wl/<date>/<TICKER>/<C|P>`, position workflow `.../pos/<OCC>/...` linked by option symbol):
  bought (qty, price, time), open or closed (exit rule, price, result %), or not bought and why (plain words for each reject
  reason, with the numbers the audit carries: volume, bid/ask, event, confirm prices).
- Read-only; no new tables, no orchestrator change.

## Ship order and gates
Phases are independent; open all three. Merge order when the operator approves: 1, then 2, then 3 (2's market-data activity must
be deployed before an orchestrator that calls it). Each PR: spotless:apply on every touched Java module, `mvn test` (never
`surefire:test`), CI green, Claude review READY. Deploy is automatic on merge; check market-data and orchestrator roll clean and
watch the first session's fires against SIP bars.
