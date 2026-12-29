# PLAN — 2026-12-29 bounce-v2-rules

Branch `feat/bounce-v2-rules`, base `6536db16`. One PR. Code read at that commit; page code read at
`/home/ridopark/src/closing-bell-bounce` (app_core.js, app_ui.js, mk.py, settings/) and `/home/ridopark/research/watchlist-ai/r61`
(PREREG61.md, RESULT.md, pick61.py, grid61.py, pack61.py, earn61.py).

## Goal

`staging_paper` / `closing-bell-bounce-v1` trades the page's current rules: nine symbols (SPY, QQQ and the Magnificent 7) for calls,
SPY and QQQ only for puts, with the page's move thresholds, VIX rule, per-stock option price target, weekly stock expiry, earnings
skip, 4 % of equity a trade and no daily limit. The strategy id stays. v1's forward test ends without a verdict (0 counted trades);
v2 gets its own PREREG, tag and start date. Live tenants are untouched.

**Done when:**
- `mvn -pl services/orchestrator test -Dtest='BounceRulesTest,BounceSessionWorkflowImplTest,BounceSessionWorkflowImplReplayTest,BounceEntryWorkflowImplTest,EventDayActivitiesImplTest'`
  is green, and BOTH replay fixtures (`bounce-session-pre-orders-history.json`, new `bounce-session-v1-orders-history.json`) are shown to
  FAIL with a non-determinism error when the `bounce-rules-v2` marker read is bypassed (output pasted in the PR body).
- A `BounceSessionWorkflowImplTest` run with the v2 marker and nine mocked snapshots writes nine `BounceDecision` rows in one session,
  all nine `underlying` reads are scheduled before any completes (parallel), and one symbol's `underlying` throwing leaves the other
  eight rows intact.
- `grep -n "ExecActivities\|OrderIntent\|placeOrder" services/orchestrator/src/main/java/com/ohmytradeagent/orchestrator/workflows/BounceSessionWorkflowImpl.java` prints nothing.
- `grep -n "adjustment" services/market-data/src/main/java/com/ohmytradeagent/marketdata/provider/alpaca/AlpacaMarketData.java` shows
  `split` on the `dailyCloses` request and `raw` elsewhere, and `BounceMarketActivityImplTest` has a test where linear and log distance
  disagree and the log-closest contract is picked.
- `scripts/data/earnings-dates.txt` exists, parses, and `EventDayActivitiesImplTest` proves a stock with no `through` line or a date past
  it is reported as `earnings_unknown` / `earnings_calendar_expired`, never as "no earnings".
- `mvn -pl services/tenant-dashboard-bff test` and `cd dashboard && npm run typecheck && npm run lint && npm run test:lib` green; `/api/bounce`
  carries `rule_signal`, `ratio`, `target_premium` per fund; every new reason code has plain-words text.
- `docs/plans/PREREG-2026-12-29-closing-bell-bounce-paper-v2.md` exists; `PREREG-2026-12-24-...-v1.md` carries a "superseded" line.
- `BounceRules.java:10-11` no longer says a rule change needs a `-v2` strategy id.
- The PR body carries the operator runbook: deploy order and window, tag, earnings-file check, the exact compare-and-swap from version 3,
  STOP rules, rollback.

## Non-goals

- No live tenant, no TQQQ, no stock puts, no daily limit, no rule values in `/config` (constants in `BounceRules`), no new strategy id.
- No change to `BounceEntryWorkflowImpl`'s order/settle/book logic, `PositionWorkflowImpl`, `AdoptionWorkflowImpl`, `NextSessionExit`,
  `RiskActivitiesImpl`, `BounceScheduleBootstrapper`, any exec or condor class, or any schema (no new `StrategyConfig` field).
- No removal of the v1 code paths in this PR: they are kept behind the version marker for sessions in flight at deploy time and deleted in a
  follow-up PR once no v1 history is running (see Repo gates).
- No earnings dates invented by the builder: the file ships with the format, the seven symbols and `through` lines the operator must set.
- No DB write, no tag, no deploy in the PR itself.

## Spec

### Problem Statement
The paper strategy trades the v1 rules (SPY/QQQ calls on any up move, SPY puts at 0.575 %, 8 % a trade, half size above VIX 22). The
operator has moved the page to a wider rule set (nine symbols for calls, 0.15 % / 0.25 % moves, per-stock price targets, weekly stock
expiries, earnings skip, VIX half-below-13 for calls and skip-above-19 for puts, 4 % a trade) and wants the paper account to trade that,
under the same strategy id. v1's forward test has 0 counted trades and cannot give a verdict, so it ends and v2 starts fresh.

### Solution
Add the v2 rule set as pure functions in `BounceRules`, run the session on nine symbols behind a Temporal version marker (parallel market
reads, per-symbol gates, per-stock target and expiry, earnings skip from a checked-in list), make the market-data closes split-adjusted
and the contract pick log-closest as the page does, extend the read-only `/live` section with the new fields and wording, and write the
v2 PREREG with one look and fixed limits. Config (`capital_weight` 0.04, `max_positions` 9) changes by operator CAS BEFORE the deploy.

### User Stories
1. As the operator, I want the paper strategy to buy calls on SPY, QQQ, AAPL, MSFT, NVDA, AMZN, GOOGL, META and TSLA when a symbol is up
   at least 0.15 % and at or below its 10-day average, so that it trades the page's call rule.
2. As the operator, I want puts only on SPY and QQQ when the fund is down at least 0.25 % and above its 10-day average.
3. As the operator, I want calls at half size when yesterday's VIX close is below 13 and puts skipped when it is above 19, nothing else
   from VIX, so that the old half-above-22 rule is gone.
4. As the operator, I want a missing or stale VIX to skip puts and halve calls with the reason recorded.
5. As the operator, I want each stock's option target to be 0.20 % × price × its 60-day move ratio to SPY (1..6), so that stock options
   cost what the page priced.
6. As the operator, I want stock expiries to be the weekly expiry closest to QQQ's and at least 3 days out, SPY/QQQ unchanged.
7. As the operator, I want a stock skipped on the night its own earnings reaction comes, from a list I check against investor pages,
   and skipped (never traded blind) when the list does not cover it.
8. As the operator, I want to see on /live when the earnings list has run out, so that it gets refilled.
9. As the operator, I want Fed, CPI, jobs and early-close days skipped exactly as before.
10. As the operator, I want 4 % of account equity a trade, no daily limit, with paper contract limits 100 SPY / 50 QQQ / 25 a stock.
11. As the operator, I want all nine symbols read in parallel so the 2-minute price window holds and one slow symbol delays none.
12. As the operator, I want a session sleeping across the deploy to replay unchanged, proven by a replay test that fails without the gate.
13. As the operator, I want the 10-day average and the ratio computed on split-adjusted closes.
14. As the operator, I want the engine's contract pick to use the page's distance rule, so agreement can be checked.
15. As the operator, I want the `BounceRules` comment corrected: a rule change needs a new PREREG/tag/start, not a new strategy id.
16. As a viewer of /live, I want each symbol's row to say what the rule said, why a put or stock was skipped, the ratio and target.
17. As the operator, I want the PREREG to state honestly where the rules came from and what one look decides.
18. As the operator, I want the exact compare-and-swap and the deploy order written down, with what happens if the account cap trips.

### Implementation Decisions
- **Rules (v2) as constants and pure functions in `BounceRules`**, alongside the v1 functions, which stay unchanged and are marked
  "kept for replay of sessions started before the v2 deploy; delete in the follow-up PR":
  - `SYMBOLS` = SPY, QQQ, AAPL, MSFT, NVDA, AMZN, GOOGL, META, TSLA; `STOCKS` = the last seven; `PUT_SYMBOLS` = SPY, QQQ.
  - `decideV2(symbol, now, prevClose, ema10)`: `C` when `changePct > 0 && changePct >= 0.15 && now <= ema10`; `P` when symbol in
    `PUT_SYMBOLS && changePct < 0 && |changePct| >= 0.25 && now > ema10`; else null. `changePct` is the existing 5-decimal percent.
    Boundaries verified against the page: `fits` at app_ui.js:100 uses `chg > 0` / `chg < 0`, `|chg| >= move - 1e-9`, and
    `isAbove` (app_ui.js:97-99) is a strict `at > ema`, so "below" includes equality. The 10-day average is the existing `ema10`
    (same seed and multiplier as the page, through yesterday).
  - `vixGate(right, vixClose, vixDate, prevTradingDay)` → `(multiplier, skipReason, sizeReason)`: fresh VIX `< 13` and right `C` →
    0.5 / `vix_below_13`; fresh VIX `> 19` and right `P` → skip `vix_above_19`; missing or stale VIX → `C` half with
    `vix_missing`/`vix_stale`, `P` skipped with the same code (decision already made). Exactly 13 or 19 → full size, no skip
    (page: `x < lo` / `x > hi`, app_ui.js:191).
  - `moveRatio(stockCloses, spyCloses)`: both lists oldest-first through yesterday; require the last 61 dates to match exactly, else
    null; daily returns `c_i / c_{i-1} − 1` over the last 60; sample standard deviation (n−1) stock ÷ SPY; clip to [1, 6]; round to
    3 decimals HALF_UP (grid61.py:8 `rolling(60).std().shift()`, `.clip(1,6)`; grid61.py:23 `round(g,3)`). SPY and QQQ have ratio 1.
  - `targetPremium(price, ratio)` = `price × 0.002 × ratio`.
  - `weeklyExpiries(tradingDays, windowEnd)`: each trading day with no later trading day in the same Mon–Sun week, only for weeks whose
    Sunday ≤ `windowEnd` (so the partial last week of the window is never a candidate).
  - `stockExpiry(today, qqqExpiry, tradingDays, windowEnd)`: among weekly expiries with `(w − today) ≥ 3` calendar days, the one with
    the smallest `|(w − today) − (qqqExpiry − today)|`, ties to the earlier (grid61.py:15). `qqqExpiry` is the existing `expiry(today,
    tradingDays)`. Null when the list cannot answer. The calendar window stays `today−7 .. today+14` (shown sufficient for every weekday).
  - `maxContracts(symbol)`: 100 SPY, 50 QQQ, 25 otherwise.
  - Header comment: rules frozen in code; a rule change needs a new PREREG, tag and start date under the same strategy id.
- **Earnings list**: `scripts/data/earnings-dates.txt`, packaged like `econ-release-dates.txt` (orchestrator pom include). Lines
  `<SYMBOL> <YYYY-MM-DD>` = "do not buy this symbol on this date" (the trading day whose close precedes the reaction: an after-close
  report on D → D; a before-open report on D → the trading day before D; same meaning as the page's `EARN` map, app_ui.js:13 "the last
  trading day before each stock reacts"), and `<SYMBOL> through <YYYY-MM-DD>` = the last date the operator has checked for that symbol.
  `#` comments. Header names the source (company investor-relations pages) and the conversion rule. The builder ships all seven symbols
  with `through 2026-12-29` and no dates; the operator fills dates and moves `through` (operator-checked item).
- **`EventDayActivities.earningsSkipReasons(List<String> symbols, LocalDate etDate)`** → `Map<symbol, reason|null>`: `earnings_tonight`
  when the date is listed; `earnings_unknown` when the symbol has no `through` line; `earnings_calendar_expired` when `etDate > through`;
  null otherwise. One activity call per session for all stocks, before the entry sleep (a date-only read). File missing or malformed →
  the activity throws → the session marks every stock `earnings_unknown` with detail `activity_failed` and SPY/QQQ continue.
- **Market data** (`AlpacaMarketData`): `dailyCloses` requests `adjustment=split` (the page's closes and ratio are split-adjusted,
  grid61.py:4,7-8; today `raw`, AlpacaMarketData.java:310). `pickBest` chooses the contract minimising `|ln(mid / target)|`
  (pick61.py:12, "same pick as tm2.py"), ties to the lower strike compared on the raw 8-digit OCC strike (not the truncated int). Two-sided
  quote filter and the stale rule unchanged. No other `adjustment` changes.
- **Session** (`BounceSessionWorkflowImpl`): `int rules = Workflow.getVersion("bounce-rules-v2", DEFAULT_VERSION, 1)` read once, right after
  the pre-sleep trading-day guards and before the entry sleep (first point where v1 and v2 commands differ; the earnings read follows it). `rules >= 1` selects:
  the nine symbols; `underlying` reads started with `Async.function` and collected per symbol with `Promise.handle` (a failed symbol →
  null sentinel, no effect on the others); the earnings map (read before the sleep, only at `rules >= 1`, only for stocks); per
  symbol: `decideV2` → `rule_signal`, then gates in order: earnings (stocks), VIX (`vixGate`), ratio (`no_ratio` when `moveRatio` is
  null, incl. SPY snapshot missing), expiry (`no_expiry`); a gated symbol audits `decision=null`, `rule_signal`, `reason=<gate>`, no
  pick, no child; an ungated signal gets a pick started with `Async.function` for all signalled symbols, then audited and handed to
  the child in symbol order exactly as today. New `BounceDecision` keys: `rule_signal`, `ratio`, `target_premium`, `expiry` (now per
  symbol), `max_contracts` (per symbol), `rules_version`. `rules < 1` runs today's code unchanged (two funds, serial reads, `decide`,
  `sizeMultiplier`, shared expiry). The `bounce-orders-v1` marker stays where it is. The grep gate on exec references holds.
- **Entry** (`BounceEntryWorkflowImpl`): no change except through `BounceRules.maxContracts` (stocks 25). Stock options stop trading at
  16:00 ET (SPY/QQQ 16:15): the window ends 15:59 and the B9 deadline loop handles an `EXPIRED` day order through the two-reads path, so
  no code change; the `DEADLINE_MAX_WAIT` javadoc says so.
- **Concurrency facts the plan accepts** (stated in the PREREG): up to nine children start within the same second; each reads equity and
  counts open positions independently, so `max_positions` is a soft cap under concurrency (a lot left open from yesterday plus nine
  signals can reach ten); each child sizes 4 % of equity so a full night is 36 % plus whatever copytrade and the watchlist hold; a
  buying-power refusal from Alpaca ends that child as `BounceEntryUnfilled(rejected)`. The account daily-loss cap (40 %, shared) auto-trip
  PAGES and blocks every new entry account-wide — copytrade, watchlist and bounce — until reset (`account-trip-no-auto-flatten-v1`); it
  does not flatten, and the 09:45 scheduled sales still run (PositionWorkflow exits do not consult the kill switch). A manual one-click
  Deactivate does flatten at market, which for options bought at 15:55 means market sells at the next open.
- **BFF** (`BounceReader`/`BounceController`): `FundRow` gains `ruleSignal`, `ratio`, `targetPremium`; serialised as `rule_signal`,
  `ratio`, `target_premium`; javadoc symbol list widened. **Dashboard** (`lib/bounce.ts`, `BounceBoard.tsx`): wording for
  `vix_above_19`, `vix_below_13`, `earnings_tonight`, `earnings_unknown`, `earnings_calendar_expired`, `no_ratio`, `no_expiry`; the
  no-decision line shows "Rule said buy a put — VIX above 19, no trade" when `rule_signal` is set; the inputs line appends
  "target $X (ratio r)" for stocks. Still no buttons, no client island.
- **Docs**: PREREG v2 (draft written with this plan, finalised in Step 7), one "superseded" line at the top of PREREG v1, PR body runbook.

### Testing Decisions
- Pure rules through `BounceRulesTest` with literal worked examples (boundaries at 0.15 / 0.25 / 13 / 19 / equality with the EMA, a
  61-close ratio example computed by hand, weekday-by-weekday expiry cases incl. a Friday holiday). The existing v1 fixture tests stay
  green against the unchanged v1 methods.
- Session through `BounceSessionWorkflow.run` under the existing `TestWorkflowEnvironment` harness with mocked activities on three queues
  and `RecordingBounceEntryWorkflowImpl`; v2 is exercised by the real marker (fresh runs resolve it to 1); v1 by the two replay fixtures.
- Replay through `WorkflowReplayer` over both fixtures; teeth by a temporary bypass that is reverted.
- Earnings through `EventDayActivitiesImpl.load`-style literal lines and the packaged file.
- Market data through `BounceMarketActivityImplTest` (pick) and a request-URI assertion on `dailyCloses` (the module's existing
  HTTP-stub pattern), never a mock of an internal collaborator.
- BFF through `BounceReaderTest` literal rows and `BounceControllerWebMvcTest`; dashboard through `node --test`, `tsc`, `next lint`.

### Out of Scope
Live money, alerts, a Buy button, TQQQ, stock puts, a daily limit, rules in /config, a separate paper account, removing the v1 code,
the comparison script, tagging, DB writes, deploys.

### Further Notes
- The page's `move` in both saved settings files is 0.125 and its VIX gauge is off or puts-only (settings/2026-12-29-starting-settings.json,
  settings/2026-12-29-mag7-puts-vix-15-16.json; story text mk.py:40). The operator's 11:40 export (0.15 %, VIX 13/19, $2,265,774, 776
  trades) is not in the page repo. This plan follows the operator's stated rules; see Open questions 1.
- Two v1 divergences from the page are closed here on purpose: the EMA boundary (`<` vs `<=`) and the pick distance (linear vs log).
  Both change which trades are taken, which is why they belong to v2 and its PREREG, not to a v1 fix.

## Steps

### Step 1 — Record the v1 orders-on replay fixture before touching the session
**Goal:** a history recorded from the CURRENT session code with `bounce_place_orders=true` (a signal day that starts a child) exists next
to the pre-orders fixture, and both replay clean. No production code changes. MUST be the first commit.
**Blocked by:** none.
**Seams:**
- `BounceSessionWorkflowImplReplayTest` (`WorkflowReplayer.replayWorkflowExecutionFromResource`) — catches any command the v2 path adds on a
  v1 history (nine reads, parallel scheduling, earnings call, different picks); misses fresh-run behaviour (Step 5's unit tests).
**Success checklist:**
- [ ] `services/orchestrator/src/test/resources/temporal/replay/bounce-session-v1-orders-history.json` committed, generated by a new one-shot
      `@EnabledIfSystemProperty(named = "generate.legacy.fixture")` method modelled on `regenerateBounceSessionPreOrdersFixture`, with
      `ordersOn()` config (`bounce_place_orders=true`, `next_session_exit_et="09:45"`), SPY signal with a good pick, QQQ no signal,
      `RecordingBounceEntryWorkflowImpl` registered — evidence: the file contains one `StartChildWorkflowExecutionInitiated` event, a
      `bounce-orders-v1` marker, two `Underlying` `ActivityTaskScheduled` events and ends with `WorkflowExecutionCompleted`;
      `git log --diff-filter=A -- <file>` shows the first commit of the branch.
- [ ] A second `@Test` replays the new fixture; `mvn -pl services/orchestrator test -Dtest=BounceSessionWorkflowImplReplayTest` green on the
      unmodified session — evidence: BUILD SUCCESS, 2 tests run.
- [ ] `git diff 6536db16 --stat -- services/orchestrator/src/main` is empty at this commit — evidence: the command's output.
**Failure checklist (STOP and report):**
- [ ] The generator cannot produce a history with a child start (the harness has changed; fix the fixture before continuing).
- [ ] Any `src/main` file changes in this step.

### Step 2 — v2 rules as pure functions in `BounceRules`; comment corrected
**Goal:** every v2 number and boundary exists once, in `BounceRules`, with tests from independent worked examples; v1 functions untouched.
**Blocked by:** none (parallel with Step 1 as long as it is a later commit).
**Seams:**
- `BounceRules` public statics via `BounceRulesTest` — catches a wrong boundary, a wrong stdev convention, a wrong expiry choice, a wrong
  clip; misses the wiring (Step 5).
**Success checklist:**
- [ ] `decideV2`: SPY `+0.15000 %` and price equal to EMA → `C`; `+0.14999 %` → null; `+0.15 %` above EMA → null; SPY `−0.25000 %` above
      EMA → `P`; `−0.24999 %` → null; AAPL `−0.30 %` above EMA → null (no stock puts); `−0.25 %` at the EMA → null — evidence: test names.
- [ ] `vixGate`: (C, 12.99) → 0.5/`vix_below_13`; (C, 13.0) → 1.0/null; (P, 19.01) → skip `vix_above_19`; (P, 19.0) → no skip;
      (C, null) → 0.5/`vix_missing`; (P, stale date) → skip `vix_stale`; (C, 25.0) → 1.0 (the 22 rule is gone) — evidence: test names.
- [ ] `moveRatio`: a hand-built 61-close pair where the stock's returns are exactly 2× SPY's → 2.000; 0.5× → 1.0 (clipped); 8× → 6.0;
      60 closes → null; last dates differ → null; result rounded to 3 dp — evidence: test names and the literal inputs.
- [ ] `weeklyExpiries` / `stockExpiry`: Mon 2026-12-28 (QQQ expiry Fri 01-01 is a holiday → Mon 01-04, q=7): candidates Thu 12-31 (3 d,
      |3−7|=4) and Fri 01-08 (11 d, 4) → tie → earlier, 12-31; Thu 2026-12-24 is a half day (skipped upstream); Tue 2027-01-05: QQQ Mon
      01-11 (q=6), weeklies Fri 01-08 (3 d, 3) and Fri 01-15 (10 d, 4) → 01-08; a window whose last week is partial never yields that week's
      last day — evidence: test names with the literal calendars.
- [ ] `maxContracts("AAPL") == 25`, SPY 100, QQQ 50 — evidence: test.
- [ ] The class comment lines 10-11 read: rules are constants; a rule change needs a new PREREG, tag and start date under the same strategy
      id; v1 methods carry a "kept for replay; delete after the follow-up" note — evidence: diff.
- [ ] Existing `BounceRulesTest` fixture tests (`decide_matchesFixture` 156 signals, `expiry_matchesFixture` 150) still pass unchanged.
- [ ] `mvn -pl services/orchestrator spotless:apply` then `mvn -pl contract/java,services/orchestrator -am test -Dtest=BounceRulesTest` green.
**Failure checklist (STOP and report):**
- [ ] A v1 method's body or an existing test must change to make a v2 test pass.
- [ ] A boundary cannot be stated from the page code (report the line instead of guessing).

### Step 3 — Earnings list and `earningsSkipReasons`
**Goal:** the orchestrator can say, per stock and date, "earnings tonight", "unknown", "list expired" or "clear", from a checked-in file that
fails closed, and a test proves the three fail-closed answers.
**Blocked by:** none.
**Seams:**
- `EventDayActivitiesImpl.earningsSkipReasons` and a static `loadEarnings(lines)` through `EventDayActivitiesImplTest` — catches a date read
  as clear, a missing `through`, a bad line accepted; misses the session's use of the map (Step 5).
**Success checklist:**
- [ ] `scripts/data/earnings-dates.txt` added with the header (meaning of a line, the after-close/before-open conversion, source = company
      investor-relations pages, "do not guess"), seven `through 2026-12-29` lines and no dates; `services/orchestrator/pom.xml` includes it
      beside `econ-release-dates.txt` — evidence: `unzip -l` of the built jar or `ls target/classes/earnings-dates.txt`.
- [ ] `earningsSkipReasons(List.of("AAPL","NVDA"), 2027-01-28)` with lines `AAPL through 2027-02-15`, `AAPL 2027-01-28`, `NVDA through
      2027-01-15` → `{AAPL=earnings_tonight, NVDA=earnings_calendar_expired}`; a symbol with no `through` → `earnings_unknown`; a date
      ≤ `through` and not listed → null; a line with a third token or an unparsable date → `IllegalStateException` — evidence: test names.
- [ ] The packaged file: every symbol in `BounceRules.STOCKS` has a `through` line; no date lies after its symbol's `through` — evidence: test.
- [ ] `mvn -pl services/orchestrator spotless:apply`; `mvn -pl services/orchestrator -am test -Dtest=EventDayActivitiesImplTest` green.
**Failure checklist (STOP and report):**
- [ ] The step is tempted to write any earnings date (dates are operator-checked; leave `through 2026-12-29`).
- [ ] `scheduledEventReason` behaviour or the econ/fomc files change.

### Step 4 — Market data: split-adjusted closes, log-closest pick
**Goal:** `dailyCloses` returns split-adjusted closes and `pickContract` picks the contract whose mid is closest to the target in log distance,
ties to the lower strike compared exactly.
**Blocked by:** none.
**Seams:**
- `BounceMarketActivityImpl.pickBest` / `pickContract` through `BounceMarketActivityImplTest` — catches a linear pick, a truncated-strike tie;
  misses Alpaca's real chain shape.
- `AlpacaMarketData.dailyCloses` request through the module's existing HTTP-stub test pattern (assert the query string) — catches `raw`
  left in place; misses other callers (there are none for `dailyCloses`).
**Success checklist:**
- [ ] Pick test: target 1.00, candidates mid 0.70 and 1.35 → 1.35 (log 0.300 vs 0.357; linear would pick 0.70) — evidence: test name.
- [ ] Tie test: strikes 232.5 and 232 (OCC `...00232500` and `...00232000`) at equal log distance → 232 — evidence: test name.
- [ ] Existing `pickContract_picksClosestMid`, `pickBest_tieGoesToLowerStrike`, `pickBest_dropsOneSidedQuotes` pass (adjusted only where the
      literal expectation changes under log distance, with the new expected value derived by hand in the test comment).
- [ ] `dailyCloses` sends `adjustment=split`; `watchlistReference` and `avgDailyDollarVolume` still send `raw` — evidence: test + grep.
- [ ] `mvn -pl services/market-data spotless:apply`; `mvn -pl services/market-data -am test` green.
**Failure checklist (STOP and report):**
- [ ] Any file other than `BounceMarketActivityImpl`, `AlpacaMarketData` and their tests changes.
- [ ] A premium-feed, subscription or trailing-stop path is touched (market-data restarts are already hazardous; keep the diff to these two reads).

### Step 5 — The session runs v2 behind `bounce-rules-v2`; replay proven; stock cap in the entry
**Goal:** a fresh session decides nine symbols in parallel with the v2 gates, targets and expiries and hands signals to the children as today;
a session recorded before the deploy replays unchanged; the bypass makes both fixtures fail.
**Blocked by:** Steps 1, 2, 3 (Step 4 can land in any order).
**Seams:**
- `BounceSessionWorkflow.run` under the existing harness (mocks for `BounceMarketActivity`, `EventDayActivities`, `MarketCalendarActivity`,
  `AuditActivities`, `StrategyActivities`, `GetOptionQuoteActivity`, `RecordingBounceEntryWorkflowImpl`) — catches a missing symbol, a serial
  read, a gate applied to the wrong side, a wrong target or expiry passed to `pickContract`, a child started for a gated symbol, a crash from
  one failing symbol; misses the real broker.
- `BounceSessionWorkflowImplReplayTest` over both fixtures — catches an ungated command.
- `BounceEntryWorkflow.run` under its harness for the stock cap — catches a 100-contract stock order.
**Success checklist:**
- [ ] Marker: `Workflow.getVersion("bounce-rules-v2", Workflow.DEFAULT_VERSION, 1)` is read exactly once, before the entry sleep and before the
      earnings read; the earnings read happens before the entry sleep and only at version ≥ 1 — evidence: diff.
- [ ] Nine rows: all nine symbols mocked, one session → nine `BounceDecision` rows in `SYMBOLS` order; `verify(bounceMarket, times(9)).underlying(..)`;
      a test `AtomicInteger` in the mock shows all nine calls began before any returned (parallel) — evidence: test name.
- [ ] One symbol throwing on every attempt → its row `reason=activity_failed`, the other eight normal, session returns `decided` — evidence: test.
- [ ] Gates audited with `decision=null` and `rule_signal` set, no pick, no child: SPY put at VIX 19.5 → `vix_above_19`; AAPL call on an
      `earnings_tonight` date; MSFT with `earnings_unknown`; NVDA `earnings_calendar_expired`; TSLA with SPY snapshot failed → `no_ratio` —
      evidence: test names, `verify(bounceMarket, never()).pickContract(eq("<sym>"), ..)`.
- [ ] Targets: SPY price 580 → `pickContract(.., 1.16)`; AAPL price 250, ratio 1.8 → `pickContract("AAPL","C", <stockExpiry>, 0.90)`; audit row
      carries `ratio=1.800`, `target_premium=0.90` — evidence: `ArgumentCaptor` assertions.
- [ ] Expiry: trading days `[12-22, 12-23, 12-24, 12-28, 12-29, 12-30, 12-31, 01-04]`, TODAY 12-23: SPY/QQQ expiry 12-29 (v1 rule), AAPL expiry
      12-31 (weekly, |8−6|=2 vs 01-08 not in window) — evidence: captured `pickContract` expiry and child input `expiry`.
- [ ] Calls at VIX 12 → child `sizeMultiplier=0.5`, `sizeReason=vix_below_13`; at VIX 25 → 1.0 — evidence: recorded child inputs.
- [ ] Picks for several signals are started before the first is audited (parallel), audits and children still in symbol order — evidence: test.
- [ ] Orders-on signal day still writes the four `BounceQuote` marks per signalled symbol and starts one child per ungated signal — evidence:
      existing orders-on tests pass with nine-symbol mocks.
- [ ] Replay: `BounceSessionWorkflowImplReplayTest` green over both fixtures.
- [ ] Teeth: with the marker read replaced by a constant `1`, BOTH fixtures fail with a non-determinism error; the change is reverted — evidence:
      the failing output and the one-line diff in the PR body.
- [ ] Entry: `BounceEntryWorkflowImplTest` gains `sizing_stockCap25_capped` (AAPL, equity 1,000,000, ask 1.00 → 25) — evidence: test name.
- [ ] `grep -c "ExecActivities\|OrderIntent\|placeOrder\|CondorExecActivity" .../BounceSessionWorkflowImpl.java` prints 0.
- [ ] `mvn -pl services/orchestrator spotless:apply`; `mvn -pl contract/java,services/orchestrator -am test` green; `-Dtest='*ReplayTest'` green.
**Failure checklist (STOP and report):**
- [ ] A fixture fails with the marker in place.
- [ ] The bypass does NOT make a fixture fail (toothless fixture — project memory says this has happened twice; fix before merging).
- [ ] The nine reads cannot be made parallel without a new activity interface or a change to `BounceMarketActivity`.
- [ ] `BounceEntryWorkflowImpl` needs any change other than through `BounceRules.maxContracts`.
- [ ] A v1 test in `BounceSessionWorkflowImplTest` must be weakened or deleted (adding nine-symbol mocks to setup is fine; changing an assertion is not).
- [ ] The session needs a schema field, an exec stub, or a `PositionWorkflowImpl` change.

### Step 6 — /api/bounce and /live carry the v2 fields and words
**Goal:** the BFF passes `rule_signal`, `ratio`, `target_premium` through and the page explains every new code in plain words; nothing else
on the page changes.
**Blocked by:** none (string keys agreed in Step 5's Implementation Decisions; merges after Step 5 in the same PR).
**Seams:**
- `BounceReader.derive` through `BounceReaderTest` literal rows — catches a dropped key or a wrong type.
- `GET /api/bounce` through `BounceControllerWebMvcTest` — catches the JSON shape.
- `lib/bounce.ts` through `lib/bounce.test.mjs` — catches an unmapped code (must fall back to the raw code, never a guess).
**Success checklist:**
- [ ] `FundRow` has `ruleSignal`, `ratio`, `targetPremium`; a `BounceDecision` row with `decision=null, rule_signal="P", reason="vix_above_19"`
      derives to those values; the web test asserts the three JSON keys — evidence: test names.
- [ ] Wording tests: `vix_above_19` → "VIX above 19, no put", `vix_below_13` → "half size: VIX below 13", `earnings_tonight` → "Earnings
      tonight, no trade", `earnings_unknown` → "Earnings date not checked — update the list", `earnings_calendar_expired` → "Earnings list has
      run out — update the list", `no_ratio` → "Couldn't compute the move ratio", `no_expiry` → "No weekly expiry found"; unknown codes render
      as themselves; `vix_above_22` mapping kept for old rows — evidence: test names.
- [ ] `BounceBoard` no-decision line reads "Rule said buy a put — VIX above 19, no put" when `rule_signal` is set; stock inputs line ends
      "target $0.90 (ratio 1.8)"; `grep -c "<button\|onClick\|\"use client\"" dashboard/components/BounceBoard.tsx` prints 0 — evidence: diff + grep.
- [ ] `BounceController` javadoc symbol list widened; `BounceService.HISTORY_FROM` unchanged — evidence: diff.
- [ ] `mvn -pl services/tenant-dashboard-bff spotless:apply` and `-am test` green; `cd dashboard && npm run typecheck && npm run lint && npm run test:lib` green.
**Failure checklist (STOP and report):**
- [ ] A field needs a Temporal query or a `positionState` widening.
- [ ] A new route, client island or server action is needed.

### Step 7 — PREREG v2 finalised, PREREG v1 superseded, operator runbook in the PR body
**Goal:** the forward test is frozen in writing before the first v2 order, and the operator has every command in order.
**Blocked by:** Steps 2 and 5 (the PREREG rule table must match the constants).
**Seams:** none (documents). Reviewed line by line against `BounceRules` constants and the page files cited.
**Success checklist:**
- [ ] `docs/plans/PREREG-2026-12-29-closing-bell-bounce-paper-v2.md` (the draft written with this plan) checked against `BounceRules`: every
      number in its rule table equals a constant; it states the page's figure has no contract limits while paper keeps 100/50/25; the honesty
      section names 2024–2026 tuning after many tries, the failed 2018–Jan 2024 SPY/QQQ exam, and r61's 2 of 4 missed marks; one look with
      fixed limits — evidence: the file.
- [ ] `PREREG-2026-12-24-closing-bell-bounce-paper-v1.md` gains one line under the title: superseded 2026-12-29 by v2, 0 counted trades, no
      verdict; nothing else in it changes — evidence: diff is one added line.
- [ ] PR body runbook, in order: (1) operator fills `earnings-dates.txt` dates and `through` for all seven from investor pages (or accepts that
      stocks skip as `earnings_calendar_expired` until done); (2) merge; deploy orchestrator, market-data, tenant-dashboard-bff, dashboard —
      orchestrator not between 15:50 and 16:20 ET, market-data outside RTH or with no trailing stop armed (deploy.yml note); (3) confirm the
      new image digest is running; (4) `git tag closing-bell-bounce-paper-v2 <merge sha>` and push the tag; (5) CAS the same day before 15:50 ET:
      `SELECT version, config->>'capital_weight', config->>'max_positions' FROM strategy_config WHERE tenant_id='staging_paper' AND strategy_id='closing-bell-bounce-v1';`
      must show `3 | 0.08 | 2`, then
      `UPDATE strategy_config SET config = config || '{"capital_weight": 0.04, "max_positions": 9}'::jsonb, version = version + 1, updated_at = now(), updated_by = 'ops:bounce-v2-rules' WHERE tenant_id = 'staging_paper' AND strategy_id = 'closing-bell-bounce-v1' AND version = 3;`
      must print `UPDATE 1`; re-SELECT shows `4 | 0.04 | 9`; `DbStrategyRegistry` reads fresh per call, no restart; (6) first counted day =
      the first trading day after (5); write it into the PREREG and commit; STOP rules: a lot still open 15 minutes after its sale time →
      `enabled=false` and sell by hand; account cap trip → note the day, reset per the live-ops playbook, test continues; rollback = redeploy
      the previous digests and CAS `capital_weight 0.08, max_positions 2` from version 4 (a v2 session in flight at rollback loses its
      next-open mark only) — evidence: PR body.
- [ ] `git tag -l | grep -c bounce` still prints 1 at PR time; no DB access from the PR — evidence: commands.
**Failure checklist (STOP and report):**
- [ ] A PREREG number differs from a `BounceRules` constant or a page file cited.
- [ ] The step is tempted to tag, write config, or fill earnings dates.

## Repo gates

- `spotless:apply` on every touched Java module before each commit (`services/orchestrator`, `services/market-data`,
  `services/tenant-dashboard-bff`); tests via `mvn ... test`, never `surefire:test`.
- No schema change → no `contract/python/regen.sh`, no `gen-config-field-manifest.py` (if either becomes necessary, STOP: the design is wrong).
- Temporal: the v2 session path sits behind `bounce-rules-v2` read once at a stable point; two fixtures recorded BEFORE the change (Step 1 and
  the existing pre-orders one); teeth shown by bypass (Step 5). The entry workflow's only change is a value (qty), replay-safe. The v1 branch
  stays until a follow-up PR confirms (`tctl`/Temporal UI: no running `BounceSessionWorkflow` started before the deploy) and deletes it.
- Deploy: `deploy.yml` rolls per-service images only; no shared manifest, no `kubectl apply` needed. Orchestrator roll not between 15:50 and
  16:20 ET (children may hold live orders). Market-data roll outside RTH or with nothing armed (its deploy.yml warning). No merge of a
  sidecar-image change during RTH (not touched here). Remember a node reboot re-pulls `:latest`: verify the digest.
- Config BEFORE code: both fields already exist and v1 understands them, so the CAS is harmless under v1 (SPY/QQQ at 4 %). The other order
  would let a v2 session size nine symbols at 8 % (72 % of equity in one night). The deploy must not start until the row reads `4 | 0.04 | 9`.
- `KindRegistryGuardTest`: no new audit kinds (new reason codes are values). New activity method on an existing registered bean: no worker
  config change. No two-constructor Spring beans added.
- KISS/surgical: no abstraction over the v1/v2 branches beyond the marker `if`; no edits to adjacent code or comments except the two
  corrected comments named above.

## Decisions on the planner's open questions (orchestrator, 2026-12-29)

1. The operator's 11:40 export is the source of truth; its values are quoted in the PREREG.
2. Config first, then code (see Repo gates). In the Step 7 runbook the CAS and its re-SELECT come before the deploy. Rollback order is the
   reverse: old code first, then `capital_weight 0.08, max_positions 2`.
3. Log-distance pick, as the page. 4. EMA equality inclusive for calls, as the page.
5. One skip date per report. `through` = the last date for which the operator is sure no unlisted report can fall; companies confirm dates
   only a few weeks ahead, so the list is topped up a few times a quarter.
6. An uncovered stock is skipped and recorded. It does not delay the start of the test for the other symbols.
7. Window unchanged. 8. Exact alignment of the last 61 closes, else `no_ratio`. 9. Look as proposed. 10. v1 branch removed in a follow-up PR.
