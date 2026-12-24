# PLAN — 2026-12-24 bounce-phases-3-4-build

Spec issue: https://github.com/ridopark/oh-my-tradeagent/issues/1134

Build plan for Phases 3 (paper orders) and 4 (/live view) of `docs/plans/PLAN-2026-12-23-closing-bell-bounce-paper.md`.
Phases 1 and 2 are merged (`docs/plans/PLAN-2026-12-23-bounce-phases-1-2-build.md`, amendments A1–A5 apply). Code read at
`origin/main` 8337cac9 in the `bounce-orders` worktree.

Two PRs:

| Phase | Branch | Worktree | Steps | Deploys |
|---|---|---|---|---|
| 3 — paper orders | `feat/bounce-paper-orders` (this worktree) | `.claude/worktrees/bounce-orders` | 1, 2, 3, 4 | orchestrator only |
| 4 — /live view | `feat/bounce-live-view`, branched from `origin/main` | a new worktree | 5, 6 | tenant-dashboard-bff, dashboard |

Phase 4 reads only `audit_log` rows and the existing open-positions read, so it does not depend on Phase 3 being merged; it
must render correctly against today's record-only rows and gain the order rows when they appear.

## Production state this plan must respect

`staging_paper` / `closing-bell-bounce-v1` is ALREADY enabled in the DB and recording: `broker_target=alpaca-paper`,
`capital_source=account_equity`, `capital_weight=0.08`, `max_positions=2`, `max_contracts=100`, `bounce_entry_et=15:55`,
`eod_force_flatten=false`, `exit_market_fallback_secs=60`, `next_session_exit_et` unset. A green PR may be merged and
deployed by another automation without asking. Therefore: deploying Phase 3 must place no order. Orders need a new setting
that is absent from that row today, and absent/false means exactly today's behaviour.

## Orchestrator amendments (these win over anything below)

- **B1. A cancel with no reported fill is not proof of no fill.** `ExecActivitiesImpl.cancelOrder` returns a plain `CANCELLED` with null
  `filled_qty` when its fill read fails. So after every `CANCELLED` without a fill (at the re-price and at the deadline), read
  `brokerGetPositionByOcc` again. The holdings check proved the account did not hold the contract before the order, so a position now is
  this order's fill: book `min(position qty, ordered qty)` and place nothing more. If that read fails: no replacement order; at the
  deadline audit `BounceEntryUnfilled(reason=fill_unknown)`. Tests: position appears after a plain cancel -> booked, one `placeOrder`
  only; position read fails -> no replacement.
- **B2. `placeOrder` can fail or answer with a failure.** A returned rejected/failed state -> `BounceEntryUnfilled(reason=rejected)`, no
  polling. An exception after retries is ambiguous (the broker may hold the order): treat the order as possibly live, go to the
  cancel-and-check path, never place under a new key. Tests for both.
- **B3. No buy after the window.** Check `Workflow.currentTimeMillis() < cancelAt` immediately before each `placeOrder`; otherwise
  `BounceEntrySkipped(too_late)` (or no replacement). A child delayed by a worker outage must not buy the next morning.
- **B4. Every activity stub in the child has a schedule-to-close bound** (about 20 s before the order; the live-order audit bound as
  written), so a dead worker queue cannot park it.
- **B5. Starting a child must not delay the second fund.** Start it asynchronously and handle the start result without waiting inside the
  fund loop; collect start failures before the +2 min mark.
- **B6. At the deadline, a cancel that is not confirmed** gets one more `cancelOrder` 5 s later before giving up. If it still is not
  confirmed, leave it to recon as planned: `AdoptionWorkflowImpl` sets the sale time from `next_session_exit_et`.
- **B8. One settle routine for every cancel.** After the first `placeOrder` attempt, the child may only end in one of four ways: a
  `PositionWorkflow` owns what was filled; the broker confirmed nothing was filled and nothing is working; an ERROR row says the state is
  unknown; an ERROR row says the order is still live. `BounceEntrySkipped` is never written after a `placeOrder` attempt.
  `settle(key, limit)` returns `FILLED(qty, price)`, `NONE`, `UNKNOWN` or `LIVE`:
  1. `cancelOrder(key)`. State `FILLED`, or `CANCELLED` with `filled_qty > 0` -> `FILLED`.
  2. `CANCELLED`, `EXPIRED` or `ERRORED` without a quantity (also `FILLED` with a null quantity) -> read the position AND the open orders.
     Position qty > 0 -> `FILLED(min(position, ordered), avg_entry_price)`. Open order on the OCC -> `LIVE`. Both reads succeeded and
     found nothing -> `NONE`. Either read failed -> `UNKNOWN`.
  3. Any other state -> `LIVE`. `cancelOrder` threw -> do the two reads: position held -> `FILLED`; otherwise `UNKNOWN`, or `LIVE` if an order shows.
  A replacement is placed only on `NONE`. `UNKNOWN` and `LIVE` at the re-price: no replacement; keep watching the original.
- **B9. The deadline does not give up on a live order.** At `cancelAt`, call `settle`; on `LIVE` or `UNKNOWN` repeat every 15 s for up to 20
  minutes (SPY and QQQ options trade until 16:15 ET). This replaces B6. After that: book any position found; audit the rest at ERROR.
- **B10. B4 does not apply to `cancelOrder` and `getOrderStatus`.** With a live order, waiting for the broker worker to come back is right.
  A thrown `getOrderStatus` is ignored until the next poll. `placeOrder` keeps the factory's 180 s bound.
- **B11. After a fill, no helper failure may stop the hand-off.** A failed owner-running check means "start it"; "already started" means it
  has an owner and is not an error; `onFill` and `cachePositionMapping` failures are caught and audited. A failed start is retried a few
  times, then audited at ERROR.
- **B12. The paper check reads the current config as well as the input,** and refuses when they differ.
- **B7. Open questions 1-12: the defaults are accepted.**

## Goal

Phase 3: when the operator sets `bounce_place_orders=true` AND `next_session_exit_et` on a `-paper` strategy, a signal day
buys the chosen SPY/QQQ contract with a limit at the ask between 15:55 and 15:59 ET (one re-price after 60 s, at most 10 %
above the first price, remainder cancelled at 15:59), books whatever filled into a `PositionWorkflow` whose
`scheduled_exit_at` is `next_session_exit_et` on the next trading day, and keeps recording exactly as Phase 1 does whether
or not an order is placed or fails. With the setting absent, nothing changes.

Phase 4: /live shows, for this strategy, today's decision per fund in plain words, the contract picked, the open lot with
its planned sale time, and past trades with the recorded buy-at-ask / sell-at-bid percent, all times in Central, no buttons.

**Done when:**
- `grep -c "ExecActivities\|OrderIntent\|placeOrder\|CondorExecActivity" services/orchestrator/src/main/java/com/ohmytradeagent/orchestrator/workflows/BounceSessionWorkflowImpl.java` still prints `0`.
- `mvn -pl services/orchestrator test -Dtest='BounceSessionWorkflowImplTest,BounceSessionWorkflowImplReplayTest,BounceEntryWorkflowImplTest'` is green, and the
  replay test is shown to FAIL (non-determinism) when the child-start block's null-config guard and version marker are both bypassed (evidence in the PR body).
- `BounceEntryWorkflowImplTest` shows: full fill → one `PositionWorkflow` started with `scheduled_exit_at` set, `eod_force_flatten=false`, `tp_ratio=null`,
  `qty` = filled qty; no fill → one cancel, no position; partial at the deadline → position with the partial qty; fill during the cancel → position;
  re-run with the same child id → rejected duplicate, no second order; `alpaca-live` target → no `placeOrder`; `bounce_place_orders` null → no `placeOrder`;
  `next_session_exit_et` null → `BounceEntrySkipped(no_exit_time_configured)`; contract already held or already on an open order → skipped.
- `contract/python/regen.sh`, `python3 scripts/gen-config-field-manifest.py` and `spotless:apply` leave `git status` clean; CI `python`,
  `config-fields-manifest` and `KindRegistryGuardTest` green.
- `docs/plans/PREREG-2026-12-XX-closing-bell-bounce-paper-v1.md` exists (date left as `XX` for the operator to fill on tagging), untagged.
- Phase 4: `GET /api/bounce` for `staging_paper` returns today's two decisions, `open: []` and a `history` list with `quote_pct` from record-only rows;
  `npm run typecheck`, `npm run lint`, `npm run test:lib` green in `dashboard/`; the section renders with no `<button>` and every time string carries `CT`.

## Non-goals

- No live accounts, no alerts, no Buy button, no TQQQ, no QQQ puts, no rule values in /config (all rule numbers stay constants in `BounceRules`).
- No change to `FillDispatcherImpl` or any exec/market-data code (Phase 3 is orchestrator-only; see Open question 1).
- No change to `PositionWorkflowImpl`, `AdoptionWorkflowImpl`, `NextSessionExit`, `BounceRules`' existing methods, `BounceMarketActivity`, or any condor class.
- No widening of the `positionState` query (project memory: widening it can halt and flatten a live account). The sale time shown on /live comes from an audit row.
- No comparison script (the design's Phase 4 second bullet); the /live `history` list carries the same numbers.
- No tagging of the PREREG; no DB writes; no deploy. Tagging and flipping `bounce_place_orders` are operator steps.

## Spec

### Problem Statement
The bounce session decides and records every day but never trades, so the two questions the forward test asks (does the engine pick
the page's trades; how far are real fills from the quoted prices) cannot be answered with real paper fills, and the operator has no
page that shows what the strategy saw, decided and holds.

### Solution
A per-fund child workflow, started by the session only when the new `bounce_place_orders` setting is true, places one bounded limit
order on the paper account and hands the filled lot to `PositionWorkflow` with the Phase 2 `scheduled_exit_at`. The session's own
recording path is untouched. A read-only /live section reads the audit rows and open positions and renders them in plain words.

### User Stories
1. As the operator, I want deploying Phase 3 to change nothing until I set `bounce_place_orders=true`, so that a green PR merged by automation is safe.
2. As the operator, I want orders refused unless `next_session_exit_et` is also set, with an audited reason, so that a lot can never be bought without a sale time.
3. As the operator, I want every order path to refuse a broker target that does not end in `-paper`, in code, at the order step, so that no config mistake reaches real money.
4. As the operator, I want 8 % of live account equity, halved on a high or missing VIX, capped at 100 SPY / 50 QQQ, so that size follows the page's rule.
5. As the operator, I want a limit at the ask, one re-price to the current ask after 60 s capped at +10 %, and the remainder cancelled at 15:59 ET, so that fills resemble the backtest's assumptions.
6. As the operator, I want partial fills and fills that land during a cancel booked as positions, so that nothing the broker filled is left unmanaged.
7. As the operator, I want the lot held overnight (no 15:55 flatten, no stop, no target) and sold at `next_session_exit_et` the next trading day by the Phase 2 path.
8. As the operator, I want a fund skipped when the account already holds or is ordering the same contract, so that copytrade and watchlist lots on the shared account are not confused with bounce lots.
9. As the operator, I want kill switches, the account cap and `max_positions` to apply, so that the bounce obeys the same halts as every other strategy.
10. As the operator, I want a session re-run or replay on the same day to be unable to buy twice per fund, so that a Temporal retry cannot double a position.
11. As the operator, I want a session that is sleeping overnight across the deploy to replay unchanged, so that the deploy does not fail running workflows.
12. As the operator, I want an order failure on one fund to leave the other fund's order and both funds' recording untouched.
13. As the operator, I want the exit's actual fill and the recorded bid at 09:45 both visible, so that paper kindness can be measured.
14. As the operator, I want a short PREREG drafted before the first paper order, so that the test is frozen before it starts.
15. As a viewer of /live, I want today's decision per fund in plain words (move vs yesterday, above/below the average, VIX and size, the contract), so that I can tell a quiet day from a broken one without reading codes.
16. As a viewer of /live, I want the open lot with its planned sale time in Central time, and past trades with buy-at-ask / sell-at-bid percent, so that I can follow the test without SQL.
17. As a viewer of /live, I want the section to work while the strategy only records, and to show nothing misleading when it has no data.

### Implementation Decisions
- **Setting**: `bounce_place_orders` (boolean, optional) on `StrategyConfig`. Description: "Closing Bell Bounce: when true, the daily session may
  place paper orders; null/false = record only. Requires `next_session_exit_et` and a `-paper` broker target." Schema edit regenerates the Java DTO
  (build), Python models and the dashboard field manifest.
- **Separation**: `BounceSessionWorkflowImpl` stays order-free (the Phase 1 grep gate holds). After auditing a fund's decision and entry quote, when
  the orders block is on it computes `scheduledExitAt = NextSessionExit.forFreshEntry(today, exitEt, tradingDays)` and starts a child
  `BounceEntryWorkflow` for that fund. Recording (the +2m, +4m and next-open marks) continues regardless of the children.
- **Orders-on predicate in the session**: version marker `bounce-orders-v1` (read once, unconditionally, at a stable point before the decision loop)
  `>= 1` AND `config.getBouncePlaceOrders() == TRUE`. Then per fund: `next_session_exit_et` null → audit `BounceEntrySkipped(no_exit_time_configured)`;
  `forFreshEntry` null → `BounceEntrySkipped(no_exit_time)`; pick has no OCC or a non-null reason (`no_chain`, `stale_quote`) → `BounceEntrySkipped(<pick reason>)`;
  otherwise start the child. A child start failure (duplicate id = already started today, or any other) is caught with `Promise.handle` and audited
  `BounceEntrySkipped(already_started_today | child_start_failed)`; the session never fails because of a child.
- **Child workflow** `BounceEntryWorkflow` (new type, no version gates), id `WorkflowIds.bounceEntry(tenant, strategy, etDate, symbol)` =
  `t-<tenant>/s-<strategy>/bounce/<etDate>/<SYMBOL>`, started with `WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE` and `PARENT_CLOSE_POLICY_ABANDON`
  (the watchlist session's `startChild` is the precedent). The id is the per-fund-per-day idempotency key. Input (a plain serializable POJO with a
  `schemaVersion`, like `BounceSessionWorkflowInput`): tenant, strategy, etDate, symbol, right, occ, expiry, decision-time bid and ask, size multiplier
  and its reason, `scheduledExitAt` (ISO instant string), `cancelAt` (ISO instant: entry time + `BounceRules.ENTRY_WINDOW`), broker target.
- **Child flow**, each step fail-closed with an audited reason and a normal completion (the child never throws out except on cancellation):
  1. `strategy.get` → refuse unless `enabled != false`, `bounce_place_orders == true`, `broker_target` ends with `-paper`
     (reason `non_paper_broker_target`; this is the order-step refusal the design demands), `next_session_exit_et != null`,
     `capital_source == account_equity` (reason `capital_source_not_account_equity`; the frozen rule is "8 % of equity" and the static base is a
     pod-global $100k, so any other source is a misconfiguration).
  2. `AccountSnapshotActivity` on `broker-<target>` → equity; null/zero → `capital_unavailable`.
  3. Holdings: `ReconciliationExecActivity.brokerGetPositionByOcc(tenant, strategy, occ)` non-null → `already_held`;
     `brokerListOpenOrders(tenant, strategy)` containing the OCC → `already_ordering`. Both are broker truth for the whole account (Alpaca paper is
     single-account per the activity javadoc), which is what the shared-account rule needs.
  4. Risk: new `RiskActivities.checkBounceEntry(tenantId, strategyId, ticker, config, limit, accountCash)` → `RiskActivitiesImpl.runStrategyAgnosticGates`
     (kill switch, account kill switch, `max_positions`, the Issue #6 stream) with `entryNotional(limit, 1)`. Same shape as `checkWatchlistEntry` minus
     the payload. Rejected → `BounceEntrySkipped(risk, reason_code)`.
  5. Size: `capital = equity`; `Sizing.computeContractsWithDeciders(config, equity, ask, sizeMultiplier, ONE)`; `skip` → `BounceEntrySkipped(below_min)`;
     `contracts = min(outcome.contracts, BounceRules.maxContracts(symbol))`. The first limit is the decision-time ask, `OptionTick.round`ed.
  6. Place: `ExecActivitiesFactory.forTarget(brokerTarget).placeOrder(intent)` with `intent_key = <childWfId>:entry`, `signal_id = bounce/<etDate>/<SYMBOL>`
     (also the `entry_signal_id` of the position, so the dispatcher's #819 straggler reroute lands on the right `PositionWorkflow`), `broker_account_id`
     from config, BUY, qty, limit. Audit `OrderSubmitted`.
  7. Fill detection by polling `exec.getOrderStatus(intentKey)` every `BounceRules.FILL_POLL` (5 s) — not by the `onFill` signal (see Open question 1).
     `state == FILLED` → book. At `BounceRules.REPEG_AFTER` (60 s) unfilled: fresh ask from `GetOptionQuoteActivity`; `repegLimit =
     min(round(ask), round(firstLimit × (1 + BounceRules.REPEG_CEILING_PCT)))`; no quote or `repegLimit <= firstLimit` → no re-price (audit
     `OrderCancelRequested(reason=repeg_skipped)` as copytrade does). Else `cancelOrder(intentKey)`: `FILLED` → book (fill during the cancel);
     state not `CANCELLED` (a rejected cancel returns `SUBMITTED`) → audit `OrderCancelFailed`, original stands, no replacement; `CANCELLED` with
     `filled_qty > 0` → book the partial, no replacement; `CANCELLED` with 0 → place `<childWfId>:entry:repeg-1` at `repegLimit`, audit `OrderSubmitted`,
     keep polling that key.
  8. At `cancelAt`: `cancelOrder` on the standing key → `FILLED` → book; `CANCELLED` with `filled_qty > 0` → book partial; `CANCELLED` with 0 →
     `BounceEntryUnfilled`; any other state → one `getOrderStatus` re-check, then `OrderCancelFailed` + `BounceEntryUnfilled(reason=cancel_rejected_order_live)`
     (recon owns the residue; Alpaca day orders expire at the close).
  9. Book: owner-running precheck `positionLookup.isPositionWorkflowRunning(posWfId)` (skip the start if running, audit it); child `PositionWorkflow`
     id `WorkflowIds.position(tenant, strategy, occ, entrySignalId)`; `PositionWorkflowInput`: `qty` = broker-confirmed filled qty, `entry_premium` =
     avg fill price (fallback the limit), `broker_target`, `eod_force_flatten = FALSE` (hard-coded for bounce lots, not read from config),
     `scheduled_exit_at`, `exit_market_fallback_secs` / `exit_floor_abs` / `exit_floor_pct` / `expiry_day_floor` / `flatten_lead_minutes` /
     `exit_reprice_steps` / `exit_reprice_tick` / `force_close_0dte_et` from config, `first_fill_ttl_secs` = `exit_fill_ttl_secs` =
     `pending_ttl_paper_secs` or 90, everything watchlist-exit (`tp_ratio`, `sl_pct`, `tp_partial_fraction`, `trail_giveback_pct`,
     `no_progress_time_stop_secs`, `force_close_eod_et`) null. Start async, wait for the execution, forward a synthesized `FillSignalPayload`
     via `child.onFill` (the watchlist's `handleTtlFilledAdoption` shape), `positionLookup.cachePositionMapping`. Audit `EntryFilled` with
     `symbol, et_date, option_symbol, filled_qty, avg_fill_price, limit_price, ask_at_decision, contracts_ordered, equity, size_multiplier,
     size_reason, scheduled_exit_at, position_workflow_id, outcome=FILLED`, `correlation_id = entrySignalId`.
- **Audits while an order is live** (between `placeOrder` and the last cancel/book) go through a bounded audit stub (10 s start-to-close, 45 s
  schedule-to-close, 3 attempts) and swallow non-cancellation failures — `CopytradeSignalWorkflowImpl.logAuditWhileOrderLive` is the precedent
  and the project memory ("an audit write can wedge a live order") the reason.
- **Audit kinds**: reuse `OrderSubmitted`, `EntryFilled`, `OrderCancelRequested`, `OrderCancelFailed` with the subjects the watchlist uses, plus
  `symbol` and `et_date`; add neutral kinds `BounceEntrySkipped` (`symbol, et_date, reason, detail, reason_code`) and `BounceEntryUnfilled`
  (`symbol, et_date, intent_key, broker_order_id, option_symbol, qty, limit_price, reason`) to `AuditEventKinds.ALL_KINDS` (not in any lifecycle group).
- **Why the lot is not sold early** (checked against `PositionWorkflowImpl` at 8337cac9): the blanket EOD timer arms only on an explicit
  `eod_force_flatten=true` under `VERSION_EOD_FLATTEN_OPT_IN` (we pass `FALSE`); the stop / target / chandelier / no-progress time stop / premium
  feed arm only when `tp_ratio != null` (we pass null); the expiry-close and expiry-lead timers key off the OCC's expiry, which the rule puts at
  least 4 calendar days out; `VERSION_EXPIRE_WORTHLESS_NO_TIMER` needs expiry ≤ today; the first-fill TTL is satisfied by the forwarded fill.
  What CAN sell it early and is accepted by the design: the account loss cap, a per-strategy kill-switch trip, and operator buttons.
- **Replay**: the session's new block is reached only with `bounce_place_orders == true` in the RECORDED `strategy.get` result (absent from every
  history recorded before the deploy) and the marker `>= 1`; a `BounceSessionWorkflow` history recorded from the Phase 1 code becomes a replay
  fixture, generated with the repo's one-shot `@EnabledIfSystemProperty(named = "generate.legacy.fixture")` pattern
  (`CondorHoldWorkflowImplReplayTest`). The child is a new type: no gates.
- **Deploy**: orchestrator only. Not between 15:50 and 16:05 ET (a child may hold a live order). Operator steps after deploy, in order: tag the PREREG,
  then set `next_session_exit_et="09:45"` and `bounce_place_orders=true` on the `staging_paper` row by DB CAS. Nothing in this PR writes config.
- **Phase 4 BFF**: `GET /api/bounce` (`BounceController` + `BounceReader` in a new `tdbff/bounce` package) on `orchestratorDsl`. Strategies: the
  tenant's `strategy_config` ids (`TenantStrategyResolver`) that have at least one `BounceDecision` row. Rows: `audit_log` for (tenant, strategy),
  kinds `BounceSessionSkip, BounceDecision, BounceQuote, BounceEntrySkipped, OrderSubmitted, EntryFilled, BounceEntryUnfilled, OrderCancelFailed,
  NextSessionFlattenRequested, NextSessionFlattened, PositionClosed`, from 2026-12-23, ordered by `occurred_at, id`, `limit 5000`; at the cap the
  answer is `unknown` (the #1129 rule), never a partial derivation. Response per strategy: `et_date`, `today` (session skip reason if any; per fund:
  decision inputs from `BounceDecision`, the entry `BounceQuote` (occ, bid, ask), and the entry outcome: `recording_only | skipped | ordered |
  filled | unfilled` with reason, qty, limit, fill price, `scheduled_exit_at`), `open` (from `PositionsReader.openPositions(tenant)` filtered to the
  strategy, joined to its `EntryFilled` row for `scheduled_exit_at`), `history` (one row per past (et_date, symbol) with an entry `BounceQuote`:
  `ask_entry`, `bid_next_open`, `quote_pct = (bid_next_open − ask_entry) / ask_entry`, and when traded `fill_price`, `sell_price` from the
  `NextSessionFlattened` subject as `PositionWorkflowImpl` writes it (read the emitter, do not guess the key), `fill_pct`). Codes, not prose: wording
  lives in the dashboard.
- **Phase 4 dashboard**: `lib/bounce.ts` (pure: code → plain words, percent formatting, `ctClock(iso)` = `America/Chicago` `HH:MM CT`, with
  `lib/bounce.test.mjs`); `lib/bff.ts getBounce()`; `components/BounceBoard.tsx` rendered server-side in `app/live/page.tsx` below the watchlist
  board, hidden when the BFF reports no bounce strategy, "unavailable" (not empty) when the read fails or hits the cap. No buttons, no client
  island, no polling beyond the page's existing `LiveRefresh`.

### Testing Decisions
- Workflows under `TestWorkflowEnvironment` with mocked activities on three queues (`orchestrator-core`, `broker-alpaca-paper`,
  `market-data`), the Phase 1 `BounceSessionWorkflowImplTest` harness and `WatchlistTriggerWorkflowImplTest.RecordingPositionWorkflowImpl`
  (a test `PositionWorkflow` that records its input) as prior art. No mocks of internals; a test drives the child through `ExecActivities` /
  `GetOptionQuoteActivity` / `AccountSnapshotActivity` / `ReconciliationExecActivity` / `RiskActivities` mocks and observes captured `OrderIntent`s,
  `AuditEvent`s and the recorded `PositionWorkflowInput`.
- A new `RiskActivitiesBounceEntryTest` covers `checkBounceEntry` with the fixtures of `RiskActivitiesWatchlistEntryTest` (kill switch, account kill switch, max positions).
- Replay: `WorkflowReplayer.replayWorkflowExecutionFromResource` over the new fixture plus every existing fixture; teeth proven by a temporary bypass.
- BFF: a unit test of `BounceReader`'s derivation from literal rows (the `WatchlistLegOutcomesTest` pattern) plus a `@WebMvcTest` of the controller.
- Dashboard: `node --test` on the pure helpers; `tsc --noEmit`; `next lint`.

### Out of Scope
Live accounts, alerts, rules in config, a separate paper account, exec/market-data changes, `PositionWorkflowImpl` changes, the comparison script, tagging.

### Further Notes
- 15:55 ET = 2:55 PM CT and 09:45 ET = 8:45 AM CT in every US DST state; the page shows Central, config stays ET.
- The entry fill signal for a `/bounce/` id is routed by `FillDispatcherImpl` to a `/sig/...` id that does not exist, then rerouted to
  `WorkflowIds.position(tenant, strategy, occ, signal_id)`. With `signal_id = entry_signal_id` that reroute reaches the lot once it exists
  (the #819 growth path, capped at ordered qty) and is dropped with a benign log before that. Polling makes the child independent of it.
- `max_positions=2` counts this strategy's open `PositionWorkflow`s; a lot still open after its sale time blocks the next day's entry on that fund,
  which is the intended fail-closed behaviour (the design's STOP condition).

## Steps

### Step 1 (Phase 3) — Fixture of the Phase 1 session, the setting, the ids, the risk gate
**Goal:** a replay fixture of the pre-Phase-3 session exists and passes; `bounce_place_orders` exists on the schema with regenerated artifacts;
`WorkflowIds.bounceEntry` and `RiskActivities.checkBounceEntry` exist and are tested. No behaviour change anywhere.
**Blocked by:** none. MUST be the first commit: the fixture is recorded from the session code as it is at 8337cac9, before Step 3 touches it.
**Seams:**
- `BounceSessionWorkflowImplReplayTest` (new): `WorkflowReplayer.replayWorkflowExecutionFromResource("temporal/replay/bounce-session-pre-orders-history.json", BounceSessionWorkflowImpl.class)`
  — catches any new command Step 3 adds on a history whose config lacks the field; misses a fresh run (covered by the unit tests).
- `RiskActivities.checkBounceEntry(...)` through a new `RiskActivitiesBounceEntryTest` (copy of `RiskActivitiesWatchlistEntryTest`'s setup) — catches a gate left out; misses the workflow wiring (Step 2).
- `WorkflowIds.bounceEntry` through `WorkflowIdsTest` — catches a shape that would collide with `/pos/`, `/wl/` or `/sig/` parsing.
- `RoundTripTest` strategy-config case with `bounce_place_orders`.
**Success checklist:**
- [ ] `services/orchestrator/src/test/resources/temporal/replay/bounce-session-pre-orders-history.json` committed; recorded by a one-shot generator test
      (`@EnabledIfSystemProperty(named = "generate.legacy.fixture", matches = "true")`, precedent `CondorHoldWorkflowImplReplayTest.regeneratePreSettlementCashFixture`)
      that drives a SIGNAL day with a valid pick through the four marks on the unmodified session code — evidence: the file's event list contains
      `BounceDecision` and four `BounceQuote` audit `ActivityTaskScheduled` events and ends with `WorkflowExecutionCompleted`; `git log` shows it in the first commit.
- [ ] `BounceSessionWorkflowImplReplayTest` passes against the unmodified session — evidence: `mvn -pl services/orchestrator test -Dtest=BounceSessionWorkflowImplReplayTest`.
- [ ] `contract/schemas/strategy-config.json` gains `bounce_place_orders` (boolean, optional, description as in Implementation Decisions); `contract/python/regen.sh`
      and `python3 scripts/gen-config-field-manifest.py` run; `git diff --stat` shows only the schema, `contract/python/.../strategy_config.py` and
      `dashboard/lib/strategyConfigFields.generated.ts` — evidence: the diffstat; `cd contract/python && uv run pytest -q` green.
- [ ] `WorkflowIds.bounceEntry(tenant, strategy, etDate, symbol)` returns `t-<tenant>/s-<strategy>/bounce/<etDate>/<SYMBOL>`; a test asserts
      `occFromPosition` and `entrySignalIdFromPosition` return null for it and that `position(t, s, occ, "bounce/2026-12-24/SPY")` round-trips the signal id — evidence: test names.
- [ ] `RiskActivities.checkBounceEntry(String, String, String, StrategyConfig, BigDecimal, BigDecimal)` delegates to `runStrategyAgnosticGates`; tests:
      tripped strategy kill switch → `KILL_SWITCH_*`, tripped account kill switch → rejected, `countOpen >= max_positions` → `MAX_POSITIONS_EXCEEDED`,
      otherwise approved — evidence: test names in `RiskActivitiesBounceEntryTest`.
- [ ] `mvn -pl contract/java,services/orchestrator spotless:apply`; `mvn -pl contract/java,services/orchestrator -am test` green — evidence: BUILD SUCCESS.
**Failure checklist (STOP and report):**
- [ ] The generator cannot drive a signal day through all four marks with the existing mocks (means the Phase 1 harness is not reusable; redesign the fixture before continuing).
- [ ] Any existing schema property changes, or a generated file needs a hand edit.
- [ ] `checkBounceEntry` needs anything beyond `runStrategyAgnosticGates` to pass its tests.
- [ ] Any file under `services/exec`, `services/market-data` or the condor classes changes.

### Step 2 (Phase 3) — `BounceEntryWorkflow`: guards, holdings, size, order, re-price, cancel, book
**Goal:** given a fund decision, the child places one bounded paper limit order and books whatever filled into a `PositionWorkflow` with
`scheduled_exit_at`, refusing every unsafe case with an audited reason and never throwing.
**Blocked by:** Step 1.
**Seams:**
- `BounceEntryWorkflow.run(BounceEntryWorkflowInput)` under `TestWorkflowEnvironment` with a pinned clock (`TestEnvironmentOptions.setInitialTime`,
  precedent `ReconciliationWorkflowImplTest`) and mocks: `StrategyActivities`, `RiskActivities`, `PositionLookupActivities`, `AuditActivities` (core);
  `ExecActivities`, `AccountSnapshotActivity`, `ReconciliationExecActivity` (broker queue); `GetOptionQuoteActivity` (market-data); plus
  `RecordingPositionWorkflowImpl` registered on the core queue — catches a missed guard, a second order, wrong qty/limit, a wrong `PositionWorkflowInput`,
  an exception escaping; misses real broker behaviour and the session hand-off (Step 3).
**Success checklist** (each a named test unless stated; `exec.placeOrder` is captured with an `ArgumentCaptor`):
- [ ] Full fill: `getOrderStatus` returns `FILLED(qty=66, avg=1.21)` on the second poll → exactly one `placeOrder` (`BUY`, `qty=66`, `limit=1.20`,
      `intent_key=<childId>:entry`, `signal_id=bounce/2026-12-24/SPY`, `broker_account_id` from config), no `cancelOrder`, one `PositionWorkflow` started
      whose input has `qty=66`, `entryPremium=1.21`, `scheduledExitAt` equal to the input, `eodForceFlatten=false`, `tpRatio=null`, `slPct=null`,
      `noProgressTimeStopSecs=null`, `exitMarketFallbackSecs=60`, `firstFillTtlSecs=90`; `EntryFilled` audited with `scheduled_exit_at` and `position_workflow_id`;
      `cachePositionMapping` called.
- [ ] Sizing: equity 100,000, multiplier 1.0, ask 1.20, `capital_weight 0.08`, `max_contracts 100` → 66 contracts; multiplier 0.5 → 33; QQQ with equity
      1,000,000 → 50 (the constant cap, below config's 100); ask 90.00 with equity 5,000 → `BounceEntrySkipped(below_min)`, no order.
- [ ] No fill: `getOrderStatus` stays `SUBMITTED`; at +60 s the quote ask is 1.25 → `cancelOrder` returns `CANCELLED(filled_qty=0)` → second `placeOrder`
      with key `<childId>:entry:repeg-1`, `limit=1.25`; still unfilled at `cancelAt` → `cancelOrder(repeg-1)` → `BounceEntryUnfilled`, no position.
- [ ] Re-price cap: first limit 1.20, fresh ask 1.40 → replacement limit 1.32 (10 % cap, penny-rounded); fresh ask 1.20 or quote `FAILED` →
      no cancel, no replacement, `OrderCancelRequested(reason=repeg_skipped)`.
- [ ] Fill during the cancel: `cancelOrder` returns `FILLED(filled_qty=66)` → position with qty 66, no replacement, `EntryFilled(recovery=cancel_on_filled)`.
- [ ] Partial at the deadline: deadline `cancelOrder` returns `CANCELLED(filled_qty=20, avg=1.20)` → position with `qty=20`, `EntryFilled(filled_qty=20)`.
- [ ] Rejected cancel: re-price `cancelOrder` returns `SUBMITTED` → `OrderCancelFailed`, NO replacement order, polling continues on the original key;
      at the deadline the cancel again returns `SUBMITTED` and `getOrderStatus` is `SUBMITTED` → `BounceEntryUnfilled(reason=cancel_rejected_order_live)`, workflow completes.
- [ ] Refusals, each with `BounceEntrySkipped(<reason>)` and `verify(exec, never()).placeOrder(any())`: `enabled=false`; `bounce_place_orders` null;
      `bounce_place_orders=false`; `broker_target=alpaca-live` (`non_paper_broker_target`); `next_session_exit_et` null (`no_exit_time_configured`);
      `capital_source=static` (`capital_source_not_account_equity`); equity null (`capital_unavailable`); `brokerGetPositionByOcc` non-null (`already_held`);
      an open order on the OCC (`already_ordering`); `checkBounceEntry` rejected (`risk`, with `reason_code`).
- [ ] Idempotency: starting a second `BounceEntryWorkflow` with the same id while the first runs fails with the duplicate error and the exec mock saw one `placeOrder`.
- [ ] Owner already running: `isPositionWorkflowRunning(posWfId)` true → no second `PositionWorkflow` start, `EntryFilled(note=owner_already_running)`.
- [ ] Activity failure: `AccountSnapshotActivity` throwing on every attempt → `BounceEntrySkipped(activity_failed)`, workflow completes normally (no `WorkflowFailedException`).
- [ ] Audits emitted between `placeOrder` and the final cancel use a stub with `setMaximumAttempts(3)`; a test with `audit.log` throwing after the order is placed
      still reaches `cancelOrder` — evidence: test name.
- [ ] `BounceEntrySkipped` and `BounceEntryUnfilled` added to `AuditEventKinds.ALL_KINDS`; `mvn -pl services/audit test -Dtest=KindRegistryGuardTest` green.
- [ ] `BounceEntryWorkflowImpl` registered in the orchestrator `TemporalWorkerConfig` beside `BounceSessionWorkflowImpl` — evidence: diff.
- [ ] Constants `ENTRY_WINDOW = 4 min`, `REPEG_AFTER = 60 s`, `REPEG_CEILING_PCT = 0.10`, `FILL_POLL = 5 s` live in `BounceRules` — evidence: diff.
- [ ] `grep -c "ExecActivities\|OrderIntent\|placeOrder\|CondorExecActivity" .../BounceSessionWorkflowImpl.java` prints 0 (unchanged in this step).
- [ ] `mvn -pl services/orchestrator,services/audit spotless:apply`; `mvn -pl contract/java,services/orchestrator,services/audit -am test` green — evidence: BUILD SUCCESS.
**Failure checklist (STOP and report):**
- [ ] The child needs the `onFill` signal or a change to `FillDispatcherImpl` to pass a test (the polling design is wrong; report before touching exec).
- [ ] `PositionWorkflowImpl`, `AdoptionWorkflowImpl` or `NextSessionExit` must change.
- [ ] A test needs `eod_force_flatten` read from config, or any watchlist-exit field non-null, to pass.
- [ ] A path exists where a replacement order is placed while the original's state is not broker-confirmed `CANCELLED`.
- [ ] An exception other than cancellation can escape `run`.
- [ ] A test needs a mock of a class internal to the orchestrator (anything other than the activity interfaces listed under Seams).

### Step 3 (Phase 3) — The session starts the children; replay proven
**Goal:** with `bounce_place_orders=true` and `next_session_exit_et` set, a signal day starts one `BounceEntryWorkflow` per fund with the
resolved `scheduledExitAt` and `cancelAt`; with the setting absent the session's commands are byte-identical to Phase 1; the recorded
history replays.
**Blocked by:** Steps 1 and 2.
**Seams:**
- `BounceSessionWorkflow.run` under the Phase 1 harness, with `BounceEntryWorkflowImpl` replaced by a test `RecordingBounceEntryWorkflowImpl`
  registered on the core queue that records its input and returns — catches a missing/wrong child start, wrong `scheduledExitAt`, a child failure
  stopping the marks; misses the real child (Step 2).
- `BounceSessionWorkflowImplReplayTest` (Step 1) — catches a new command on the recorded history.
- `grep` gate on the session file.
**Success checklist:**
- [ ] Setting absent (Phase 1 config): `BounceSessionWorkflowImplTest` passes unchanged; no `BounceEntryWorkflow` started; the audit sequence on a signal
      day is identical to before (compare the captured kinds list in a test) — evidence: test run.
- [ ] Setting true, `next_session_exit_et="09:45"`, SPY signal with a valid pick, trading days `[12-22, 12-23, 12-24, 12-29]`, TODAY 12-23: one child
      started with id `t-staging_paper/s-bounce_v1/bounce/2026-12-23/SPY`, `scheduledExitAt = 2026-12-24T14:45:00Z`, `cancelAt = 2026-12-23T20:59:00Z`,
      occ/bid/ask from the pick, `sizeMultiplier` 1.0; the `entry+2m`, `entry+4m`, `next_open` marks still follow — evidence: recorded input + captured audits.
- [ ] Both funds signal → two children, different ids, in `FUNDS` order.
- [ ] Setting true but `next_session_exit_et` null → `BounceEntrySkipped(no_exit_time_configured)` per signal fund, no child, marks continue.
- [ ] `forFreshEntry` null (trading days end today) → `BounceEntrySkipped(no_exit_time)`, no child.
- [ ] Pick `no_chain` or `stale_quote` → `BounceEntrySkipped(<reason>)`, no child.
- [ ] Child start rejected as duplicate (test starts a `BounceEntryWorkflow` with that id first) → `BounceEntrySkipped(already_started_today)`, the session
      still writes its remaining marks and completes `decided`.
- [ ] The marker `bounce-orders-v1` is read exactly once per run, before the decision loop, on every path that reaches the loop — evidence: diff + the replay test.
- [ ] `BounceSessionWorkflowImplReplayTest` passes.
- [ ] Teeth: with the guard temporarily changed to ignore both the null setting and the marker, the replay test fails with a non-determinism error
      (an unrecorded `StartChildWorkflowExecution` or activity command); the change is reverted — evidence: the failing output and the one-line temporary diff
      pasted in the PR body.
- [ ] `grep -c "ExecActivities\|OrderIntent\|placeOrder\|CondorExecActivity" .../BounceSessionWorkflowImpl.java` prints 0.
- [ ] All replay tests green: `mvn -pl services/orchestrator test -Dtest='*ReplayTest'`.
- [ ] `mvn -pl services/orchestrator spotless:apply`; `mvn -pl contract/java,services/orchestrator,services/audit -am test` green.
**Failure checklist (STOP and report):**
- [ ] The replay fixture fails with the guard in place.
- [ ] The teeth bypass does NOT make the fixture fail (the fixture is toothless — project memory says this has happened twice; redesign the fixture before merging).
- [ ] The session needs an exec stub, `ExecActivitiesFactory`, or `OrderIntent` for anything.
- [ ] `BounceScheduleBootstrapper` or any Phase 1 skip/decision/mark behaviour must change.
- [ ] An existing `BounceSessionWorkflowImplTest` test must be weakened.

### Step 4 (Phase 3, docs only) — PREREG draft and the PR's operator notes
**Goal:** the forward test's preregistration exists in the repo, ready to tag; the PR body tells the operator exactly what to do after deploy.
**Blocked by:** none (parallel with Steps 2–3; same PR).
**Seams:** none (a document). Reviewed against the design doc's rule table and `BounceRules` constants.
**Success checklist:**
- [ ] `docs/plans/PREREG-2026-12-XX-closing-bell-bounce-paper-v1.md` (date `XX` to be set by the operator on tagging) with the sections of
      `PREREG-2026-10-28-market-stop-shadow-v1.md`: Why; Population (every `BounceEntryWorkflow` on `staging_paper` / `closing-bell-bounce-v1` from the
      first trading day after `bounce_place_orders` is set, that day written by the operator); Rules (the design's table verbatim, plus the execution
      rules: limit at the decision-time ask, one re-price after 60 s to the current ask capped at +10 %, cancel at 15:59 ET, partials booked, sale at
      09:45 ET next trading day by bounded limit then market after 60 s); What is measured (per trade: decision inputs, pick, ask at 15:55, fill, bid at
      09:45, sale fill; judged result = buy at the recorded ask, sell at the recorded bid; paper fill result reported alongside); Analysis — one look
      after 30 trades (about seven months), PASS/KILL stated in percent per trade against the backtest comparison ($100,000 → $556,595 with the 100/50
      limits, worst fall −11 %; the $1,730,721 figure has no limits and is not the comparison), engine-vs-page agreement counted; Until then only errors
      are checked; What a PASS would mean (a separate plan, the QuantConnect exam, its own account before any live money) — evidence: the file.
- [ ] The PR body lists, in order: deploy orchestrator outside 15:50–16:05 ET; tag the PREREG; set `next_session_exit_et="09:45"` then
      `bounce_place_orders=true` by DB CAS on the `staging_paper` row; STOP rule: a lot still open 15 minutes after its sale time → set `enabled=false`
      and sell by hand — evidence: PR body.
- [ ] No `git tag` is created; no file outside `docs/` changes in this step — evidence: `git status`, `git tag -l | grep -i bounce` empty.
**Failure checklist (STOP and report):**
- [ ] A rule in the PREREG differs from a `BounceRules` constant or the design table.
- [ ] The step is tempted to write config or tag.

### Step 5 (Phase 4, `feat/bounce-live-view`) — BFF `GET /api/bounce`
**Goal:** the BFF answers today's decisions, the open lot with its sale time, and the quoted/filled history for every bounce strategy of the tenant,
from `audit_log` and the existing open-positions read, and says `unknown` rather than guess.
**Blocked by:** none (branch from `origin/main`; the Phase 3 kinds are named here as strings and simply absent until Phase 3 ships).
**Seams:**
- `BounceReader.read(tenantId, strategyId, List<Row>)` (pure derivation over literal rows, the `WatchlistLegOutcomesTest` pattern) — catches wrong
  joins, wrong percent math, a wrong "today"; misses SQL (covered by the IT pattern if the module has one; otherwise by the controller test's wiring).
- `GET /api/bounce` via `@WebMvcTest(BounceController)` with the reader and `PositionsReader` mocked — catches the response shape and the tenant header handling.
**Success checklist:**
- [ ] Response shape documented in the controller javadoc and asserted by the web test: `{tenant_id, strategies: [{strategy_id, et_date, status: "ok"|"unknown",
      session_skip_reason, funds: [{symbol, decision, reason, price, prev_close, change_pct, ema10, vix_close, size_multiplier, size_reason, occ, bid, ask,
      expiry, entry: {state, reason, reason_code, qty, limit_price, fill_price, scheduled_exit_at, at}}], open: [{workflow_id, contract_symbol, qty,
      entry_premium, scheduled_exit_at}], history: [{et_date, symbol, occ, ask_entry, bid_next_open, quote_pct, fill_price, sell_price, fill_pct, state}]}]}`.
- [ ] Record-only day (literal `BounceDecision` + `BounceQuote` rows, no entry rows): `funds[].entry.state == "recording_only"`, `open == []`,
      `history[0].quote_pct` equals `(bid_next_open − ask_entry) / ask_entry` to 4 dp.
- [ ] Day with `BounceEntrySkipped`: `entry.state == "skipped"` with its reason; with `OrderSubmitted` only: `"ordered"`; with `EntryFilled`: `"filled"`
      with `fill_price`, `qty`, `scheduled_exit_at`; with `BounceEntryUnfilled`: `"unfilled"`.
- [ ] A session skip day (`BounceSessionSkip(fomc)`): `session_skip_reason == "fomc"`, `funds` carry only `symbol`.
- [ ] History: a traded day with `NextSessionFlattened` → `sell_price` from the key `PositionWorkflowImpl` writes (named in the test from the emitter),
      `fill_pct = (sell_price − fill_price) / fill_price`; an untraded signal day → `fill_*` null.
- [ ] Row cap: 5000 rows returned → `status: "unknown"` and no funds/history derived.
- [ ] Open lot: `PositionsReader.openPositions` row with the bounce `strategy_id` → listed with `scheduled_exit_at` from its `EntryFilled` row (matched on
      `contract_symbol`); a position of another strategy → not listed.
- [ ] A tenant with no `BounceDecision` rows → `strategies: []` (the page hides the section).
- [ ] Only `audit_log` and `strategy_config` are read; no Temporal query is added to `PositionWorkflow` — evidence: diff.
- [ ] `mvn -pl services/tenant-dashboard-bff spotless:apply`; `mvn -pl services/tenant-dashboard-bff -am test` green.
**Failure checklist (STOP and report):**
- [ ] Any field needs the `positionState` query widened or a new workflow query.
- [ ] The derivation needs a kind the orchestrator does not emit (check the emitter files, not this plan, for the exact subject keys).
- [ ] A BFF security/filter rule must be loosened for the new route.

### Step 6 (Phase 4) — The /live section
**Goal:** /live shows the bounce section for a tenant whose BFF answer has a bounce strategy: today per fund in plain words, the open lot with its
sale time in Central, and the history table; nothing clickable.
**Blocked by:** Step 5.
**Seams:**
- `lib/bounce.ts` pure helpers under `node --test` (`lib/bounce.test.mjs`): `decisionText`, `reasonText`, `entryText`, `pct`, `ctClock`, `ctDateTime` —
  catches a code left unmapped (must fall back to the raw code, never a guess) and a wrong zone; misses layout.
- `npm run typecheck` and `npm run lint` — catch a prop or import mistake.
**Success checklist:**
- [ ] `ctClock("2026-12-24T14:45:00Z") == "08:45 CT"` and `ctDateTime(...) == "12-24 08:45 CT"`; a DST date (`2026-07-01T13:45:00Z`) gives `"08:45 CT"` — evidence: tests.
- [ ] Wording tests, every code in the orchestrator's skip/decision/entry vocabulary mapped, e.g. `C` → "Buy a call", `P` → "Buy a put", null decision →
      "No trade", `fomc` → "Fed decision day, no trade", `cpi` → "Inflation report day, no trade", `jobs` → "Jobs report day, no trade", `half_day` →
      "Early close, no trade", `market_closed` → "Market closed", `stale_price` / `stale_closes` / `stale_quote` → "…data was stale", `no_chain` →
      "No contract with a two-sided quote", `vix_above_22` → "half size: VIX above 22", `vix_missing`/`vix_stale` → "half size: VIX unavailable",
      `recording_only` → "Recording only, no order", `no_exit_time_configured` → "Sale time not set, recording only", `non_paper_broker_target` →
      "Not a paper account, no order", `already_held` / `already_ordering` → "Account already holds / is ordering this contract", `below_min` →
      "Too small for one contract", `risk` → "Blocked by a risk gate: <code>", `unfilled` → "Not filled by 2:59 PM, cancelled", `cancel_rejected_order_live`
      → "Cancel was refused; order still open"; an unknown code renders as itself — evidence: test names.
- [ ] `BounceBoard` renders: a heading "Closing Bell Bounce (paper)", today's date in CT, per fund one line of inputs ("SPY $579.00, up 0.17% from yesterday,
      below its 10-day average $580.00, VIX 15.0 → full size") and one line of outcome, the contract as `ContractLink` text only; "Open overnight" with
      qty, entry price and "Sells 08:45 CT 12-24"; "Past trades" table with quoted % and filled % — evidence: a rendered-HTML snapshot in the PR body.
- [ ] `grep -c "<button\|onClick\|\"use client\"" dashboard/components/BounceBoard.tsx` prints 0.
- [ ] Section absent when `strategies` is empty; "Bounce view unavailable" when the fetch fails or `status == "unknown"` (never an empty table) — evidence: component tests of the three branches or the pure selector `bounceSectionState()` tested.
- [ ] `lib/bff.ts getBounce()` uses `bffGet` with the page's existing error handling; `app/live/page.tsx` calls it once alongside the other reads with
      `.catch` → unavailable — evidence: diff.
- [ ] `cd dashboard && npm run typecheck && npm run lint && npm run test:lib` green.
**Failure checklist (STOP and report):**
- [ ] Any interactive element or server action is needed.
- [ ] A new client island or a new `app/api` route is needed (server rendering suffices).
- [ ] A wording needs a code the BFF does not send (fix the BFF or the mapping; do not invent data).

## Repo gates

- `spotless:apply` on every touched module before each commit (`contract/java`, `services/orchestrator`, `services/audit`, `services/tenant-dashboard-bff`); CI fails otherwise.
- Tests via `mvn ... test` (never `surefire:test`); `*IT` need Docker and run only in CI.
- Schema edit → three artifacts: Java (built), `contract/python/regen.sh` (commit), `python3 scripts/gen-config-field-manifest.py` (commit); CI `python` and
  `config-fields-manifest` jobs assert no drift. Phase 4 touches no schema.
- New `KIND_X = "..."` constants in orchestrator `*Impl.java` must be in `AuditEventKinds.ALL_KINDS` (`KindRegistryGuardTest`).
- New workflow types registered in the orchestrator `TemporalWorkerConfig`. Two-constructor Spring beans carry `@Autowired` on the production constructor (none planned).
- Temporal replay: the session's new block is gated by the recorded config AND a `getVersion` marker; the fixture is recorded BEFORE the change (Step 1) and
  shown to fail without the gate (Step 3). The child is a new type.
- Rollout: Phase 3 is orchestrator-only; deploy outside 15:50–16:05 ET. Phase 4 deploys the BFF then the dashboard. `deploy.yml` applies per-service
  manifests only; no shared manifest changes here. Deploy only after operator approval.
- Dark by default: `bounce_place_orders` is absent from the production row; nothing in either PR writes config, tags, or touches the homelab.
- Operator steps after the Phase 3 deploy are in Step 4's PR body; `next_session_exit_et` is written before `bounce_place_orders`.
- KISS / surgical: no shared abstraction over the watchlist leg or the condor; copy the pattern. No edits to `PositionWorkflowImpl`.

## Open questions

1. **Fill detection: poll `getOrderStatus` or route the `onFill` signal?** The dispatcher strips `:entry` only for `/wl/` ids; a `/bounce/` entry fill
   would be routed to a non-existent `/sig/` id and dropped (project memory: an unknown prefix lost a fill once). Routing it needs an exec change
   and a second rule for the re-price key. Default: poll every 5 s (≤ ~50 cheap journal reads per child), reconcile at each cancel with broker
   truth, no exec change, no signal handler. Revisit if fill latency matters for the test.
2. **First limit: the decision-time ask or a fresh quote at order time?** Default: the pick's ask (what the backtest priced, a few seconds old); the
   re-price uses a fresh ask.
3. **Partial fill at the 60 s mark.** Default: book the partial and place no replacement for the remainder (copytrade's rule; a replacement after a
   partial is how a lot gets over-bought).
4. **`capital_source` must be `account_equity`.** Default: refuse otherwise (`capital_source_not_account_equity`). The row already has it.
5. **Holdings check scope.** Default: broker position OR open order on the same OCC, account-wide; not by underlying (a copytrade SPY call of another
   strike is a different contract).
6. **Fewer than one contract affordable.** Default: skip (`below_min`), not floor to `min_contracts=1`.
7. **Cancel deadline.** Default: a constant 4 minutes after `bounce_entry_et` (15:59 for 15:55), not a config field.
8. **New audit kinds vs reuse.** Default: reuse `OrderSubmitted` / `EntryFilled` / `OrderCancelRequested` / `OrderCancelFailed` so existing alerting
   sees them; add only `BounceEntrySkipped` and `BounceEntryUnfilled`.
9. **Where /live gets the sale time.** Default: the `EntryFilled` row's `scheduled_exit_at`, not a workflow query.
10. **Phase 4 history window.** Default: all rows since 2026-12-23 capped at 5000 (about four trades a month; years of headroom); `unknown` at the cap.
11. **PREREG date and first day counted.** Default: left as `XX` / "the first trading day after `bounce_place_orders` is set", filled by the operator at tagging.
12. **Phase 4 branch.** Default: off `origin/main` independently (reads only audit rows and positions); it must render record-only data correctly either way.
