# PREREG — Closing Bell Bounce, paper forward test v4

Written 2026-12-30, before the first v4 order. Locked by the git tag `closing-bell-bounce-paper-v4`, placed after the v4 deploy.
Anything below the "Locked" line changes only by a new PREREG with its own tag and start date.

Supersedes `PREREG-2026-12-30-closing-bell-bounce-paper-v3.md`. **Only the first 10 seconds of the entry change.** Every other v3 rule,
and the v2 text v3 builds on (counting, the one look, the verdict table, the "not allowed" list, risks, STOP rules, Amendment 1), is
unchanged and applies here.

## Why (operator decision, 2026-12-30)

A suggestion to open at the middle of the bid and the ask, to save part of the spread. At the 14:55 CT quotes of 2026-12-30 that was
about 1 % on the SPY put (1.42 / 1.45) and 2.5 % on the QQQ put (1.35 / 1.42). The cost is up to about 10 seconds before v3's first price
is offered. Chosen by judgement; no v3 order had been placed and no result was used.

## The change

| Item | v3 | v4 |
| --- | --- | --- |
| First limit | the 14:55 CT ask + 5 % | the 14:55 CT midpoint, rounded to the cent (half up) |
| After 10 s unfilled | replaced if the ask is above our limit | the same, so normally replaced by the live ask + 5 % |
| Contracts | 4 % of equity ÷ (the 14:55 ask + 5 %) | the same number, not more at the lower first price |
| Highest price, later re-prices, cancel | 14:55 ask + 15 %, every 10 s, 14:59 CT | the same |

- If there is no quote after 10 s, the midpoint order is replaced at the 14:55 ask + 5 %.
- If the ask came down to our midpoint, the order is left alone: it can fill as it is.
- Without a usable bid at 14:55 the first limit is v3's.
- At most four re-prices. A replacement is still sent only after the broker confirmed the cancel.
- A part-filled order is still kept as it is and the rest is not bought. v4 cancels an order after 10 s on most trades, so a part fill at
  the midpoint is likelier than in v3 to leave a smaller position.
- The numbers are `BounceRules.ENTRY_PRICING`.

## What to expect

Some fills a little cheaper. A midpoint order fills when the price comes to us and misses when it leaves, and paper fills do not show how
real sellers answer a midpoint offer, so this test cannot prove the saving. The side reports at the look add the share of entries filled
at the midpoint.

## Population

- v3 ends when v4 is deployed, without a verdict. If that is before the 14:45 CT run of 2026-12-31, v3 never placed an order.
- First counted day: the first trading day whose 14:45 CT session starts after the v4 deploy. `FIRST_COUNTED_DAY = ____` is written in the
  tag message.
- One look at the FIRST of 60 counted trades or the 2027-06-30 close, with the v2 verdict table.

---- Locked at tag `closing-bell-bounce-paper-v4` ----

The tag message records the merge SHA, the deployed image digest and FIRST_COUNTED_DAY.

## Amendment 1, 2026-12-31 (operator decision, after the lock)

A correction to how yesterday's VIX close is read. The cutoffs (13 and 19), the sizes and what happens without a usable close are unchanged.

- Cboe publishes a VIX close on most market holidays. The code accepted only a close dated on the previous trading day, so the
  day after such a holiday it would have halved calls and skipped puts as "out of date". The research behind this test uses the holiday's
  close (2026-01-20: 18.84, from 2026-01-19). Now the latest close is accepted when it is dated on or after the previous trading day and
  before today. This changes 7 days a year; the first is 2027-01-19.
- Found while looking for a backup source, not from a trade. No v4 order had been placed when it was decided.
- The tag still marks the original text. FIRST_COUNTED_DAY, the counting and the verdict are unchanged.
