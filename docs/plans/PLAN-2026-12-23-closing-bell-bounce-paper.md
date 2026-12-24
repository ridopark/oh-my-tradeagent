# PLAN 2026-12-23 — Closing Bell Bounce, paper only

Status: phases 1 and 2 approved by the operator on 2026-12-23. Paper account: `staging_paper` (operator decision).
Strategy id: `closing-bell-bounce-v1`. Tenant: `staging_paper` only.

## Goal
Run the Closing Bell Bounce page's default rules automatically with paper orders, and record enough to answer two questions:
1. Does the live engine pick the same trades as the page's rules?
2. How far are real 2:55 PM and 8:45 AM quotes from the prices the backtest assumed?

It is not meant to prove the strategy is profitable. The page shows 150 trades in almost three years, about four a month.

## The rules (all times Central; frozen as constants in code)
| Rule | Value |
|---|---|
| Check and buy | 2:55 PM |
| Calls, SPY and QQQ | fund above yesterday's close AND below its 10-day average |
| Puts, SPY only | fund down at least 0.575% AND above its 10-day average |
| 10-day average | exponential, through yesterday's close (today is not in it) |
| Expiry | first trading day at least 4 calendar days out |
| Contract | option priced closest to 0.20% of the fund's price |
| Size | 8% of account equity per trade; half when yesterday's VIX close is above 22 |
| Most contracts | 100 SPY, 50 QQQ |
| No trade | Fed, inflation (CPI) and jobs days; early-close days |
| Sell | everything at 8:45 AM the next trading day; no target, no stop |

Rule numbers are constants, not settings, so they can't drift during the test. A rule change is a `-v2`. Backtest figure to compare
with (100/50 contract limits on): $100,000 -> $556,595, worst fall -11%. The $1,730,721 figure has no contract limits.

## What exists and is reused
- Daily schedule per (tenant, strategy), created and reaped from config: pattern in `CondorScheduleBootstrapper`.
- `EventDayActivities.scheduledEventReason` (Fed, CPI, jobs; fails closed past the last covered date, 2027-10-31).
- Early-close rule: `CondorDayActivitiesImpl.isHalfDay`. Trading days: `MarketCalendarActivity.tradingDays`.
- `MarketDataProvider`: daily bars, `snapshotEquityPrice`, `optionExpirations`, `optionChainQuotes`.
- `RiskActivitiesImpl.runStrategyAgnosticGates` (kill switches, max positions), `Sizing`, `ExecActivities`, `PositionWorkflow`.
- Bounded limit, then market order after N seconds, for scheduled sells (`exit_market_fallback_secs`).

## Settings (only two new schema fields)
- `bounce_entry_et` (HH:MM ET, null = off): creates the schedule. Paper broker targets only, enforced in code.
- `next_session_exit_et` (HH:MM ET, null = off): sell time on the next trading day.
Existing fields used: `enabled`, `capital_source=account_equity`, `capital_weight=0.08`, `max_positions=2`, `min_contracts=1`,
`max_contracts=100`, `skip_event_days=true`, `eod_force_flatten=false`, `exit_market_fallback_secs=60`.
The QQQ limit of 50 is a constant. The schema change regenerates three artifacts (Java, Python, dashboard manifest).

## Phase 1 — signal, recorded only, no orders
- market-data: new `BounceMarketActivity.snapshot(symbol, side)` -> price now, yesterday's close, the average, expiry, and the chosen
  contract with bid, ask and quote time. Missing or stale data returns a reason; it never throws.
- market-data: yesterday's VIX close from Cboe's public daily history file. Alpaca has no VIX. If it is missing or not from the last
  trading day: half size, and say so in the audit.
- orchestrator: a pure `BounceRules` class, `BounceSessionWorkflow` and its schedule. Starts one minute early, waits for 2:55:00 PM.
- Every day writes one `BounceDecision` audit row per fund: inputs, answer, and reason when there is no trade.
- On signal days, also record the contract's bid and ask at 2:55, 2:57 and 2:59 PM, and at 8:45 AM the next trading day.
Success:
- [ ] `BounceRules` reproduces the page's 156 signal days exactly from a fixture exported from round 54 (150 became trades; on 6 no option traded).
- [ ] Event days, early closes, holidays, missing quote, stale quote and missing VIX each have a test.
- [ ] The first live day writes rows for SPY and QQQ, and re-running the page's rules on that day gives the same answer.
Stop if: any fixture trade differs and the reason is not understood.

## Phase 2 — next-morning sale in PositionWorkflow
- Add `next_session_exit_et` to `PositionWorkflowInput`. Arm a timer for that time on the next trading day; reason `next_session`.
- Version-gated and armed only when the field is set, so copytrade and watchlist positions replay unchanged.
- Carry it through continue-as-new, and set it in `AdoptionWorkflowImpl`.
- If the time has already passed (outage, late restart): sell at once if the market is open, otherwise at the next open. Other timers
  skip a time that has passed; this one must not.
- Adopted lots: the strategy only buys after 2:55 PM, so a lot adopted before then on any day is from an earlier session and is due.
- The existing expiry close-out stays as the backstop.
Success:
- [ ] Tests: Friday to Monday, holiday, early-close next day, restart after 8:45 AM, continue-as-new overnight, adopted lot,
      partial fill then market order.
- [ ] Existing replay fixtures pass, and one is shown to fail when the version gate is removed.
Stop if: any existing PositionWorkflow history needs re-recording.

## Phase 3 — paper orders
- When the rule says buy: risk gates, size, contract limit, then a limit order at the ask.
- Not filled after 60 seconds: one re-price to the current ask, at most 10% above the first price. Cancel what is left at 2:59 PM.
  Book partial fills and any fill that lands during the cancel.
- Start `PositionWorkflow` with `next_session_exit_et`.
- Skip a trade when the account already holds the same contract. Copytrade and the watchlist share this paper account, and two
  strategies owning one contract confuses position matching.
- Refuse any broker target that does not end in `-paper`.
Success:
- [ ] Tests: no fill, partial fill, fill during cancel, re-run on the same day places no second order, live target refused.
- [ ] First paper trade: bought between 2:55 and 2:59 PM, held overnight, sold just after 8:45 AM, no leftover position.
Stop if: a position is still open 15 minutes after the sell time. Set `enabled=false` and sell it by hand.

## Phase 4 — see it on /live, and compare
- /live: today's check per fund (move, average, VIX, decision, reason) and the overnight position with its planned sell time.
- A read-only script lists each trade: engine vs page rule, paper fill vs bid and ask, and the result both ways.

## Ship order
Phases 1 and 2 are independent. Phase 3 needs both deployed. Phase 4 can follow at any time. market-data deploys before the
orchestrator that calls it. Settings are written to `staging_paper` only after the code that reads them is running.
Each phase is one PR; the operator approves each deploy.

## Before the first paper order
Write and tag a short PREREG: rules above, first day counted, what is measured, and one look after 30 trades (about seven months).
Until then only errors are checked, not whether it is winning. Live money needs a separate plan, the QuantConnect exam passed, and
its own account.

## Risks
- Paper fills are kinder than real ones. The judged result uses recorded quotes: buy at the ask, sell at the bid.
- A bad morning here can trip `staging_paper`'s account loss limit and close copytrade and watchlist paper trades too (up to 16% of
  the account is held overnight). A separate paper account would avoid this.
- The backtest is very sensitive to timing: buying at 2:50 PM instead of 2:55 PM gave $666,895 instead of $1,730,721 (no limits).
- Watchlist and copytrade trades change account equity, so bet sizes will not match the page. Compare percent per trade, not dollars.

## Not in this plan
Live accounts, alerts with a Buy button, TQQQ, QQQ puts, changing the rules from /config.
