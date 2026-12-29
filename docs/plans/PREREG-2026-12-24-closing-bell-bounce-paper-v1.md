# PREREG — 2026-12-24 closing-bell-bounce-paper-v1

**Superseded 2026-12-29 by `PREREG-2026-12-29-closing-bell-bounce-paper-v2.md`: 0 counted trades, no verdict.**

Locked by the tag `closing-bell-bounce-paper-v1`, made before the first paper order. After that nothing here and no number in `BounceRules` changes; a fix that
changes which trades are taken, their size or their price is a `-v2` with its own start date. The same goes for these settings of the
strategy: `bounce_entry_et` 15:55, `next_session_exit_et` 09:45, `exit_market_fallback_secs` 60, `capital_weight` 0.08,
`min_contracts` 1, `max_contracts` 100, `capital_source` account_equity.

First day counted: 2026-12-28, or, if `bounce_place_orders` is switched on later, the first trading day after that.

## Why
The backtest has 150 trades from 2024-02-21 to 2026-12-16. With the 100/50 contract limits it turned $100,000 into $556,595, worst fall
-11%. (The $1,730,721 figure has no contract limits and is not the comparison.) The settings were chosen after looking at that
same history, so the figure is optimistic. Buying five minutes earlier cut the no-limits result to $666,895. This test collects trades
nobody has seen, at prices that were really quoted.

## Population
Every `BounceDecision` of `staging_paper` / `closing-bell-bounce-v1` from the first day counted that says buy (`C` or `P`). A signal counts
as a trade when an option was picked and its 2:55 PM ask and next-morning 8:45 AM bid were both recorded. It counts whether or not the
paper order filled. Signals that don't qualify are listed with their reason and never replaced by an estimate.

## Rules (all times Central)
| Rule | Value |
|---|---|
| Check | 2:55 PM |
| Calls, SPY and QQQ | fund above yesterday's close AND below its 10-day average |
| Puts, SPY only | fund down at least 0.575% AND above its 10-day average |
| 10-day average | exponential, through yesterday's close |
| Expiry | first trading day at least 4 calendar days out |
| Contract | option priced closest to 0.20% of the fund's price |
| Size | 8% of account equity per trade; half when yesterday's VIX close is above 22, missing or out of date |
| Most contracts | 100 SPY, 50 QQQ |
| No trade | Fed, inflation (CPI) and jobs days; early-close days |
| Buy | limit at the 2:55 PM ask; after 60 seconds one new limit at the current ask if that is higher, at most 10% above the first; cancelled at 2:59 PM; a part fill is kept |
| Sell | everything at 8:45 AM the next trading day: limit first, at the market after 60 seconds; no target, no stop |

## What is measured
- **Quoted result, the one that is judged:** (8:45 AM bid - 2:55 PM ask) / 2:55 PM ask, per trade, each trade weighted equally.
- **Paper result, reported beside it:** from the real paper fills. Paper fills are kinder than real ones.
- **Price drift:** the asks recorded at 2:57 and 2:59 PM against the 2:55 PM ask.
- **Agreement:** the page's rules, re-run later on independent prices for each day, against what the engine decided.
- Dollars are not judged: copytrade and the watchlist trade in the same account and change its size.

## Analysis — one look
On the first trading day after the 30th counted trade is sold (about seven months). Until then only errors are checked, not whether it is
winning. The /live page shows results as they come; nobody changes, stops or extends the test because of them. Stopping for a
safety problem is allowed and ends v1 without a verdict.

1. **Engine:** every decision must match the page's rules, except where the price sat within one cent of a threshold. Any other
   mismatch is a bug: no verdict on profit until it is explained.
2. **Profit, on the average quoted result of the first 30 trades:**
   - **KILL** at 0% or below.
   - **PROMISING** at +32% or above.
   - **NOT SHOWN** in between.
3. Always reported with it: the middle trade, share of winners, the average without the single best trade, calls and puts
   separately, and a 95% range that keeps same-day trades together.

## What 30 trades can and cannot show
Resampling the 150 backtest trades (average +30.4%, middle +7.1%, 53% winners, one trade varies by about 102 points):
- If the edge is as large as the backtest's, 30 trades average between about +1% and +62% nine times in ten. KILL would wrongly
  end it about 4% of the time, and PROMISING would be reached only about 45% of the time.
- If there is no edge, PROMISING happens by luck about 5% of the time, and KILL about half the time.
So NOT SHOWN is a likely answer even for a good strategy. It means "not known", not "nearly passed". These figures treat trades as
independent; SPY and QQQ calls on the same day move together, so the real uncertainty is larger.

## What PROMISING would mean
Only that it earned a longer test. Live money would still need a separate plan, the QuantConnect exam passed, its own account, and the
operator's decision.
