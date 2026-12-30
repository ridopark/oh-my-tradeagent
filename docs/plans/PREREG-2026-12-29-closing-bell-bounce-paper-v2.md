# PREREG — Closing Bell Bounce, paper forward test v2

Written 2026-12-29 before the first v2 order. Locked by the git tag `closing-bell-bounce-paper-v2` (to be placed on the merge commit of
the v2 rules PR). Anything below the "Locked" line changes only by a new PREREG with its own tag and start date.

Supersedes `PREREG-2026-12-24-closing-bell-bounce-paper-v1.md`: v1 counted 0 trades (its first counted day, 2026-12-28, had no signal)
and ends without a verdict.

## What is being tested

The paper strategy `staging_paper` / `closing-bell-bounce-v1` (same strategy id as v1) trading the Closing Bell Bounce research page's
rules as the operator set them on 2026-12-29 11:40 CT. The question: does buying these options at 2:55 PM Central and selling them at
8:45 AM the next trading day make money on average, with real paper fills, through the operator's own engine?

## Where the rules come from (read this first)

- The rules were chosen on the page's 2024–2026 data after many tries at the settings. The page figure for these settings is
  $100,000 → $2,265,774 over 776 trades with a worst fall of 37 %, with NO contract limits. That figure is a fit, not a forecast.
- An earlier SPY/QQQ-only version of these rules FAILED its out-of-sample exam on 2018–January 2024 (project memory, 2026-12-28).
- The Magnificent 7 call arm was examined in research round 61 (`r61/RESULT.md`): 602 trades, +9.2 % a trade on average, 95 % range
  −0.3 % to +21.6 %, won 41 %. It MISSED 2 of its 4 pre-registered pass marks (the range touched 0; mark 2 missed), met the other two
  (6 of 7 stocks positive; mark 4). The seven stocks were picked with hindsight. Puts on the stocks lost; this test has none.
- The page's stock arm has not been examined on 2018–January 2024 at all.
- The engine differs from the page in ways that change fills: paper fills at the broker's quotes instead of the page's cost model (stocks
  pay 2.3 % of price each way on the page), contract limits (below), and the page's prices are 2:54/2:55 PM marks while the engine
  quotes at 3:55 PM Eastern (the same clock time) on live NBBO.
- The operator's 11:40 settings, in full, so the page's result can be re-run:

      size=4 daymax=0 real=0 maxSPY=100 maxQQQ=50 maxTQQQ=25 maxSTK=25 start=100000 cost=2 on=1 SPY=1 QQQ=1 TQQQ=0 AAPL=1 MSFT=1
      NVDA=1 AMZN=1 GOOGL=1 META=1 TSLA=1 time=955 lvl=2 day=up move=0.15 trend=below avgN=10 pon=1 pSPY=1 pQQQ=1 pTQQQ=0 pAAPL=0
      pMSFT=0 pNVDA=0 pAMZN=0 pGOOGL=0 pMETA=0 pTSLA=0 ptime=955 plvl=2 pday=down pmove=0.25 ptrend=above pavgN=10 skip=on fed=1
      cpi=1 jobs=1 earn=1 vLo=13 vHi=45 vBelow=half vAbove=skip pvLo=10 pvHi=19 pvBelow=half pvAbove=skip t1=50 t2=100 t3=200
      part=0 stop=0 even=0 trail=0 last=next period=all cut=0

## Rules (each number is a constant in `BounceRules.java`; the file is the reference if this table ever disagrees)

| Item | Rule |
| --- | --- |
| Check time | 2:55 PM Central (15:55 ET, `bounce_entry_et`) |
| Sale time | 8:45 AM Central next trading day (`next_session_exit_et` 09:45 ET); no target, no stop |
| Call symbols | SPY, QQQ, AAPL, MSFT, NVDA, AMZN, GOOGL, META, TSLA |
| Call rule | up at least 0.15 % on the day (inclusive) AND price at or below the 10-day average (EMA, multiplier 2/11, through yesterday) |
| Put symbols | SPY, QQQ only |
| Put rule | down at least 0.25 % on the day (inclusive) AND price above the 10-day average (strictly) |
| Day change | (price ÷ yesterday's close − 1) × 100, rounded to 5 decimals; closes split-adjusted |
| VIX | yesterday's VIX close. Calls HALF size when VIX < 13. Puts SKIPPED when VIX > 19. Nothing else. Missing or stale VIX: calls half, puts skipped, reason recorded |
| Option price target | SPY/QQQ: 0.20 % of price. Stocks: 0.20 % × price × ratio, ratio = stock's 60-day daily-move standard deviation ÷ SPY's (61 closes through yesterday), clipped to 1..6 |
| Contract pick | the two-sided quote whose mid is closest to the target by \|ln(mid ÷ target)\|; tie → lower strike |
| Expiry, SPY/QQQ | first trading day at least 4 calendar days out (unchanged from v1) |
| Expiry, stocks | the weekly expiry (last trading day of its week) at least 3 calendar days out whose distance is closest to QQQ's; tie → earlier |
| Skip days | Fed decision, CPI, jobs report, early-close days (packaged calendars; past their `through` date → skip, recorded) |
| Earnings | a stock is not bought on the trading day before its own earnings reaction (`scripts/data/earnings-dates.txt`, operator-checked from investor-relations pages). A stock whose next date is not covered by the list is SKIPPED and recorded, never traded blind. At the start all seven are marked clear through 2027-01-15; none had announced a report before that |
| Size | 4 % of account equity a trade (`capital_weight` 0.04), no daily limit (`max_positions` 9, a soft cap under concurrency) |
| Contract limits (paper) | SPY 100, QQQ 50, each stock 25 contracts. The page figure above has no such limits |
| Order | limit at the ask, one re-peg to the live ask after 60 s (≤ +10 %), cancel at 15:59 ET; sale at 09:45 ET by limit then market after 60 s |

Deliberate engine-vs-page differences closed in v2: the EMA boundary (page "below" includes equality; v1 was strict) and the pick distance
(page log, v1 linear). Both now match the page.

## Population

- Counted: every bounce lot that fills at entry and is sold (by the 09:45 timer, or by hand under the STOP rule below, at the actual
  price). Unfilled entries, skipped symbols and gated symbols are recorded in `audit_log` but not counted.
- First counted day: the first trading day after BOTH the config change (capital_weight 0.04 / max_positions 9) and the deploy are in
  place. Written here as `FIRST_COUNTED_DAY = ____` at tag time (Step 7 of the plan). Companies confirm report dates only weeks ahead, so
  the earnings list is topped up as they do; a stock not covered on a day is skipped that day, recorded, and never replaced by an estimate.
- A trade's return = (sale price − entry fill price) ÷ entry fill price, per contract; the per-trade figure below is the simple mean.

## One look

At the FIRST of: 60 counted trades, or the 2027-06-30 close. One look only. Nothing is read before it except operational health.

| Verdict | Rule |
| --- | --- |
| KILL | mean return a trade ≤ 0 % |
| PROMISING | mean return a trade ≥ +10 % AND the 95 % range from resampling the NIGHTS (not the trades; one night's trades move together) lies above 0 |
| NOT SHOWN | anything else |

The +10 % mark is derived from the page figure (22.66× over 776 trades at 4 % a trade ≈ +10 % a trade on the premium); it is a target the
rules claimed, not a floor from theory. Side reports at the look, not used for the verdict: calls vs puts, SPY/QQQ vs stocks, the fill rate
at entry, the mean slippage between the 15:55 mid and the fill, the share of nights skipped and why, and a page-vs-engine agreement count
(same symbols signalled, same contract picked) for every counted day.

Sixty trades are few for options that often lose a third or gain the whole price, and trades on one night move together. NOT SHOWN is the
likely answer even for a good strategy; it means "not known", not "nearly passed".

## What is NOT allowed during the test

- No rule, size, symbol or time change. A change is a new PREREG, tag and start under the same strategy id.
- No early read of the per-trade figure. The /live section shows the day's rows; nothing totals them until the look.
- No live tenant. `staging_paper` only.

## Risks stated up front

- Up to nine lots a night at 4 % each = 36 % of equity at risk overnight, in the same paper account as copytrade and the watchlist.
- The account's daily-loss cap (40 %, shared) trips automatically on a big enough combined loss: it pages and blocks EVERY new entry in the
  account — copytrade, watchlist and bounce — until the operator resets it; it does not sell anything, and the 09:45 bounce sales still run.
  A trip is logged and the test continues. A manual one-click Deactivate DOES sell everything at market.
- `max_positions` 9 is checked by each entry before any of them has booked, so a lot left open from yesterday plus nine signals can reach
  ten lots. Accepted for paper.
- Stock options stop trading at 16:00 ET (SPY/QQQ at 16:15); an unfilled stock order expires with the day and is recorded as unfilled.
- Another strategy in the same account may hold the same contract; the bounce lot is still its own position in the engine.

## STOP rules (operational, do not change the verdict)

- A lot still open 15 minutes after its sale time → set `enabled=false`, sell by hand, record the sale as the trade's exit.
- Two nights in a row with a stock lot the engine could not price at 09:45 → `enabled=false` and investigate before re-enabling.
- Any live tenant shows a bounce row → stop everything and investigate (should be impossible: entry refuses non-`-paper` targets).

---- Locked at tag `closing-bell-bounce-paper-v2` = `________` ----

Fill at tag time: merge SHA, deploy digest, date of the config CAS (version 3 → 4), FIRST_COUNTED_DAY.

## Amendment 1, 2026-12-29 (operator decision, after the lock)

The lock says a missing earnings date is "never replaced by an estimate". The operator changed that for 2027: each stock's 2026 dates are
moved forward 364 days, and that week plus the week before and after is blocked for the stock until the company announces its date. The
block is then replaced by the one confirmed day. Days outside the blocks are open for that stock through 2027-12-31.

- Basis: of 50 reports in 2025-2026, 33 fell exactly 364 days after the year before; all 50 fell inside such a three-week block.
- Remaining risk: a report outside its block would be bought blind. If that happens, the trade still counts and is noted in the result.
- Decided before any stock trade had filled (only SPY and QQQ puts on 2026-12-29), so no result could have influenced it.
- The entry, exit, size and symbol rules, the counting and the verdict are unchanged. The tag still marks the original text.

## Superseded, 2026-12-30 (operator decision)

`PREREG-2026-12-30-closing-bell-bounce-paper-v3.md` replaces this test from its deploy on: only the entry order's pricing changes. v2 ends
without a verdict; its per-trade figure was not computed for this decision.
