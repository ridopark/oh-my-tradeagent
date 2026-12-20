package com.ohmytradeagent.orchestrator.activities;

import java.math.BigDecimal;

/**
 * The fixed formula behind the replicated watchlist: our level and strike for a ticker and side
 * from the price before 09:15 ET and the average true range. A port of {@code rnd}, {@code strike}
 * and the level line of the research generator (r28 q915_ideas.py); it uses the same double
 * arithmetic so both produce the same numbers.
 *
 * <p>{@code up} is the call side (the level is ABOVE the price); a put is the down side.
 */
final class WatchlistReplicaFormula {

  private WatchlistReplicaFormula() {}

  /** SPY and QQQ only: half-dollar levels and the nearest strike beyond the level. */
  static boolean isIndex(String ticker) {
    return "SPY".equals(ticker) || "QQQ".equals(ticker);
  }

  /**
   * The price moved a quarter of the average range in the trade's direction, rounded away from the
   * price to $0.50 (SPY, QQQ) or $1 (everything else).
   */
  static double level(String ticker, boolean up, double price, double avgRangePct) {
    int sg = up ? 1 : -1;
    return rnd(price * (1 + sg * 0.25 * avgRangePct), up, isIndex(ticker) ? 0.5 : 1.0);
  }

  /** The strike a fixed distance beyond {@code level}, on the strike grid for the price band. */
  static double strike(String ticker, boolean up, double price, double level) {
    int sg = up ? 1 : -1;
    if (isIndex(ticker)) {
      return level % 1 == 0 ? level + sg : rnd(level + sg, up, 1);
    }
    if (price < 50) {
      return rnd(level + sg, up, 1);
    }
    if (price < 200) {
      return rnd(level + sg * 2, up, price < 100 ? 1 : 2.5);
    }
    return rnd(level + sg * (price < 400 ? 2 : 4), up, 5);
  }

  /**
   * Rounds {@code v} to a multiple of {@code step}, away from the price: up for a call, down for a
   * put. The 1e-9 keeps a value already on the grid where it is.
   */
  static double rnd(double v, boolean up, double step) {
    return (up ? Math.ceil(v / step - 1e-9) : Math.floor(v / step + 1e-9)) * step;
  }

  /** A grid value without a trailing ".0": 756, 97.5. */
  static String format(double v) {
    return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
  }
}
