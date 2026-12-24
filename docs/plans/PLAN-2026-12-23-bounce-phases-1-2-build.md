# PLAN — 2026-12-23 bounce-phases-1-2-build

Build plan for Phases 1 and 2 of `docs/plans/PLAN-2026-12-23-closing-bell-bounce-paper.md` (the approved design;
Phases 3 and 4 are out of scope here). Code read at `origin/main` b4626cc8 in the `bounce-signal` worktree.

Two independent PRs, each branched from `origin/main`, buildable in parallel:

| Phase | Branch | Worktree | Steps |
|---|---|---|---|
| 1 — signal, recorded only | `feat/closing-bell-bounce-signal` | `.claude/worktrees/bounce-signal` | 1, 2, 3 |
| 2 — next-session sale | `feat/next-session-exit` | `.claude/worktrees/bounce-exit` | 4, 5 |

## Orchestrator amendments (2026-12-23, after reading the plan against the code) — these WIN over any conflicting text below

**A1. Phase 2 uses an exact sell instant, not a time of day.** As first written, `resolve(nowEt, exitEt, tradingDays)` returned
"due now" for a lot bought at 15:55 ET on an open market, so a fresh lot would be sold seconds after it was bought.
- `strategy-config.json` keeps `next_session_exit_et` (HH:MM ET, null = off).
- `position-workflow-input.json` gets `scheduled_exit_at` INSTEAD of `next_session_exit_et`: an ISO-8601 UTC instant string
  (same shape as `carried_entry_at`), null = off. Whoever starts the lot resolves it.
- `PositionWorkflowImpl` makes NO trading-calendar call. If the field is set: remaining = instant − `Workflow.currentTimeMillis()`;
  > 0 arms a timer, <= 0 sets the fired flag at once. Carry-forward copies the string unchanged.
- If it fires while the market is closed (worker outage), the existing flatten next-session retry sells at the next open. Prove it
  with a test; add no new wait.
- Pure helper `NextSessionExit` with two functions:
  `forFreshEntry(entryDateEt, exitEt, tradingDays)` = exitEt on the first trading day strictly after entryDateEt; and
  `forAdoption(nowEt, exitEt, tradingDays)`: today is a trading day and now is before 15:50 ET -> exitEt today (possibly already
  past = due now, because this strategy never buys before 15:55, so the lot is from an earlier session); otherwise exitEt on the
  next trading day. Both return null when `tradingDays` cannot answer.
- `AdoptionWorkflowImpl` calls exec-queue `MarketCalendarActivity.tradingDays(today, today + 10 days)` only when
  `config.next_session_exit_et != null`, resolves `forAdoption`, sets the input. Null config field = no new command, so old
  histories replay unchanged. If the calendar call fails or cannot answer: audit it, and use the next weekday at exitEt (never
  leave the lot without a sell time).
- Required tests: fresh Friday 15:55 -> Monday 09:45 (NOT now); fresh day before a holiday; adoption 15:57 same day -> next trading
  day; adoption 10:00 -> due now; adoption 08:00 -> 09:45 today; adoption on Saturday -> Monday; adoption with no calendar.
- Wherever Steps 4 and 5 say `NextSessionExit.resolve(...)`, "tradingDays read in PositionWorkflow" or
  "input carries next_session_exit_et", read this amendment instead.

**A2. One copy of the contract selection.** It lives in market-data (Step 2), tested there. `BounceRules` has no `pickContract`; drop
that item from Step 1. `BounceRules` owns the 0.20% constant and passes the target premium.

**A3. A stale fund price is not a price.** If the last trade is more than 60 seconds old at decision time, the decision row says
`stale_price` and there is no signal. Same for a contract quote older than 60 seconds: record it with reason `stale_quote`.

**A4. Order.** Steps 1 and 2 share the Phase 1 worktree and may run in parallel (disjoint files, commit only your own paths by name,
never `git add -A`). Step 4 then 5 run in the Phase 2 worktree.

**A5. The fund price is the NBBO mid, not the last trade (fix round 1); the VIX fetch follows redirects (fix round 2).**

## Goal

Phase 1: every weekday at 2:55 PM CT (15:55 ET), `staging_paper`'s `closing-bell-bounce-v1` strategy evaluates the
page's rules for SPY and QQQ and writes what it saw and decided to the audit log, with the chosen contract's quotes at
2:55, 2:57, 2:59 PM CT and 8:45 AM CT the next trading day. It places no order.

Phase 2: a `PositionWorkflow` whose input carries `next_session_exit_et` sells its whole lot at that ET time on the next
trading day (limit, then market when `exit_market_fallback_secs` is set), and sells at once when that time has already
passed and the market is open. Positions without the field behave exactly as today.

**Done when:**
- `mvn -pl services/orchestrator test -Dtest=BounceRulesTest` passes and prints 156 expected signals / 1,450 rows matched,
  0 mismatches, against the fixtures exported from the research page.
- `grep -c "ExecActivities\|OrderIntent\|placeOrder\|CondorExecActivity" BounceSessionWorkflowImpl.java` prints `0`.
- `BounceSessionWorkflowImplTest` shows one `BounceDecision` audit row per fund per run, skip rows for event day /
  early close / holiday / late start / dark / non-paper, and `BounceQuote` rows at the four marks on a signal day.
- `PositionWorkflowImplTest` shows: Friday lot sells Monday at the configured time; a lot whose time has passed sells at
  once while the market is open; a partial limit fill is followed by a market order for the remainder; the field survives
  continue-as-new; `AdoptionWorkflowImplTest` shows an adopted lot receives the field from config.
- Every existing replay fixture under `services/orchestrator/src/test/resources/temporal/replay/` passes, and the
  evidence in the Phase 2 PR body shows `position-pre-276-legacy-history.json` FAILS with a non-determinism error when
  the next-session gate is bypassed (see Step 5).
- `contract/python/regen.sh`, `python3 scripts/gen-config-field-manifest.py` and spotless leave `git status` clean in
  each PR; CI's `python` and `config-fields-manifest` jobs are green.

## Non-goals

- No order placement, sizing to a quantity, risk gates, or `PositionWorkflow` start from the session (Phase 3).
- No /live page, no comparison script (Phase 4). No PREREG (written before the first paper order).
- No change to the gated condor's classes; the condor is a code pattern only. No shared abstraction over the two
  bootstrappers / sessions, even though they will look alike.
- No dev tenant YAML, no onboarding template entry, no preview-screen entry for the new strategy; the only config is
  the operator's `staging_paper` DB row, written after deploy.
- No rule values in config: 0.575 %, 10-day EMA, 4 calendar days, 0.20 %, VIX 22, 100/50 contracts, 2-minute quote
  marks and the 09:45 ET morning mark are constants.
- `next_session_exit_et` is set on a `PositionWorkflowInput` only by `AdoptionWorkflowImpl` (from config) in Phase 2;
  `CopytradeSignalWorkflowImpl` and `WatchlistTriggerWorkflowImpl` keep passing null.

## Spec

### Problem Statement
The operator wants to run the Closing Bell Bounce page's default rules on a paper account to learn (a) whether the
live engine picks the same trades as the page and (b) how far real 2:55 PM and 8:45 AM quotes are from the prices the
backtest assumed. Nothing in the repo evaluates these rules or sells a lot at a fixed time on the next trading day.

### Solution
Phase 1 adds a daily session workflow (scheduled from config like the condor's) that reads SPY/QQQ prices, yesterday's
daily closes, the trading calendar, the event/early-close calendars and Cboe's VIX history, decides call / put / none
per fund with a pure rules class, and audits the decision and the chosen contract's quotes. Phase 2 teaches
`PositionWorkflow` a `next_session` scheduled flatten so Phase 3 can hand it the bought lot.

### User Stories
1. As the operator, I want one audit row per fund per weekday saying what the rule saw and decided, so that I can
   re-run the page's rules on that day and compare.
2. As the operator, I want the reason recorded when there is no trade (event day, early close, holiday, missing or stale
   data, late start, dark config), so that a quiet day is distinguishable from a broken one.
3. As the operator, I want the chosen contract's bid and ask at 2:55, 2:57, 2:59 PM and 8:45 AM next trading day, so
   that I can price the trade both ways (buy at ask, sell at bid) without having traded.
4. As the operator, I want the size answer recorded as a multiplier (1 or 0.5) with the VIX value and date used, so
   that a missing or stale VIX file is visible as a half-size day.
5. As the operator, I want Phase 1 to be unable to place an order, so that enabling it on `staging_paper` is risk-free.
6. As the operator, I want the strategy off until I write `bounce_entry_et`, and only on a `-paper` broker target.
7. As the operator, I want the rule numbers frozen in code, so that the forward test cannot drift via /config.
8. As a `PositionWorkflow` lot with `next_session_exit_et`, I want to be sold at that time on the next trading day with
   the existing limit-then-market machinery and the reason `next_session`, so that the morning sale is auditable like
   the other scheduled sells.
9. As a lot whose sell time has already passed (outage, late restart, adoption after the open), I want to be sold at
   once if the market is open, otherwise at the sell time on the next trading day.
10. As an adopted lot of this strategy, I want `AdoptionWorkflowImpl` to give me the field from config, so that recon
    adoption does not turn an overnight lot into a hold-to-expiry.
11. As a copytrade or watchlist lot, I want nothing to change: no new command in my history, same timers, same replay.
12. As a lot that rolls over continue-as-new overnight, I want the next run to carry the field and re-arm the timer.
13. As the operator, I want the schema change to appear in /config's field manifest and the Python models without hand
    edits, so that CI's drift jobs stay green.

### Implementation Decisions
- **Settings**: `bounce_entry_et` (Phase 1) and `next_session_exit_et` (Phase 2) on `StrategyConfig`, both `HH:MM` ET
  strings with the existing `_et` pattern, optional, null = off. Phase 2 also adds `next_session_exit_et` to
  `PositionWorkflowInput`. Java DTOs are generated at build (jsonschema2pojo); Python models and the dashboard manifest
  are committed and regenerated by script.
- **Rules live in one pure class** in the orchestrator (`BounceRules`): change % with the page's 5-decimal rounding,
  the call/put decision, EMA(10) seeded with the first close through yesterday, expiry = first trading day ≥ today + 4
  calendar days, size multiplier from VIX (> 22, missing or not dated the previous trading day → 0.5 with a reason),
  and the contract pick (closest mid to 0.20 % of the fund's price among two-sided quotes; tie → lower strike). The
  QQQ put is excluded by the rule, the 100/50 contract caps are constants recorded but not applied (no quantity yet).
- **Market data** behind one new cross-service activity, `BounceMarketActivity` on the `market-data` queue:
  `underlying(symbol, closes)` → last trade price and its time plus the last N raw/sip daily closes with dates (today
  excluded); `pickContract(symbol, right, expiry, targetPremium)` → OCC, strike, bid, ask, mid, quote time;
  `vixPrevClose()` → the last row of Cboe's public `VIX_History.csv` (date, close). Each returns a `reason` instead of
  throwing. Later quote marks reuse the existing `GetOptionQuoteActivity`.
- **Known difference, stated in the audit subject**: the page picked among contracts that traded in the prior 10
  minutes using trade prices; live picks on quote mids among two-sided quotes.
- **Calendar**: trading days come from the exec-queue `MarketCalendarActivity.tradingDays` (broker calendar; the
  orchestrator-local calendar is weekday-only, no holidays). Event days from `EventDayActivities.scheduledEventReason`
  (fail-closed past 2027-10-31). Early close from the existing `CondorDayActivities.eventSkipReason(today, false)`,
  which returns `half_day` or null without the FOMC check (calling an existing activity, not extending it).
- **Session** `BounceSessionWorkflow` (new type, no version gates), scheduled Mon–Fri at `bounce_entry_et` − 1 min ET
  by `BounceScheduleBootstrapper` (schedule id `bounce-v1-t-<tenant>-s-<strategy>-<HHmm>`, reaps stale ids, paper-only,
  `@Profile("!test")`). Flow: current config → skip dark / disabled / non-paper → trading-day check → event / half-day
  skip → read closes + VIX (before the entry minute) → sleep to the entry minute → skip `late_start` if more than 2
  minutes past it → read both prices → decide → audit `BounceDecision` per fund → on signals, `pickContract`, audit
  `BounceQuote` at `entry`, then at +2 min and +4 min, then sleep to 09:45 ET on the next trading day and audit the
  last mark. Reads no wall clock except via activities and `Workflow.currentTimeMillis()`.
- **No exec surface**: the session declares no exec activity stub; the only broker-queue activity is `tradingDays`.
- **Phase 2 timer**: a pure resolver `NextSessionExit.resolve(nowEt, exitEt, tradingDays)` returns a duration: positive
  → arm a timer; zero → due now (sets the fired flag without a timer, so the main loop exits after the first fill is
  confirmed); null → cannot resolve (audit, arm nothing). Rule: if today is a trading day and now < exit time →
  today; else if today is a trading day and 09:30 ≤ now < 16:00 → due now; else exit time on the first trading day after
  today. `nowEt` is the workflow clock in ET (deterministic). Trading days come from the exec-queue
  `tradingDays(today, today + 10 days)` with the position's broker target.
- **Phase 2 wiring in `PositionWorkflowImpl`**: a `nextSessionFired` flag alongside `eodFired` / `expiryFired` /
  `expiryLeadFired` in the main-loop condition, the await predicate, the break, `rollBarrierHolds()`, and the v ≥ 1
  epilogue's reason selection (`eod` > `expiry` > `expiry_lead` > `next_session`). `flattenRemaining("next_session")`
  gets its own audit kinds (`NextSessionFlattenRequested` / `NextSessionFlattened`) like `expiry_lead`, is not an
  immediacy reason (so it takes the bounded limit and the existing limit-then-market path), and is left out of
  `maybeCloseWorthlessAtExpiry` (the contract is days from expiry). The arm block sits after the expiry-lead block,
  guarded by `in.getNextSessionExitEt() != null` and a `VERSION_NEXT_SESSION_EXIT` marker read at that point.
  `buildCarryForwardInput` copies the field; `AdoptionWorkflowImpl.buildInput` sets it from config.
- **Schema merge order**: both PRs touch `contract/schemas/strategy-config.json`, `strategy_config.py` and
  `strategyConfigFields.generated.ts`. Whichever merges second rebases onto `main`, resolves the schema conflict by
  hand (keep both properties), then re-runs `contract/python/regen.sh` and `scripts/gen-config-field-manifest.py` and
  commits their output. Generated files are never hand-merged.

### Testing Decisions
- Test external behaviour at seams: the pure `BounceRules` / `NextSessionExit` APIs, the activity interfaces with a
  mocked `MarketDataProvider`, and the workflows under `TestWorkflowEnvironment` with mocked activities (the Condor and
  PositionWorkflow test harnesses are the prior art). No mocks of internal collaborators inside a class under test.
- Expected values come from independent sources: the research page's fixtures (`bounce-rule-days.csv`,
  `bounce-closes.csv`), the design doc's rule table, a hand-written NYSE holiday list, literal CSV text for the VIX
  parser.
- Replay: run the existing fixtures; prove the new gate has teeth by bypassing it and watching a legacy fixture fail
  (recorded as PR evidence, then reverted).
- Workflow-clock-dependent Phase 2 cases pin the virtual clock with `TestEnvironmentOptions.setInitialTime`
  (precedent: `ReconciliationWorkflowImplTest`) and skip time with `env.sleep`.

### Out of Scope
Phases 3 and 4, live accounts, alerts, TQQQ, QQQ puts, rules in /config, a separate paper account, condor changes.

### Further Notes
- 2:55 PM CT is 15:55 ET and 8:45 AM CT is 09:45 ET in every US DST state; config and constants are ET.
- The design's success item "first live day writes rows for SPY and QQQ" is an operator step after deploy and the DB
  row; it is not a build checklist item.
- The Java `BigDecimal`/`double` rounding of the change % can differ from Python's `round` only on an exact tie, which
  no fixture row hits; a mismatch here is a STOP, not a tolerance to widen.

## Steps

### Step 1 (Phase 1, `feat/closing-bell-bounce-signal`) — BounceRules reproduces the page
**Goal:** a pure `BounceRules` class in `services/orchestrator` (`domain` package) reproduces the research page's
decisions on all 1,450 fixture rows and the expiry rule on all 150 traded rows.
**Blocked by:** none.
**Seams:**
- `BounceRules.changePct(now, prevClose)`, `decide(symbol, now, prevClose, ema10)`, `ema10(closes)`,
  `expiry(today, tradingDays)`, `sizeMultiplier(vixClose, vixDate, prevTradingDay)`, `pickContract(candidates, target)`
  — catches any rule drift against the page; misses live data plumbing (Step 2) and timing (Step 3).
**Success checklist:**
- [ ] Fixtures copied into `services/orchestrator/src/test/resources/bounce/bounce-rule-days.csv` (1,451 lines incl.
      header) and `bounce-closes.csv` (2,291 lines) from `/tmp/claude-1000/s/244499164049/scratchpad/fx/` — evidence:
      `wc -l` on both files in the repo.
- [ ] For every row: `expected == (skip blank ? decide(symbol, price_1455ct, prev_close, ema) : blank)` where `ema` is
      computed by `ema10` over that symbol's closes with blank date or date < row date; counts printed: 156 signals,
      0 mismatches — evidence: `mvn -pl services/orchestrator test -Dtest=BounceRulesTest` output.
- [ ] `|ema10(closes) − ema10 column| ≤ 1e-4` on every row — evidence: same test, max deviation printed.
- [ ] `prev_close` column equals the last close before the row date for every row — evidence: same test.
- [ ] `expiry(date, tradingDays)` equals the `expiry` column on all 150 rows with an OCC, where `tradingDays` is
      weekdays 2024–2026 minus the NYSE holiday list written in the test (an explicit literal list, not derived from the
      fixture) — evidence: test name `expiry_matchesFixture`.
- [ ] The OCC in each traded row parses to the row's `expected` right and `expiry` — evidence: test name.
- [ ] `sizeMultiplier` returns 0.5 with reason for VIX > 22, VIX null, and a VIX dated before the previous trading day;
      1.0 otherwise — evidence: parameterised test with literal cases.
- [ ] `pickContract` on a synthetic chain picks the closest mid to the target, drops one-sided quotes, breaks a tie to
      the lower strike — evidence: test names.
- [ ] `mvn -pl services/orchestrator spotless:apply` then `mvn -pl services/orchestrator -am test` green — evidence: the
      BUILD SUCCESS line.
**Failure checklist (STOP and report):**
- [ ] Any fixture row's decision differs and the cause is not understood (a rounding or EMA-seed explanation must be
      shown numerically, and even then the operator decides).
- [ ] The scratchpad fixtures are missing or do not have 1,450 / 2,290 data rows.
- [ ] The EMA tolerance or the decision check needs loosening to pass.
- [ ] The step touches anything outside `services/orchestrator` `domain` + its test and resources.

### Step 2 (Phase 1) — BounceMarketActivity in market-data
**Goal:** the market-data worker answers `underlying`, `pickContract` and `vixPrevClose` from Alpaca and Cboe, returning
reasons rather than throwing.
**Blocked by:** none (parallel with Step 1).
**Seams:**
- `com.ohmytradeagent.contract.activities.BounceMarketActivity` (contract/java) implemented by
  `BounceMarketActivityImpl` over a mocked `MarketDataProvider` and an injectable VIX CSV source — catches wrong fields,
  wrong filtering, throwing on missing data; misses real Alpaca JSON shapes (covered by the provider's own tests).
- `MarketDataProvider.dailyCloses(ticker, sessions)` (new default method; Alpaca impl calls `/v2/stocks/{s}/bars`
  with `timeframe=1Day`, `feed=sip`, `adjustment=raw`, exactly as `avgDailyDollarVolume`) tested through
  `AlpacaMarketDataTest`'s `MockWebServer` — catches a wrong query parameter or dropped today-exclusion.
**Success checklist:**
- [ ] `BounceMarketActivity` interface in contract/java with records `UnderlyingSnapshot(price, priceAt,
      List<DailyClose(date, close)>, reason)`, `ContractPick(occ, strike, bid, ask, mid, quoteAt, reason)`,
      `VixClose(date, close, reason)`; javadoc states the quote-mid vs traded-price difference — evidence: file.
- [ ] `underlying` excludes today's bar, returns closes oldest-first, and returns reason `no_price` / `no_closes` on
      empty provider results — evidence: test names.
- [ ] `pickContract` filters `optionChainQuotes(underlying, expiry)` to the right, requires bid > 0 and ask > 0, uses
      `BounceRules`' selection (or an identical pure selection in market-data if the contract module cannot depend on the
      orchestrator — state which), returns `no_chain` when empty — evidence: test names.
- [ ] `vixPrevClose` parses `DATE,OPEN,HIGH,LOW,CLOSE` with `MM/DD/YYYY`, returns the last row, returns reason
      `vix_unavailable` on HTTP failure or malformed text; the fetch is a `java.net.http.HttpClient` GET of
      `https://cdn.cboe.com/api/global/us_indices/daily_prices/VIX_History.csv` with a 10 s timeout and no custom
      headers — evidence: parser tests on literal CSV + a grep showing no `header(` call.
- [ ] `AlpacaMarketData.dailyCloses` test asserts the query string contains `timeframe=1Day`, `feed=sip`,
      `adjustment=raw` and that a bar dated today is dropped — evidence: test name.
- [ ] Registered in market-data `TemporalWorkerConfig.worker(...)`; the impl's public constructor is `@Autowired`
      because a test constructor exists — evidence: diff.
- [ ] `mvn -pl contract/java,services/market-data spotless:apply` then `mvn -pl contract/java,services/market-data -am
      test` green — evidence: BUILD SUCCESS.
**Failure checklist (STOP and report):**
- [ ] Any method throws to the caller on missing data instead of returning a reason.
- [ ] The VIX request would carry any identifying header or query parameter.
- [ ] `CondorMarketActivity` / `CondorMarketActivityImpl` are modified.
- [ ] A test needs a mock of a class internal to market-data (anything other than `MarketDataProvider`, the HTTP
      source, or `Clock`).

### Step 3 (Phase 1) — Schema field, session workflow, schedule, audit rows
**Goal:** with `bounce_entry_et` set on a paper strategy, a schedule exists and the session audits a decision per fund
and quote marks on signal days, and cannot place an order.
**Blocked by:** Steps 1 and 2.
**Seams:**
- `BounceSessionWorkflow.run(BounceSessionWorkflowInput)` under `TestWorkflowEnvironment` with mocked
  `StrategyActivities`, `MarketCalendarActivities`, `EventDayActivities`, `CondorDayActivities`, `AuditActivities`
  (core queue), `MarketCalendarActivity` (broker queue), `BounceMarketActivity` + `GetOptionQuoteActivity` (market-data
  queue) — catches wrong skip order, missing audit rows, wrong marks, any exec call (nothing on the broker queue but the
  calendar, so an exec call times out and fails the test); misses real schedule firing.
- `BounceScheduleBootstrapper.fireTime(config)` / `runWith(ScheduleClient)` as in `CondorScheduleBootstrapperTest` —
  catches wrong lead, non-paper acceptance, stale-id reaping.
- Contract round trip: `RoundTripTest` strategy-config case with `bounce_entry_et`.
**Success checklist:**
- [ ] `contract/schemas/strategy-config.json` gains `bounce_entry_et` (string, the `_et` pattern, description names
      the strategy and "null = off, paper only"); `contract/python/regen.sh` and `python3
      scripts/gen-config-field-manifest.py` run and `git status` shows only their expected outputs changed — evidence:
      `git diff --stat`.
- [ ] `WorkflowIds.bounceSessionPrefix(tenant, strategy)` added beside `condorSessionPrefix` — evidence: diff.
- [ ] Bootstrapper: `fireTime` = entry − 1 min; null for null field, `enabled=false`, non-`-paper` target; a stale id
      with the same prefix is deleted and the desired id created Mon–Fri `America/New_York` — evidence: test names.
- [ ] Session skips, each with a `BounceSessionSkip` audit row: `strategy_disabled`, `dark_config`,
      `non_paper_broker_target`, `market_closed` (today not in `tradingDays`), the event reason (`fomc`/`cpi`/`jobs`/
      `event_calendar_expired`), `half_day`, `late_start` (more than 2 min past entry) — evidence: one test each.
- [ ] Normal day: exactly one `BounceDecision` row per fund with subject keys `et_date, symbol, price, price_at,
      prev_close, prev_close_date, change_pct, ema10, closes_used, decision (C|P|null), reason, vix_close, vix_date,
      size_multiplier, size_reason, expiry, max_contracts` — evidence: captured `AuditEvent`s.
- [ ] Signal day: `pickContract` called with target = 0.002 × price, then `BounceQuote` rows with `mark` =
      `entry`, `entry+2m`, `entry+4m`, `next_open` (09:45 ET of the next trading day from the calendar), each with
      `occ, bid, ask, mid, quote_at, reason`; the `next_open` mark arrives after `env.sleep` across the night —
      evidence: captured events in order.
- [ ] Missing price, stale closes (last close date ≠ previous trading day), missing VIX each produce a decision row
      with a reason and, for VIX, `size_multiplier=0.5` — evidence: test names.
- [ ] `grep -c "ExecActivities\|OrderIntent\|placeOrder\|CondorExecActivity"
      services/orchestrator/src/main/java/com/ohmytradeagent/orchestrator/workflows/BounceSessionWorkflowImpl.java`
      prints 0 — evidence: command output.
- [ ] `BounceSessionWorkflowImpl` and `BounceScheduleBootstrapper` registered / discoverable (worker registration in
      the orchestrator `TemporalWorkerConfig`; bootstrapper is a `@Component @Profile("!test")`) — evidence: diff.
- [ ] `mvn -pl contract/java,services/market-data,services/orchestrator spotless:apply`, then `mvn -pl
      contract/java,services/market-data,services/orchestrator -am test`, `cd contract/python && uv run pytest -q`,
      and a re-run of both generators leaving `git status` clean — evidence: outputs.
**Failure checklist (STOP and report):**
- [ ] The session needs an exec activity stub or `ExecActivitiesFactory` for anything.
- [ ] A Condor class must change to make this work.
- [ ] The field must be added to any onboarding template, preview screen, or dev tenant YAML to pass a test.
- [ ] An existing test must be weakened or deleted.
- [ ] The workflow reads `System.currentTimeMillis()`, `LocalDate.now()`, or `Clock` directly.

### Step 4 (Phase 2, `feat/next-session-exit`) — Schema fields and the pure resolver
**Goal:** `next_session_exit_et` exists on both schemas with regenerated artifacts, and `NextSessionExit.resolve`
answers every calendar case from literal inputs.
**Blocked by:** none.
**Seams:**
- `NextSessionExit.resolve(ZonedDateTime nowEt, LocalTime exitEt, List<LocalDate> tradingDays)` → `Duration` (positive
  / `ZERO` = due now / null = unresolvable) — catches calendar logic errors; misses workflow wiring (Step 5).
- `RoundTripTest` for `StrategyConfig` and `PositionWorkflowInput` with the field.
**Success checklist:**
- [ ] `next_session_exit_et` added to `strategy-config.json` and `position-workflow-input.json` (string, `_et`
      pattern, optional; description says the timer arms only when set and legacy inputs replay unchanged) — evidence:
      diff; `regen.sh` + manifest script outputs committed; `uv run pytest -q` green.
- [ ] Resolver cases, each a named test with literal dates: Friday 15:55 → Monday exit; Thursday with Friday holiday →
      Monday; pre-open same trading day (08:00) → today; time passed and market open (10:00 on a trading day) → `ZERO`;
      after close (17:00) → next trading day; Saturday → Monday; early-close day next (timer still at `exitEt`, the
      resolver has no close times); `tradingDays` empty → null — evidence: test names.
- [ ] `mvn -pl contract/java,services/orchestrator spotless:apply`; `mvn -pl contract/java,services/orchestrator -am
      test` green — evidence: BUILD SUCCESS.
**Failure checklist (STOP and report):**
- [ ] The resolver needs wall-clock or activity access (it must be pure).
- [ ] Either schema's existing property changes.

### Step 5 (Phase 2) — PositionWorkflow sells next session; adoption and carry
**Goal:** a lot with `next_session_exit_et` is sold at the resolved time with reason `next_session` through the bounded
limit then market path; legacy lots are untouched; adopted lots get the field; carry-forward keeps it.
**Blocked by:** Step 4.
**Seams:**
- `PositionWorkflowImpl.run` under `TestWorkflowEnvironment` with a pinned clock (`TestEnvironmentOptions.setInitialTime`,
  precedent `ReconciliationWorkflowImplTest`), mocked `ExecActivities`, `MarketCalendarActivity` on the broker queue,
  `GetOptionQuoteActivity` on the market-data queue — catches wrong timer, wrong reason, market order missing after a
  partial, loop not exiting; misses real broker behaviour.
- `AdoptionWorkflowImplTest` captured `PositionWorkflowInput` — catches the field not being passed.
- `PositionWorkflowImplContinueAsNewTest` — the carried run's input carries the field and re-arms.
- `WorkflowReplayer` over every fixture in `src/test/resources/temporal/replay/` — catches a new command on legacy
  histories.
- `PositionWorkflowCarryForwardClassificationTest` — forces `nextSessionFired` into `BARRIER_ZERO` and the new
  version constant into the acknowledged set.
**Success checklist:**
- [ ] Friday 15:56 ET start, `tradingDays` = [Fri, Mon], `next_session_exit_et=09:45`: after `env.sleep(3 days)` the
      first `placeOrder` is a SELL of the whole lot with a non-null limit, intent key ends `:exit:flatten-next_session`,
      audit kinds `NextSessionFlattenRequested` then `NextSessionFlattened`, workflow completes — evidence: test name +
      captured intents.
- [ ] Time passed and market open (start Tuesday 10:00 ET, exit 09:45, Tuesday in `tradingDays`): the flatten is placed
      right after the first fill confirms, with no timer — evidence: test; history shows no `TimerStarted` for it.
- [ ] After close (start 17:00): sells next trading day at 09:45 — evidence: test.
- [ ] Partial then market: `exit_market_fallback_secs=30`, limit fills 2 of 5, after 30 s a cancel then a `placeOrder`
      with null limit for 3 — evidence: captured intents in order (mirror the existing limit-then-market test).
- [ ] Null field: no `TradingDays` activity, no new timer; `PositionWorkflowImplTest` and
      `PositionWorkflowImplWatchlistExitTest` pass unchanged — evidence: test run.
- [ ] `buildCarryForwardInput` copies the field; the continue-as-new test asserts the carried input has it and the new
      run arms the timer — evidence: test.
- [ ] `AdoptionWorkflowImpl.buildInput` sets it from `config.getNextSessionExitEt()`; `AdoptionWorkflowImplTest`
      asserts the started input carries it — evidence: test.
- [ ] `rollBarrierHolds()` includes `!nextSessionFired`; classification test green with `nextSessionFired` in
      `BARRIER_ZERO` and `VERSION_NEXT_SESSION_EXIT` acknowledged — evidence: test run.
- [ ] All replay tests pass: `mvn -pl services/orchestrator test -Dtest='*ReplayTest'` — evidence: counts.
- [ ] Teeth: with the arm block's guard temporarily changed to ignore the null field AND the version marker (so the
      block runs on a legacy history), `PositionWorkflowImplLegacyReplayTest` fails with a non-determinism error (an
      unrecorded activity/timer command); the change is reverted — evidence: the failing output pasted into the PR
      body with the one-line temporary diff. (Every recorded history has a null field, so bypassing only the marker
      cannot fail; the null guard is the load-bearing gate, the marker the repo convention.)
- [ ] `mvn -pl contract/java,services/orchestrator spotless:apply`; `mvn -pl contract/java,services/orchestrator -am
      test` green — evidence: BUILD SUCCESS.
**Failure checklist (STOP and report):**
- [ ] Any existing replay fixture fails and the fix would be re-recording it.
- [ ] The null-field guard bypass does NOT make the legacy fixture fail (the gate is toothless; redesign before merging).
- [ ] A copytrade or watchlist test needs a stub for `MarketCalendarActivity` to pass (means the activity is called when
      the field is null).
- [ ] `flattenRemaining` has to treat `next_session` as an immediacy (market) reason to make a test pass.
- [ ] Any live-tenant path gains new behaviour without the field (it is only set by adoption from a config that has it,
      and no live config has it).

## Repo gates

- `spotless:apply` on every touched module before each commit (`contract/java`, `services/market-data`,
  `services/orchestrator`); CI fails otherwise.
- Run tests with `mvn ... test` (never `surefire:test`). Testcontainers tests (`*IT`) cannot run on this machine (no
  Docker); do not install anything; CI covers them.
- Schema edit → three artifacts: Java (built by jsonschema2pojo, nothing to commit), `contract/python/regen.sh`
  (commit models; CI `python` job asserts no drift), `python3 scripts/gen-config-field-manifest.py` (commit
  `dashboard/lib/strategyConfigFields.generated.ts`; CI `config-fields-manifest` job asserts no drift).
- Second PR to merge: rebase onto `main`, hand-resolve only `strategy-config.json`, then regenerate both generated files
  and commit; never hand-merge generated output.
- Two-constructor Spring beans carry `@Autowired` on the production constructor.
- New workflow and activity types registered in the respective `TemporalWorkerConfig` (orchestrator: workflow type;
  market-data: activity impl).
- Temporal replay: Phase 2 changes to `PositionWorkflowImpl` keep every legacy history byte-identical; the version
  constant name is pinned by test; fixtures must be shown to fail without the gate (Step 5).
- Rollout: Phase 1's market-data image deploys before the orchestrator image (new activity on the market-data queue).
  Phase 2 is orchestrator-only. Deploy only after operator approval; `deploy.yml` applies per-service manifests only.
- Operator step after Phase 1 deploy (not in the PR): create the `staging_paper` / `closing-bell-bounce-v1` row with
  the schema's required fields (`broker_target=alpaca-paper`, `max_signal_age_*`, `max_positions=2`,
  `capital_weight=0.08`, `min_contracts=1`, `max_contracts=100`), `skip_event_days=true`, `eod_force_flatten=false`,
  `exit_market_fallback_secs=60`, and `bounce_entry_et="15:55"`. `next_session_exit_et="09:45"` is written only once
  Phase 2 is deployed (Phase 3 is what spawns lots that use it).
- New strategy id appears in no onboarding template, preview screen or dev YAML.
- KISS / surgical: no shared abstraction over the condor; copy the pattern with different constants.

## Open questions

1. **Entry time is config, rules are constants.** `bounce_entry_et` (like `condor_entry_et`) sets the schedule; the
   design's "15:55 ET" is the operator's value, not a code constant. Assumption: config, ET, as the design's settings
   table says.
2. **Early-close check via `CondorDayActivities.eventSkipReason(today, false)`.** It is the only non-static access to
   `isHalfDay`. Assumption: reuse the activity as-is (no condor code changes); a tiny new activity would be a
   duplicate.
3. **Price-now source.** `MarketDataProvider.snapshotEquityTrade` (last trade with its own timestamp) versus the NBBO
   mid from `latestEquityQuote`. The page used a 2:55 PM trade/bar price. Assumption: last trade; its time is recorded.
4. **EMA warm-up length.** 120 daily closes; seed influence (9/11)^119 ≈ 4e-11, far below any decision tie.
   Assumption: 120, a constant.
5. **Contract-pick proxy for "traded in the prior 10 minutes".** Two-sided quote (bid > 0, ask > 0) and mid distance.
   Assumption: as stated, recorded in the audit subject as `pick_basis=quote_mid`.
6. **Version marker for Phase 2.** The design says version-gated; the null-field guard alone keeps every recorded
   history unchanged (no history carries the field), so the marker is belt-and-braces. Assumption: keep the marker per
   the approved design, with the teeth check defined on the null guard.
7. **"Market open" for due-now ignores early closes** (`tradingDays` has no close times). On an early-close afternoon a
   due-now flatten rests until the flatten path's own next-session retry. Assumption: acceptable for paper; noted in
   the javadoc.
8. **Where `pickContract`'s selection lives.** `BounceRules` is in the orchestrator; market-data cannot import it.
   Assumption: the selection is a small static in the market-data impl, tested there, with the orchestrator test in
   Step 1 testing the same rule on synthetic data — or the selection moves to the contract module if the builder
   prefers one copy. Either is acceptable; state which in the PR.
9. **Overnight mark when the session wakes late** (worker outage past 09:45 ET). Assumption: read anyway and record
   the actual `quote_at`; no skip.
