# PREREG — Closing Bell Bounce, paper forward test v3

Written 2026-12-30, before the first v3 order. Locked by the git tag `closing-bell-bounce-paper-v3`, placed after the v3 deploy.
Anything below the "Locked" line changes only by a new PREREG with its own tag and start date.

Supersedes `PREREG-2026-12-29-closing-bell-bounce-paper-v2.md`. **Only the way the entry order is priced changes.** Every other rule,
the counting, the one look, the verdict table, the "not allowed" list, the risks, the STOP rules and Amendment 1 (earnings estimates) are
the v2 text, unchanged, and apply here.

## Why (operator decision, 2026-12-30)

- 2026-12-29: both v2 orders filled within about 5 seconds, a little under the ask, and both puts then fell until the close.
- 2026-12-30: the QQQ put was ordered at the ask, $1.42. It did not fill, the one re-price a minute later stopped at its 10 % limit
  ($1.56), and the ask was $1.65 at 14:57 and $1.80 at 14:59 CT. Nothing was bought.
- A limit at the ask with a 60-second wait therefore tends to miss the trades that move our way at once and to catch the others. Two days
  suggest it; they do not prove it.
- The SPY put missed the same day was a different fault (a refused risk check, fixed in #1149 and #1150).

The three numbers below were chosen by judgement, not fitted to data. No result of a v2 trade's sale was used to choose them.

## The change

| Item | v2 | v3 |
| --- | --- | --- |
| First limit | the ask | the ask + 5 % |
| Wait before a re-price | 60 s | 10 s |
| When it re-prices | once, if the ask is above our limit | every time the ask is above our limit, until the cap |
| New limit | the live ask | the live ask + 5 % |
| Highest price | first limit + 10 % | the 14:55 CT ask + 15 % (rounded down) |
| Contracts | 4 % of equity ÷ the ask | 4 % of equity ÷ the first limit, so about 5 % fewer |
| Cancel | 14:59 CT | the same |

- An order the ask has not passed is left alone: it can fill as it is.
- Each new limit is more than 5 % above the last, so there are at most three re-prices.
- A replacement is sent only after the broker confirmed the cancel and the account shows no such position. If that cannot be confirmed,
  there are no more replacements for that order.
- A part-filled order is kept as it is; the rest is not bought.
- The most a trade can cost is about 4.4 % of equity (all of it filled at the cap).
- The numbers are `BounceRules.ENTRY_PRICING`.

## What to expect

More fills, at worse prices on average. A buy at the cap needs a 15 % gain just to match the 14:55 ask. The side reports at the look (fill
rate, and slippage from the 14:55 mid to the fill) show both sides of that trade-off.

## Population

- v2 ends when v3 is deployed. Its trades are not carried over and it ends without a verdict.
- First counted day: the first trading day whose 14:45 CT session starts after the v3 deploy. `FIRST_COUNTED_DAY = ____` is written in the
  tag message.
- One look at the FIRST of 60 counted trades or the 2027-06-30 close, with the v2 verdict table.

---- Locked at tag `closing-bell-bounce-paper-v3` ----

The tag message records the merge SHA, the deployed image digest and FIRST_COUNTED_DAY.

## Superseded, 2026-12-30 (operator decision)

`PREREG-2026-12-30-closing-bell-bounce-paper-v4.md` replaces this test from its deploy on: the entry opens at the midpoint for 10 seconds.
