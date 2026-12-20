package com.ohmytradeagent.orchestrator.activities;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The replicated-list formula. Every expected level and strike below was produced by running the
 * research generator's own {@code rnd} / {@code strike} / level line (r28 q915_ideas.py) on the
 * same inputs, so this pins the port to the reference.
 */
class WatchlistReplicaFormulaTest {

  @ParameterizedTest(name = "{0} at {1}, range {2}: call {3}/{4}, put {5}/{6}")
  @CsvSource({
    // ticker, price, avgRangePct, call level, call strike, put level, put strike
    // Index: $0.50 levels; a half level takes the next whole strike, a whole level the one beyond.
    "SPY, 755.30, 0.01, 757.5, 759, 753, 752",
    // 600 * 1.0025 is 601.5 exactly: a level already on the grid stays there.
    "QQQ, 600, 0.01, 601.5, 603, 598.5, 597",
    // IWM is NOT an index here: $1 levels and the stock strike rule.
    "IWM, 250, 0.02, 252, 255, 248, 245",
    // Under $50: strike $1 beyond the level.
    "X, 40, 0.04, 41, 42, 39, 38",
    "X, 49.99, 0.04, 51, 52, 49, 48",
    // $50 to under $100: strike $2 beyond, $1 grid.
    "X, 50, 0.04, 51, 53, 49, 47",
    "X, 80, 0.02, 81, 83, 79, 77",
    // $100 to under $200: strike $2 beyond, $2.50 grid (so half strikes appear).
    "X, 100, 0.02, 101, 105, 99, 95",
    "X, 180, 0.02, 181, 185, 179, 175",
    // 192 - 2 = 190 is on the $2.50 grid already and stays.
    "X, 193.5, 0.02, 195, 197.5, 192, 190",
    // $200 to under $400: strike $2 beyond, $5 grid. 200 * 1.005 = 201 stays on the $1 grid.
    "X, 200, 0.02, 201, 205, 199, 195",
    "X, 300, 0.02, 302, 305, 298, 295",
    // 303 + 2 = 305 is on the $5 grid already and stays.
    "X, 301, 0.02, 303, 305, 299, 295",
    // $400 and up: strike $4 beyond, $5 grid.
    "X, 400, 0.02, 402, 410, 398, 390",
    "X, 500, 0.02, 503, 510, 497, 490",
  })
  void levelAndStrike_matchTheReference(
      String ticker,
      double price,
      double avgRangePct,
      String callLevel,
      String callStrike,
      String putLevel,
      String putStrike) {
    double up = WatchlistReplicaFormula.level(ticker, true, price, avgRangePct);
    double down = WatchlistReplicaFormula.level(ticker, false, price, avgRangePct);

    assertThat(WatchlistReplicaFormula.format(up)).isEqualTo(callLevel);
    assertThat(WatchlistReplicaFormula.format(down)).isEqualTo(putLevel);
    assertThat(
            WatchlistReplicaFormula.format(WatchlistReplicaFormula.strike(ticker, true, price, up)))
        .isEqualTo(callStrike);
    assertThat(
            WatchlistReplicaFormula.format(
                WatchlistReplicaFormula.strike(ticker, false, price, down)))
        .isEqualTo(putStrike);
  }

  @Test
  void rnd_roundsAwayFromThePrice_andKeepsAValueAlreadyOnTheGrid() {
    assertThat(WatchlistReplicaFormula.rnd(100.01, true, 1)).isEqualTo(101.0);
    assertThat(WatchlistReplicaFormula.rnd(100.99, false, 1)).isEqualTo(100.0);
    assertThat(WatchlistReplicaFormula.rnd(100.0, true, 1)).isEqualTo(100.0);
    assertThat(WatchlistReplicaFormula.rnd(100.0, false, 1)).isEqualTo(100.0);
    assertThat(WatchlistReplicaFormula.rnd(100.5, true, 0.5)).isEqualTo(100.5);
    assertThat(WatchlistReplicaFormula.rnd(100.26, true, 0.5)).isEqualTo(100.5);
    assertThat(WatchlistReplicaFormula.rnd(100.26, false, 0.5)).isEqualTo(100.0);
    assertThat(WatchlistReplicaFormula.rnd(197.5, true, 2.5)).isEqualTo(197.5);
    assertThat(WatchlistReplicaFormula.rnd(197.6, true, 2.5)).isEqualTo(200.0);
  }

  @Test
  void isIndex_isSpyAndQqqOnly() {
    assertThat(WatchlistReplicaFormula.isIndex("SPY")).isTrue();
    assertThat(WatchlistReplicaFormula.isIndex("QQQ")).isTrue();
    assertThat(WatchlistReplicaFormula.isIndex("IWM")).isFalse();
    assertThat(WatchlistReplicaFormula.isIndex("NVDA")).isFalse();
  }

  // The row mapper parses the strike string, and the dashboard prints it as stored.
  @Test
  void format_dropsATrailingZero_andKeepsAHalf() {
    assertThat(WatchlistReplicaFormula.format(756.0)).isEqualTo("756");
    assertThat(WatchlistReplicaFormula.format(97.5)).isEqualTo("97.5");
    assertThat(WatchlistReplicaFormula.format(600.0)).isEqualTo("600");
    assertThat(WatchlistReplicaFormula.format(1000.0)).isEqualTo("1000");
  }
}
