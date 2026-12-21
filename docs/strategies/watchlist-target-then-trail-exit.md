# Watchlist: safety veto, 3-to-1 target, then trailing stop

Status: **running on the paper account `staging_paper` since 2026-12-19; unproven; not for a real-money account.**
See "Where it is running" and "Independent review" below.
Written 2026-12-19 from research round 27 (`~/research/watchlist-ai/r27/`, sections 27u and the account simulation).
Last brought up to date 2026-12-20, after the list source was switched to the replicated list (settings version 15).

**The rule in one paragraph.** The day's list is the replicated list: the author's stocks and sides from that
morning's post, plus SPY and QQQ both ways, at our own levels and strikes (see "Which list it arms"). When a stock
on the list crosses its level, the engine buys the listed option,
unless one of five entry checks says no: an event day, a company not on the large-company list, a stock trading
under $1 billion a day, a spread over 10% of the ask or an ask under $0.20, or an option that has traded fewer than
500 contracts today. It puts 5% of account cash in each trade. It sells everything at −30%. At +105% it sells
30% and starts a 25% trailing stop on the rest. Whatever is left is sold at 15:30 ET. Until settings version 14
(2026-12-20) the rule was 3 to 1 (+90%) with nothing sold at the target and 4% a trade; the backtest sections
further down were written for that rule. The two-signal
gate described further down was tested and dropped; it is not part of what runs.

> **Updated 2026-12-19 after a check on new days (round 27w).** On 201 days the rule had never been tested on
> (2 January to 22 October 2026), the exit roughly broke even and the two-signal gate showed no benefit. Read the next
> section before the rest of this document: everything below it describes results from October to December only.

## Where it is running

| Account | State |
|---|---|
| `staging_paper` (paper) | On since 2026-12-19, settings version 15. First trading day under this rule: 2026-12-21. |
| `prod_real`, `prod-kipark` (real money) | Unchanged: old settings, and the `prod_real` watchlist stays deactivated. |

Settings history on `staging_paper` (`orchestrator.strategy_config`, strategy `watchlist-trigger-v1`):

| Version | Date | What changed |
|---|---|---|
| 7 | before 2026-12-19 | The old rule: half sold at +60%, 30% trail on the rest, 45-minute no-progress stop. |
| 8 | 2026-12-19 | This rule: 3-to-1 target with nothing sold, 25% trail, no time stop, 4% size, veto, looser caps. |
| 9 | 2026-12-19 | `skip_event_days` on. |
| 10 | 2026-12-19 | The three size and volume filters on. |
| 11 | 2026-12-20 (UTC) | `exit_market_fallback_secs` 30: limit, then market (#1121). |
| 12 | 2026-12-20 (UTC) | `exit_market_fallback_secs` removed again, pending the fixes from the review. |
| 13 | 2026-12-20 (UTC) | `exit_market_fallback_secs` 30 again, at the operator's instruction, ahead of the fix (#1123) being deployed. |
| 14 | 2026-12-20 | `tp_ratio` 3.5, `tp_partial_fraction` 0.3, `capital_weight` 0.05: the rule set on the exit rule tester page (3.5 to 1, 30% sold at the target, 5% a trade). |
| 15 | 2026-12-20 | `watchlist_list_source` `replicated` (#1124): the session arms the replicated list, not the author's own levels. |

What `staging_paper` holds, beyond the table in "Settings that express this rule":

- **Size:** `capital_source` `account_cash`, `capital_weight` 0.05 (0.04 until settings version 14). The watchlist sizes from account cash times the
  weight, whatever `capital_source` says.
- **Caps, loosened so the rule is not clipped:** `max_positions` 8, `max_contracts` 200,
  `notional_cap_pct_of_capital_base` 0.35. At 5% a trade, eight positions would be 40% of the account, which is over the 35% cap: with seven open, an eighth is cut down or refused. (At 4% eight positions were 32% and fitted.)
- **Account daily loss cap:** 20%, unchanged.
- **`skip_event_days` is on** (settings version 9, set after the running image was confirmed to contain both
  calendar files; an earlier image lacked one, fixed in #1115). The first event day ahead is 2027-01-08.
- **The size and volume filters are on** (settings version 10, 2026-12-19): `entry_large_cap_only: true`,
  `entry_min_avg_dollar_volume: 1000000000`, `entry_min_option_volume: 500`. Set after the running orchestrator
  image was confirmed to contain the large-company list and both services had rolled.

Engine changes: #1112 (target-then-trail and the veto), #1113 (event days), #1115 (image fix), #1117 (size and
volume filters). The previous settings are backed up on the homelab at
`~/config-backups/staging_paper-watchlist-trigger-v1-v7-2026-12-19.json`.

Other state of the account on 2026-12-19: `copytrade-v1` is also enabled on `staging_paper`; `copytrade-lotto-v1`
and `gated_condor` were turned off by the operator that day with the Admin page's Disable button (#1114). That button
flips the strategy's `enabled` setting and does not flatten positions.

**To turn a check off**, remove its key from the settings row (or set `skip_event_days` / `entry_large_cap_only` to
false). Settings are read fresh on each trigger, so no restart is needed. **To stop the strategy**, use Disable on
the Admin page.

This replaced the frozen forward test `watchlist-forward-v1`, which the operator ended on 2026-12-19. The days from
2026-12-21 on are this rule's forward test.

## Independent review (2026-12-19)

A review of the earlier proposal (veto, two-signal gate, 2-to-1 target; 28 trades from 23 October to 18 December)
concluded that only the veto survives. Its numbers were rechecked against the trade data.

| Review claim | Recheck |
|---|---|
| The gate judged early entries on volume from after the entry | True in substance. 11 of 28 entries came before 09:35 (the review says 13); they averaged +54% against +42% for the rest (the review says +72% against +25%). AMD and SPCX on 5 November reached their targets at 09:37 and 09:40. |
| The gate is not significant once trades are grouped by day | Reproduced: 13 days, average day +37.5%, median +11.4%, standard error 21.9, t 1.71. Without 5 November and 17 December the average day is +10.5%. |
| The doc's ranges may come from resampling single trades | Not so: the gate range (−5.8 to +86.3) matches resampling by day. |
| Too many variants were tried on one window | True. The round has 22 pre-registration files on this window. |
| The gate and the exit are one bet; it failed June to October | True: −1.1% on high-volume trades in that period (section "Why the volume signal is taken seriously"). |
| Risk is understated; prices are checked about every 104 seconds | True: median gap 108 seconds on those trades; stopped trades averaged −35.0% against a −30% stop; QQQ on 18 December exited 45% below its peak against a 25% trail. |

**What it means for the rule now running.** The gate is already dropped. The exit is the same idea with a 3-to-1
target, so the review's points about many variants, trend-day dependence and risk still apply. With the current
settings, ranges from resampling days:

| Trades | Average per trade | This rule minus the old rule |
|---|---|---|
| 2 Jan – 22 Oct (762, never used to choose the rule) | +1.4% (−3.7 to +6.9) | +1.8 (−1.3 to +5.1) |
| 23 Oct – 18 Dec (202, the window it was chosen on) | +14.4% (+1.8 to +29.6) | +9.3 (+2.6 to +16.8) |
| Both (964) | +4.1% (−0.8 to +9.4) | +3.4 (+0.6 to +6.4) |

- **The exit is not proven.** On the days it was not chosen on, its edge over the old rule is small and the range
  includes zero.
- **The event-day skip is weaker still.** It was found on these same trades and has no independent check.
- **The veto holds up.** On the window with bid and ask, vetoed trades averaged −18.5% against +14.4% for kept ones.
  For January to October only the $0.20 minimum could be checked.
- **Not built:** logging of the gate's two signals on each trigger, which the review asks for as the only way to get
  clean evidence on the gate.

## Settings that express this rule

| Setting | Value | Meaning |
|---|---|---|
| `sl_pct` | 0.30 | Stop at −30% |
| `tp_ratio` | 3.5 | Target at +105% |
| `tp_partial_fraction` | 0.3 | Sell 30% at the target |
| `trail_giveback_pct` | 0.25 | After the target, sell the rest when the bid is 25% below its peak |
| `no_progress_time_stop_secs` | absent | No time stop |
| `force_close_eod_et` | "15:30" | Flat at 15:30 ET |
| `entry_max_spread_pct` | 0.10 | Skip if the spread is over 10% of the ask |
| `entry_min_premium` | 0.20 | Skip if the ask is under $0.20 |
| `skip_event_days` | true | No entries on Fed decision, inflation-report and jobs-report days |
| `entry_large_cap_only` | true | Only tickers on the hand-kept large-company list (about $50 billion and up, plus index funds) |
| `entry_min_avg_dollar_volume` | 1000000000 | Skip stocks that trade under $1 billion a day (20-session average) |
| `entry_min_option_volume` | 500 | Skip a contract that has traded fewer than 500 times today |
| `exit_market_fallback_secs` | 30 | Limit, then market: see "How it sells" |
| `capital_weight` | 0.05 | 5% of account cash per trade |
| `watchlist_list_source` | "replicated" | Arm the replicated list: see "Which list it arms" |

### Which list it arms (`watchlist_list_source`)

- Not set, or `posted`: the author's own levels and strikes, as before.
- `staging_paper` has been on `replicated` since settings version 15 (2026-12-20). First trading day: 2026-12-21.
- `replicated`: the author's stocks and sides from that morning's post, plus SPY and QQQ both ways every day, at our
  levels and strikes. It is built when the post arrives (about 08:20 Central) and still needs the post: no post, no list.
- Level = last price before 09:15 ET × (1 ± 0.25 × average true range of the 14 sessions before, as a share of the
  prior close), rounded away from the price to $0.50 (SPY, QQQ) or $1 (everything else, IWM included). If there is no
  premarket trade the prior close is used. Strike: $1 past the level on SPY and QQQ; on stocks $1 past under $50,
  $2 past under $200 (grid $1 under $100, $2.50 above), $2 past under $400 and $4 above (grid $5).
  Source: research round 28 (`q915_ideas.py`), the "Replicated watchlist" default on the exit rule tester page.
- Each day's replicated list is stored once in `watchlist_replica_daily`, and every account arms that stored list.
  The /live watchlist panel shows it in a "Replicated watchlist" tab.
- Differences from the research page: a strike that is not listed is not swapped for a nearby one, so that idea is
  rejected as `no_option_quote`; if the post arrives before 09:15 ET the price is the last bar at that moment; a ticker
  whose prices cannot be read is left out (audit kind `WatchlistReplicaReferenceUnavailable`).
- The research's own reading: the result rests on the author's choice of stock and side and on filters chosen on 2026
  trades; with no filters the posted list averaged +2.1% a trade, not clearly above zero.

### How it sells

| Why it is selling | Order |
|---|---|
| Stop at −30% | Market order, at once |
| Trailing stop after the target | Limit at the live bid; after `exit_market_fallback_secs` the rest goes at market |
| End of day, 15:30 ET (14:30 Central) | Same as the trailing stop |
| Kill switch, or the operator's Force exit | Market order, at once |

- The limit is the bid read from the quote just before the order, never below a floor (`exit_floor_abs` 0.05 or
  `exit_floor_pct` 0.5 of the bid, whichever is higher). If the quote cannot be read it is a market order.
- **Limit, then market is on at 30 seconds, and needs the rebuilt code (#1123) running.** It was switched on on
  2026-12-20 (settings version 11), switched off the same day (version 12) after a review found that a rejected
  market order would have failed the position's workflow with the position still held, and that a cancel was
  treated as final before the broker had finished it, and switched on again at the operator's instruction
  (version 13) while #1123 was in review. If #1123 is not deployed before a session opens, switch it off.
- As rebuilt: the limit waits the configured seconds and any fill is booked. What is left is cancelled and sold
  with a market order (audit kind `FlattenMarketFallback`), but only if the cancel is confirmed, the market is open
  and the order is accepted. Otherwise nothing more is sent; `EodForceFlattenFailed` raises an alert and the position
  stays open for the next session. An operator target is excluded and stays a limit.
- The order service waits up to two seconds for a cancel to become final. A limit still pending after that is
  reported as not cancelled, so no market order is sent and the alert path takes over.
- Remaining risk when it is on: a market order has no price floor. After an alert on the trailing-stop path the
  trail stays armed and re-fires on the next tick under the same order key, which the broker may reject (this is
  also true of the limit-only path and is not fixed). No real order has gone through limit-then-market.
- Without the setting the wait is the exit-fill time-out (90 seconds by default) and an unfilled limit is not
  followed by a market order.
- The backtest sold at the recorded bid with no delay, so it does not show what a market order costs on a thin contract.

### Order of checks on a trigger, and what the audit log shows

Every skipped trigger is recorded as `TriggerFireRejected` with a `reason`, and a `detail` where there is one.

| Step | Check | `reason` | `detail` |
|---|---|---|---|
| 0 | The stock's quote agrees with the cross (breakout entry only) | `confirm_failed` or `confirm_unavailable` | for `confirm_unavailable`: `stale quote…`, `no_bid`, `no_ask`, `crossed_quote` or `quote_read_failed` |
| 1 | Event day | `event_day` | `fomc`, `cpi`, `jobs`, or `event_calendar_expired` |
| 2 | Company size | `entry_filter` | `not_large_cap` |
| 3 | Stock volume | `entry_filter` | `stock_volume_below_min` or `stock_volume_unavailable` |
| 4 | The engine's existing checks (time of day, caps, capital) | `fire_decider`, `capital_unavailable` | |
| 5 | Option quote | `no_option_quote` | |
| 6 | Safety veto | `entry_veto` | `spread_too_wide` or `premium_below_min` |
| 7 | Option volume | `entry_filter` | `option_volume_below_min` or `option_volume_unavailable` |
| 8 | Sizing | `sizing_skip` | |

A day on which every trigger shows an `_unavailable` detail means a data read is failing, not that the filter is working.

Step 0 (added 2026-12-21) reads the stock's latest consolidated quote when a trade crosses the level. The engine
buys only if the middle of the bid and ask is past the level, or short of it by no more than 0.1%, and the quote is
at most 15 seconds old. It stops a single off-market print from buying, as one SPY print did on 2026-12-21. A
trigger that fails step 0 places no order and keeps watching for a fresh cross, measured from the quote's middle (or,
when no quote could be read, from the next trade). Every other rejection ends the leg.

The backtest took every trigger. A tenant's `max_positions`, `max_contracts` and
`notional_cap_pct_of_capital_base` still apply and will take fewer and smaller trades than the backtest did.

## Scheduled event days (added 2026-12-19)

The strategy sits out days with a Fed rate decision, the monthly inflation report (CPI) or the monthly jobs report.
The dates are packaged files: `scripts/data/fomc-dates.txt` and `scripts/data/econ-release-dates.txt`, which is
filled through October 2027. After its `through` date the engine skips every day and says so in the audit log
(`event_calendar_expired`), so the file has to be extended before then.

Why: with the settings below, on all 964 trades from January to December 2026:

| Day type | Days | Trades | Stopped | Average per trade | 2 Jan – 22 Oct | 23 Oct – 18 Dec |
|---|---|---|---|---|---|---|
| Fed decision | 8 | 30 | 43% | −4.7% | −1.2% | −10.7% |
| Inflation report | 12 | 56 | 70% | −9.8% | −14.1% | +3.0% |
| Jobs report | 11 | 42 | 81% | −17.4% | −12.3% | −39.1% |
| No event | 207 | 836 | 51% | +6.5% | +3.1% | +19.5% |

Event days minus other days: −17.6 points per trade (95% range −29.4 to −4.5, resampling days). The gap holds among
same-day-expiry trades (−20.9% against −3.1%) and among the rest (−6.0% against +8.6%). $100,000 at 4% per trade
ends at $566,455 (largest fall −37.3%) without event days, against $306,515 (−41.0%) with them.

This was found by looking at these same trades after several other cuts, and rests on 31 days. It is a lead that the
days after 2026-12-19 will confirm or not; it is not a tested result.

## Size and volume filters (added 2026-12-19)

Three more entry filters, each its own setting and each off unless set. A trigger that fails one is recorded as
`TriggerFireRejected` with `reason=entry_filter` and a `detail` naming the filter; no order is placed.

| Filter | How the engine checks it | If it cannot be checked |
|---|---|---|
| Company worth about $50 billion or more | The ticker is on `scripts/data/large-cap-tickers.txt`. The list is hand-kept, written from memory with no market-cap data; index funds are on it. | A ticker not on the list is skipped (`not_large_cap`). New names must be added to the file. If the file is missing from the image, every ticker is skipped and an error is logged. |
| Stock trades $1 billion a day or more | Average of volume times volume-weighted price over the last 20 completed daily bars (today excluded), from Alpaca's consolidated feed. | Skipped (`stock_volume_unavailable`): the read failed, or there are fewer than 10 bars. |
| Option traded 500 or more contracts today | The contract's volume so far today, from its Alpaca snapshot, when the level is crossed. A snapshot still holding the previous session's bar counts as zero. | Skipped (`option_volume_unavailable`): the read failed, or the contract has no daily bar at all. |

**The list** (2026-12-19): funds SPY, QQQ, IWM, GLD, DRAM; companies AAPL, ABBV, ABNB, AMD, AMZN, ARM, AVGO, BABA,
CAT, COIN, COST, CRM, CRWD, DELL, GE, GOOGL, HD, HOOD, IBM, INTC, LRCX, META, MRVL, MSFT, MU, NOW, NVDA, ORCL, PANW,
PLTR, QCOM, SNOW, TSLA, TSM, UNH, UPS. On 2026-12-20 another 39 well-known large companies that the first
version left out were added (among them NFLX, GOOG, JPM, LLY, WMT, V, MA, XOM); the file is the reference. Eight names are in the file's "near $50 billion or not verified" group:
CRWV, DDOG, NET, SKHY, SNDK, SPCX, TGT, WDC. Being in the file, they are treated as large and may trade; the
backtest's main figure also counted them as large. Any ticker not in the file is skipped.

**Packaging.** The list and both calendar files are copied into the orchestrator image one by one in
`infra/docker/java-service.Dockerfile`; a new data file needs its own line there as well as the orchestrator `pom.xml`
include. To check a running image: `kubectl -n copytrade exec deploy/orchestrator -- sh -c "grep -ac large-cap-tickers /app/app.jar"`
(a count above zero means it is there).

**The two volume reads are new and had not run in a live session when they were switched on.** The first trading day
(2026-12-21) is their first real use.

Measured on the same trades (current exit, veto on, event days skipped; 2 January to 18 December 2026):

| | Veto and event days | Plus these three |
|---|---|---|
| Trades | 836 | 646 |
| Average per trade | +6.5% (+0.9 to +12.4) | +9.0% (+2.4 to +15.7) |
| $100,000 at 4% | $566,455, largest fall −37.3% | $701,636, largest fall −32.7% |

Each filter alone, on the 836 trades (ranges from resampling days):

| Filter | Trades it drops | Their average | Kept minus dropped |
|---|---|---|---|
| Company size | 40 | −8.8% | +16.0 (+1.8 to +28.9) |
| Company size, counting the eight doubtful names as small | 63 | −2.4% | +9.6 (−3.5 to +21.9) |
| Stock volume under $1 billion a day | 21 | −17.5% | +24.5 (+8.8 to +39.1) |
| Option volume under 500 | 170 | | +5.4 (−3.9 to +14.7) |

- Other stock-volume cut-offs: $3 billion dropped trades averaging −1.4%, $5 billion +2.3%. Only the lowest cut found losers.
- Option volume by quarter of the trades, lowest to highest: −1.0%, −1.7%, +14.3%, +1.0%. The relation is not a steady rise.
- Index funds averaged +7.1% and large companies +7.3%; the difference is in the small names.
- All three together drop 190 trades that averaged −2.0%; kept minus dropped is +11.0 (+1.9 to +19.9). Of the 646
  kept, 479 are from January to October (+5.4%) and 167 from October to December (+19.2%); 333 were stopped.
- By stock, on the 836: the largest totals came from SPY (175 trades, +8.1% each) and QQQ (186 trades), then TSLA,
  AAPL and HOOD (5 trades). The largest losses came from META (18 trades), RDDT (6), INTC and SMCI. The best single
  trade was a SPY call on 18 December (+419%); the worst a SNOW put on 25 June (−63%).

Two things the table above overstates, found in review on 2026-12-20:

- The October to December trades have no option-volume data, so in the backtest they passed the 500-contract
  filter unchecked. They supply the best part of the 646-trade figure (167 trades at +19.2%). The engine checks
  every trade.
- The engine reads "contracts traded so far today" once, when the level is crossed, and a rejected trigger is not
  looked at again. A breakout in the first minutes on a contract that has not yet traded 500 is skipped for the day.

**Is this curve-fitting?** Yes, in part. Checks run on 2026-12-19 (`code/overfit_check.py` in the research folder):

- Split at 26 June, each filter's gap (kept minus dropped) is positive in both halves: event days +23.5 / +12.4,
  company size +6.8 / +20.5, stock volume +26.1 / +17.7, option volume +3.6 / +9.8. The same holds for odd and even months.
- Random ticker lists dropping as many trades as the company-size list beat it 3.3% of the time. Several filters
  were tried, so that is not strong on its own.
- The $1 billion cut-off was also the best one on the first half alone and held on the second (+15.5). The 500-contract
  cut-off was not the best on either half (2,000 was).
- The halves are small: the company-size and stock-volume filters drop 7 to 25 trades in each.
- Differences from the backtest: it let trades with no data pass, the engine skips them; the backtest summed
  one-minute bars including pre-market, the engine uses daily bars; option volume could be checked for January to
  October only.

Read: the direction of each filter is steady across the year, so they are not pure noise. The size of the effect and
the dollar figures are not reliable, because the exit, the event skip and these cut-offs were all chosen on this one
year. Days after 2026-12-19 are the test.

## The settings chosen on 2026-12-19, and how they did

The operator set: 3-to-1 target (+90%), 25% trailing stop after the target, −30% stop, 4% position size, safety veto
only. The table in "What it is" shows these. Sections further down that describe the two-signal gate, the 2-to-1
target and 5% size are kept as the record of what was tested before.

| These settings | New days, 2 Jan – 22 Oct | 23 Oct – 18 Dec | Both |
|---|---|---|---|
| Triggers / vetoed / taken | 767 / 5 / 762 | 225 / 23 / 202 | 992 / 28 / 964 |
| Days | 201 | 38 | 239 |
| Average per trade | +1.4% | +14.4% | +4.1% |
| 95% range of the average | −3.7% to +6.7% | +2.0% to +29.4% | −0.8% to +9.4% |
| Median trade | −30.3% | −10.0% | −30.2% |
| Trades that made money | 34% | 42% | 36% |
| Stopped at −30% | 55% | 46% | 53% |
| Reached the target (their average) | 16% (+101%) | 20% (+122%) | 17% (+106%) |
| Current exit, same trades | −0.4% | +5.1% | +0.8% |
| This rule minus current (95% range) | +1.8 (−1.3 to +5.0) | +9.3 (+2.4 to +17.0) | +3.4 (+0.5 to +6.3) |
| $100,000 at 4% per trade, end | $111,265 | $275,482 | $306,515 |
| Lowest account total | $81,382 | $91,262 | $81,382 |
| Largest fall from a peak | −41.0% | −25.7% | −41.0% |
| Current exit: end / largest fall | $77,224 / −40.0% | $140,833 / −29.4% | $108,758 / −40.0% |

How to read this:

- **The settings were picked while looking at the October to December trades**, so that column is not a test. The
  new-days column is the test, and there the average (+1.4%) is not distinguishable from zero.
- **Most of the combined result comes from 38 days.** Of the +$206,515 combined gain, the new 201 days contribute about
  $11,000 when run alone.
- **The trades the engine actually took from June to October point the other way**: 91 trades, −10.5% per trade under
  this rule against +0.8% realized (difference −11.3, 95% range −17.0 to −6.2). Those days are inside the new-days
  column, where every list trigger is priced from trade bars; the engine's own fills on its own selection did worse.
- **Up to eight trades opened on one day.** At 4% each that is 32% of the account in options at once.
- **On new days the veto checks only the $0.20 minimum**, because those days have no bid and ask.

## Check on new days: 2 January to 22 October 2026

The daily lists for these days were supplied by hand on 2026-12-19 and were not used in any earlier test. Of 1,590 ideas,
782 crossed their level and 767 could be priced; they fall on 201 days.

| −30% stop, 25% trail, no filter | 2-to-1 target | 3-to-1 target | Current exit |
|---|---|---|---|
| Average per trade | +0.7% | +1.2% | −0.6% |
| 95% range of the average | −3.9% to +5.6% | −3.9% to +6.5% | |
| Median trade | −30.2% | −30.3% | −7.0% |
| Trades that made money | 37% | 34% | |
| Reached the target | 24% | 16% | |
| $100,000 at 5% per trade, end | $87,252 | $95,766 | $64,033 |
| Largest fall from a peak | −47.5% | −49.1% | −51.6% |

- **Exit rule against the current exit:** +1.4 points per trade at 2-to-1 (95% range −1.1 to +4.0), +1.8 at 3-to-1
  (−1.2 to +5.0). Both ranges include zero.
- **Two-signal gate:** 143 trades on 88 days averaged +1.2%; the trades it skipped averaged +0.6%. The difference is
  +0.6 points (95% range −11.6 to +13.7). The October to December difference of +36.8 did not repeat.
- **Safety veto:** only the $0.20 minimum could be applied (5 trades). The spread check needs bid and ask, which these
  days do not have.
- **Size:** at 5% per trade the account fell by almost half from a peak under every version.

How these days were priced: the stock's first one-minute close across the level between 09:30 and 15:00 ET sets the
entry time. The contract is the listed strike in that week's last expiry. Prices are one-minute option trade bars from
Alpaca: entry at the first trade within three minutes of the crossing plus 0.61%, exits at each minute's last trade
minus 0.61%. There are no quotes for these days, so thin contracts are probably flattered. Nine contracts had no price
data and six had no trade within three minutes; those fifteen are left out.

**What this meant for the proposal.** The evidence did not support the two-signal gate, so it was dropped. The exit
was the better of the two on these days by a small margin that could be chance. The 5% size produced falls near 50%
on a rule that broke even; the size was lowered to 4%.

## What it is

An entry filter, exit rule and position size for the watchlist option triggers (`watchlist-trigger-v1`). The trigger is
unchanged: the engine buys the listed contract when the stock crosses the listed level. The filter decides whether that
trigger is taken.

| Part | Rule |
|---|---|
| Entry filter | Five checks, any of which skips the trigger: event day; company not on the large-company list; stock under $1 billion a day; spread over 10% of the ask or ask under $0.20 (the safety veto); option under 500 contracts today. The two-signal gate is dropped (it failed on new days) |
| Position size | 5% of account cash per trade in the engine since settings version 14 (4% before). The backtest used 4% of the account total at the start of each day |
| Stop | Sell everything if the option's bid falls 30% below the entry price |
| Target | +90% (three times the stop distance). Reaching it sells nothing |
| After the target | Sell everything when the bid falls 25% below its highest value since the target was reached |
| End of day | Sell everything at 15:30 ET |
| Time stop | None |

## How it differs from the current exit

| | Current | This rule |
|---|---|---|
| At +60% | Sell half, move the stop to breakeven | Nothing happens |
| At +90% | (already trailing the remaining half) | Sell nothing; the trailing stop starts |
| Trail | 30% below the peak, on the remaining half | 25% below the peak, on the whole position |
| No-progress stop | Exit after 45 minutes | Removed |
| Stop before the target | −30% | −30% |
| End of day | 15:30 ET | 15:30 ET |

## Entry filter

The idea is borrowed from the PumpGrok repository: score each candidate with a few bounded checks, let code make the
decision, and let a safety check veto regardless of the score. Six variants were tested (section "Filters that were tested").
Two were kept at the time; the gate was later dropped, so only the veto runs. The event-day skip and the size and
volume filters were added afterwards and have their own sections above.

### 1. Safety veto

Skip the trigger if, at the moment the level is crossed, either is true:

- the option's bid-ask spread is more than 10% of the ask, or
- the ask is below $0.20.

Reason: the position is bought at the ask and sold at the bid, so a wide spread is a loss taken at entry, and a −30% stop
sits inside the spread.

### 2. Two-signal gate (tested, then dropped; not running)

Take the trigger only if both hold:

| Signal | Definition | Computed when |
|---|---|---|
| The list leans the same way | Among that day's single-name items listed on one side only, count calls as +1 and puts as −1 and average. A call item passes when the average is zero or positive; a put item passes when it is zero or negative. SPY, QQQ and IWM are left out of the average because they are listed on both sides | Once, when the list is posted |
| Opening volume is unusual | The stock's volume in the first five minutes (09:30–09:35 ET) is at least 1.25 times its average first-five-minute volume over the previous 14 sessions | At 09:35 ET |

If either number cannot be computed, the trigger is skipped. Missing information counts against a trade, never as neutral.
In the test window every item had volume history, so this rule changed nothing there.

Note: some triggers fire before 09:35. The test used the full first-five-minute volume for those, which is a few minutes
of look-ahead. A live version must either wait until 09:35 or use volume to date.

### Result of the filter with this exit (Oct–Dec 2026, 225 level-entry triggers)

| Group | Trades | Days | Average per trade | Typical trade | Winners | $100k at 5%: end | Lowest | Largest fall |
|---|---|---|---|---|---|---|---|---|
| No filter | 225 | 38 | +9.3% | −10.1% | 42% | $228k | $84k | −39.9% |
| Veto only | 202 | 37 | +12.2% | −8.4% | 44% | $277k | $89k | −35.1% |
| Gate only | 33 | 14 | +40.8% | +18.3% | 55% | $180k | $97k | −8.2% |
| **Veto and gate (proposed)** | **28** | **13** | **+46.7%** | **+12.2%** | **54%** | **$177k** | **$97k** | **−6.7%** |

- The veto passed its test: skipped trades averaged −16.0%, a gap of +28.2 points (95% range +10.1 to +46.1), in both halves of the window.
- The gate did not pass: the gap to skipped trades is +36.8 points with a range of −5.8 to +86.3. It was positive in both halves (+57.9% and +20.2%) and is +22.4% without 5 November.
- The filter takes about one trigger in eight. It ended lower than no filter over these 38 days and fell much less along the way.
- The dollar figures cover only Oct–Dec, the period in which this exit did well. They are not an expected result.

### Why the volume signal is taken seriously

Raising the volume threshold raised the result at every step (list lean agreeing in all rows):

| Opening volume against normal | Trades | Average per trade | Winners |
|---|---|---|---|
| 0.75 times or more | 112 | +14.9% | 47% |
| 1.0 times or more | 62 | +22.1% | 48% |
| 1.25 times or more (chosen) | 33 | +40.8% | 55% |
| 1.5 times or more | 21 | +47.5% | 62% |
| 2.0 times or more | 13 | +55.7% | 69% |

It also separated trades in the other period. The Jun–Oct trades have no stored lists, so only volume can be checked there:

| Jun–Oct trades actually taken | Trades | Current exit (realized) | This exit |
|---|---|---|---|
| Opening volume 1.0 times or more | 40 | +10.5% | −1.1% |
| Opening volume below 1.0 times | 51 | −6.8% | −16.6% |

The threshold stays at 1.25. Choosing 1.5 or 2.0 because it scored highest would be fitting to 13–21 trades.

## Worked examples

Prices are recorded bid and ask quotes. Entry is at the ask, exit at the bid. Dollar amounts assume a $100,000 account, so
5% is $5,000 per trade, rounded down to whole contracts. "News" is what was published before the open that day, from
Alpaca's news feed, Google News and the mirrored Discord chat; it is summarised here, not quoted. "Claude's read" is the
blind pre-open score from test 27t (0 to 1 for the up case and the down case).

### Example 1: SPY call, 17 December 2026 — target reached, held to the close (+258%)

| | |
|---|---|
| Listed idea | SPY above 706.00, 707 call expiring 18 December |
| Filter | Opening volume 2.36 times normal; every one-sided single name on the list was a call. Spread 1.0% |
| Entry | 09:31 ET, bid $2.98 / ask $3.01. 16 contracts, $4,816 |
| +60% target ($4.82) | Reached 09:47 |
| Highest bid | $11.28. Trailing stop at $8.46 was never touched |
| Exit | 15:30 ET close, bid $10.77. Proceeds $17,232, profit $12,416 |
| Under the current exit | Half would have been sold at about +60% and the rest trailed or timed out |

News before the open: the previous day was reported as the market's strongest in weeks, led by AI chip stocks (AP,
Reuters, Bloomberg), alongside several cautionary pieces about valuations. Chat was bullish and the watchlist author had
bought a SPY call swing at the prior close; Micron's earnings were pending. Claude's read: up 0.5, down 0.2.

### Example 2: NVDA put, 5 November 2026 — target reached, trailing stop exit (+186%)

| | |
|---|---|
| Listed idea | NVDA below 194.00, 190 put expiring 6 November |
| Filter | Opening volume 2.04 times normal; every one-sided single name on the list was a put. Spread 0.6% |
| Entry | 09:34 ET, bid $1.79 / ask $1.80. 27 contracts, $4,860 |
| +60% target ($2.88) | Reached 09:48 |
| Highest bid | $7.10, which put the trailing stop at $5.33 |
| Exit | 10:31 ET, bid $5.15. Proceeds $13,905, profit $9,045 |

News before the open: reports over the prior two days that Nvidia was requiring cloud clients to limit business with
Chinese customers and faced supply constraints on Chinese chip orders; a Barron's piece on a data-center crackdown; a
price-target cut from Melius earlier in the week; a note that the stock had failed to hold premarket gains the day before.
Claude's read: up 0.25, down 0.30. The news read was lukewarm; the list's all-put lean and the volume were what marked it.
Five trades passed the filter this day and averaged +143%, so this day carries a large share of the result.

### Example 3: MU call, 11 November 2026 — a higher-priced contract (+96%)

| | |
|---|---|
| Listed idea | MU above 782.00, 800 call expiring 13 November |
| Filter | Opening volume 1.28 times normal, just over the bar; list lean all calls. Spread 1.1% |
| Entry | 09:51 ET, bid $14.10 / ask $14.25. 3 contracts, $4,275 |
| +60% target ($22.80) | Reached 10:27 |
| Highest bid | $37.40, which put the trailing stop at $28.05 |
| Exit | 15:11 ET, bid $27.95. Proceeds $8,385, profit $4,110 |

News before the open: Micron had fallen sharply over the prior weeks; coverage was split between "buy the dip" calls
(Goldman Sachs, Bank of America's longer-term view) and its removal from a Bank of America top list; Micron was reported
to be taking part in the Anthropic IPO; the prior day's inflation report was hot. Claude's read: up 0.3, down 0.2.

### Example 4: QQQ put, 25 November 2026 — everything agreed and it lost (−31%)

| | |
|---|---|
| Listed idea | QQQ below 612.00, 610 put expiring 27 November |
| Filter | Opening volume 1.32 times normal; list lean all puts. Spread 1.0% |
| Entry | 09:35 ET, bid $7.09 / ask $7.16. 6 contracts, $4,296 |
| +60% target ($11.46) | Not reached |
| Exit | 10:00 ET, stop at −30%, bid $4.94. Proceeds $2,964, loss $1,332 |

News before the open: the prior day was a tech sell-off, with Nvidia and AMD each down about 9% and the S&P 500 reported
to have entered a correction; chat noted that QQQ had given back its recent rally and that futures were weak. Claude's
read: up 0.2, down 0.5. The filter, the news and the model all pointed down; the index bounced and the stop was hit in 25
minutes. Three trades passed the filter this day and all three were stopped.

### Example 5: AAPL same-day call, 18 December 2026 — stopped, then the contract ran (−40%)

| | |
|---|---|
| Listed idea | AAPL above 331.00, 332.50 call expiring the same day |
| Filter | Opening volume 5.80 times normal; list lean all calls. Spread 5.3% |
| Entry | 09:30 ET, bid $0.54 / ask $0.57. 87 contracts, $4,959 |
| Exit | 09:34 ET, stop at −30%, bid $0.34. Proceeds $2,958, loss $2,001 |
| Afterwards | The same contract's bid later reached $5.80 that day |

News before the open: an $8.5 billion Apple–Micron agreement for US-made memory two days earlier, on which Apple had
risen the prior day; a report of new iOS malware; otherwise routine items. Claude's read: up 0.3, down 0.3. This is the
cost of a fixed stop on a cheap same-day option: a 20-cent move takes it out, and the rule does not re-enter.

### Example 6: RDDT call, 18 December 2026 — blocked by the veto (would have been −68%)

| | |
|---|---|
| Listed idea | RDDT above 106.50, 110 call expiring the same day |
| Gate | Passed: opening volume 9.14 times normal; list lean all calls |
| Veto | Bid $0.42 / ask $0.77, a spread of 45%. Blocked |
| If taken | Bought at $0.77, stopped three minutes later at $0.25 |

News before the open: thin. An analyst price-target reset two days earlier and one chart comment in chat. Claude's read:
up 0.35, down 0.2. Buying at $0.77 a contract whose bid is $0.42 starts the trade 45% down, below the stop.

### Example 7: HOOD put, 29 October 2026 — skipped by the gate (would have been −31%)

Listed idea: HOOD below 89.00, 88 put expiring 30 October. Opening volume was 0.66 times normal, so the gate skipped it.
Taken, it would have been bought at $1.04 at 09:38 and stopped at $0.72 three minutes later.

## All 28 trades the filter took

| Date | Contract | In | Ask | Target hit | Out | Bid | Exit | Result | Vol × |
|---|---|---|---|---|---|---|---|---|---|
| 10-26 | TSLA 390C 10/30 | 09:38 | 8.95 | — | 15:29 | 9.50 | close | +6.2% | 2.08 |
| 10-29 | SPY 766P 10/30 | 09:35 | 2.08 | — | 10:02 | 1.42 | stop | −31.7% | 1.89 |
| 10-29 | QQQ 714P 10/30 | 09:32 | 5.24 | — | 10:02 | 3.54 | stop | −32.4% | 1.39 |
| 10-30 | QQQ 688P 10/30 | 12:51 | 1.02 | 13:36 | 14:56 | 3.30 | trail | +223.5% | 1.78 |
| 10-30 | NVDA 205P 10/30 | 09:32 | 0.92 | — | 09:38 | 0.58 | stop | −37.0% | 1.39 |
| 10-30 | SPY 755P 10/30 | 10:17 | 0.68 | — | 10:38 | 0.40 | stop | −41.2% | 1.65 |
| 11-02 | TSM 405P 11/06 | 09:36 | 7.00 | 14:48 | 15:30 | 11.00 | close | +57.1% | 1.30 |
| 11-04 | SPY 766C 11/06 | 09:37 | 4.16 | — | 15:30 | 4.92 | close | +18.3% | 1.56 |
| 11-04 | AMZN 265C 11/06 | 09:33 | 5.00 | — | 15:30 | 4.95 | close | −1.0% | 3.56 |
| 11-04 | META 640C 11/06 | 09:31 | 7.20 | — | 11:26 | 4.70 | stop | −34.7% | 1.88 |
| 11-05 | SPCX 127P 11/06 | 09:31 | 1.34 | 09:40 | 10:35 | 4.05 | trail | +202.2% | 1.41 |
| 11-05 | NVDA 190P 11/06 | 09:34 | 1.80 | 09:48 | 10:31 | 5.15 | trail | +186.1% | 2.04 |
| 11-05 | PLTR 160P 11/06 | 09:33 | 2.32 | 09:40 | 11:09 | 5.75 | trail | +147.8% | 1.55 |
| 11-05 | AMD 440P 11/06 | 09:31 | 8.60 | 09:37 | 11:24 | 18.75 | trail | +118.0% | 2.45 |
| 11-05 | DELL 330P 11/06 | 09:48 | 6.80 | 10:22 | 11:13 | 11.10 | trail | +63.2% | 2.32 |
| 11-11 | MU 800C 11/13 | 09:51 | 14.25 | 10:27 | 15:11 | 27.95 | trail | +96.1% | 1.28 |
| 11-25 | QQQ 610P 11/27 | 09:35 | 7.16 | — | 10:00 | 4.94 | stop | −31.0% | 1.32 |
| 11-25 | MU 545P 11/27 | 09:41 | 13.05 | — | 09:56 | 8.60 | stop | −34.1% | 1.36 |
| 11-25 | SPY 697P 11/27 | 09:40 | 6.58 | — | 09:58 | 4.04 | stop | −38.6% | 1.28 |
| 11-30 | TSLA 420C 12/04 | 09:31 | 6.70 | — | 09:53 | 4.60 | stop | −31.3% | 1.91 |
| 12-09 | MU 700C 12/11 | 09:36 | 27.00 | 10:22 | 14:31 | 35.80 | trail | +32.6% | 1.27 |
| 12-14 | SPCX 150C 12/18 | 09:36 | 3.55 | — | 10:13 | 2.40 | stop | −32.4% | 1.37 |
| 12-17 | SPY 707C 12/18 | 09:31 | 3.01 | 09:47 | 15:31 | 10.77 | close | +257.8% | 2.36 |
| 12-17 | QQQ 655C 12/18 | 09:33 | 4.23 | 09:56 | 15:31 | 12.60 | close | +197.9% | 1.29 |
| 12-18 | AMZN 265C 12/18 | 10:10 | 0.50 | 10:23 | 10:34 | 0.83 | trail | +66.0% | 3.88 |
| 12-18 | SPY 719C 12/18 | 09:39 | 1.27 | 09:46 | 09:55 | 1.54 | trail | +21.3% | 1.84 |
| 12-18 | QQQ 667C 12/18 | 09:30 | 2.13 | 09:50 | 09:55 | 2.10 | trail | −1.4% | 2.02 |
| 12-18 | AAPL 332.5C 12/18 | 09:30 | 0.57 | — | 09:34 | 0.34 | stop | −40.4% | 5.80 |

Fifteen of the 28 made money. Fourteen reached the +60% target; eleven of those finished above +50%, two finished with
smaller gains, and one (QQQ on 18 December) gave the whole gain back to the trail. Eleven were stopped at about −30% to −41%.

## Filters that were tested

Each was tested alone on the 225 Oct–Dec level-entry triggers with this exit.

| Filter | Trades taken | Taken | Skipped | Gap (95% range) | Kept |
|---|---|---|---|---|---|
| Safety veto | 202 | +12.2% | −16.0% | +28.2 (+10.1 to +46.1) | Yes |
| Two-signal gate | 33 | +40.8% | +3.9% | +36.8 (−5.8 to +86.3) | Yes, as unproven |
| Four-part weighted score at 0.65 or above | 124 | +15.1% | +2.3% | +12.8 (−11.6 to +36.1) | No. Two of its four parts added nothing |
| Claude's pre-open read of news and chat, 0.30 or above | 138 | +14.1% | +1.7% | +12.4 (−4.4 to +31.3) | No. No relation to results in test 27t |
| Missing data counts against | 33 | same as the gate | | | Yes, as a design rule; no effect in this data |
| Momentum entry in place of the level cross | 298 | +6.8% | | +4.4 against level entry (−1.2 to +10.3) | No. A different entry, and an earlier test pointed the other way |

Adding the news read, the weighted score or a market-direction check on top of the gate changed the result by less than
the noise. About 25 combinations were tried on this one window.

## Backtest (exit rule alone, no filter)

Simulated on recorded option quotes, buying at the ask and selling at the bid. Commissions and fees are not included.

### Per trade

| Trades | This rule, average per trade | Typical trade | Current rule | Difference (95% range) |
|---|---|---|---|---|
| Jun–Oct 2026, trades actually taken (91) | −9.8% | −30.7% | +0.8% | −10.6 (−15.7 to −5.5) |
| Oct–Dec 2026, every list trigger (225) | +9.3% | −10.1% | +2.9% | +6.4 (+0.4 to +13.1) |
| Both periods together (316) | +3.8% | −30.1% | +2.3% | +1.5 (−3.3 to +6.8) |
| Same-day SPY and QQQ, Oct–Dec (105) | +6.1% | −33.1% | +3.1% | +2.9 (−3.7 to +12.2) |

- The target was reached on 14% of Jun–Oct trades and 29% of Oct–Dec trades. Trades that reached it finished +82% to +93% on average.
- Between 23% and 42% of trades made money, depending on the sample.
- Over both periods together the rule is not distinguishable from the current rule. It was better in Oct–Dec and worse in Jun–Oct.

### $100,000 account, 24 June to 18 December 2026

| Size per trade | This rule: end | This rule: lowest | Largest fall from a peak | Current rule: end | Current rule: lowest |
|---|---|---|---|---|---|
| 1% | $111,618 | $88,339 | −12.8% | $106,958 | $97,836 |
| 2% | $122,005 | $77,814 | −24.2% | $113,041 | $95,532 |
| **5% (chosen)** | **$142,284** | **$52,250** | **−50.9%** | $124,906 | $87,927 |

At 5% the simulated account fell to about half its starting value by late October before recovering. Most of the gain came in
three weeks of November and on one day in December.

## Known limits of the evidence

- **The gate failed its first check on new days.** See "Check on new days" at the top: +0.6 points on 143 trades, against +36.8 on the 33 trades it was chosen on.
- **The gate rests on 33 trades over 14 days.** Two days (5 November and 17 December) supply much of its result. It has not passed a formal test.
- **The filter was tested only on Oct–Dec.** Only its volume half could be checked on Jun–Oct, where this exit still lost money on the high-volume trades (−1.1%).
- **The filter was chosen after looking.** It is the best-looking of several variants on one window, so part of its result is selection.

- **One good period, one bad period.** The result depends on which kind of period comes next, and that cannot be known in advance.
- **Many rules were tried on the same trades.** This is one of more than thirty exit rules tested on these samples, so some look good by chance.
- **Oct–Dec uses every trigger.** The engine would have taken fewer trades than the 225 simulated, because of its caps.
- **Concurrent exposure.** Up to nine trades opened on one day in the data. At 5% each that is 45% of the account in options at once.
- **Quote spacing.** Oct–Dec quotes are snapshots about 104 seconds apart, so stops and trails are checked at that spacing, not continuously.
- **Every part was chosen on one year.** The exit, the event-day skip and the three filter cut-offs were all picked on 2026 trades. Splitting that year in half is not an independent test, because the choices were made after seeing all of it.
- **The company list is from memory.** No market-cap data was used, and it will go stale as names are added to the watchlist.
- **Backtest and engine check the filters differently.** The backtest let a trade with no volume data pass; the engine skips it. The engine will take fewer trades than the 646 simulated.
- **The live volume reads are untested.** See "Size and volume filters".

## Before this could go to a real-money account

State on 2026-12-19:

| Item | State |
|---|---|
| Run it on `staging_paper` | Done 2026-12-19. It replaced the old rule; the two do not run side by side. |
| Sizing against the caps | Done for paper: 5% of cash since settings version 14, caps loosened (see "Where it is running"). |
| Engine: target with no partial sale, 25% trail on the whole position, no time stop | Done, #1112. |
| Spread and minimum-premium check at entry | Done, #1112. |
| Event-day skip | Done: built (#1113, #1115) and set on `staging_paper`. |
| Size and volume filters | Done: built (#1117) and set on `staging_paper` (settings version 10). |
| First live session with the new volume reads | Open. Check the audit log after the open on 2026-12-21 for `_unavailable` details. |
| Extend `econ-release-dates.txt` before 2027-10-31, and check its 2027 dates against the published calendars | Open. |
| Keep `large-cap-tickers.txt` current | Open, by hand. |
| Forward test `watchlist-forward-v1` | Ended by the operator on 2026-12-19. |
| A cap on trades per day or total open exposure | Open. Today only the general caps apply. |
| Log the gate's two signals for every trigger | Open, not built. |
| Evidence on days after 2026-12-19 | Open. Nothing here supports real money yet. |

## Reproduce

New days (27w): `python3 code/c_triggers.py` then `python3 code/c_build.py` in `~/research/watchlist-ai/r27/`, with the lists in `qc/watchlist_posts.txt`. The same days are in `orchestrator.watchlist_daily`, marked `manual-backfill-2026-12-19`.

- Plan and hash: `PREREG27u.md`, `PREREG27.sha256`
- Per-trade results: `code/score_trail.py` → `stdout_trail.txt`
- Account simulation: `code/equity.py`; chart at 2% sizing: `equity_100k.html`
- Event days (27x): recorded in `RESULT.md` section 27x. It was run as a one-off; no script was saved for it.
- Size and volume filters (27y): `code/score_liquidity.py` → `stdout_liquidity.txt`
- Curve-fitting checks (27z): `code/overfit_check.py` → `stdout_overfit.txt`
- All sections in order, with each result as it was found: `RESULT.md`
- Interactive tester with the entry filters as checkboxes: https://claude.ai/artifact/J1XMYtRe5CC87tLXSe39bb
- Filters: `PREREG27v.md`, `code/score_addons.py` → `stdout_addons.txt`; gate breakdown `code/score_b.py` → `stdout_b.txt`
- Per-trade detail for the examples: `data/gate_examples.csv`; pre-open news and chat per day: `data/llm_in/`; Claude's scores: `data/llm_out/`

This document records measurements and a proposed rule. It is not investment advice.
