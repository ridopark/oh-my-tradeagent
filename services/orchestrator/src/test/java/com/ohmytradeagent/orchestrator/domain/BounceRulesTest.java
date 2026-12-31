package com.ohmytradeagent.orchestrator.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/**
 * Verifies that {@link BounceRules} reproduces the research page's decisions on all 1,450 fixture
 * rows and the expiry rule on all 150 traded rows.
 *
 * <p>Fixtures at {@code src/test/resources/bounce/} are exported from the round-54 research page.
 * The NYSE holiday list below is explicit and literal, not derived from the fixture.
 */
class BounceRulesTest {

  /**
   * NYSE holidays 2024–2026. Written by hand; not derived from the fixture. Required to reproduce
   * the five expiry dates that fall on a Monday holiday.
   */
  private static final Set<LocalDate> NYSE_HOLIDAYS =
      Set.of(
          // 2024
          LocalDate.of(2024, 1, 1),
          LocalDate.of(2024, 1, 15),
          LocalDate.of(2024, 2, 19),
          LocalDate.of(2024, 3, 29),
          LocalDate.of(2024, 5, 27),
          LocalDate.of(2024, 6, 19),
          LocalDate.of(2024, 7, 4),
          LocalDate.of(2024, 9, 2),
          LocalDate.of(2024, 11, 28),
          LocalDate.of(2024, 12, 25),
          // 2025
          LocalDate.of(2025, 1, 1),
          LocalDate.of(2025, 1, 20),
          LocalDate.of(2025, 2, 17),
          LocalDate.of(2025, 4, 18),
          LocalDate.of(2025, 5, 26),
          LocalDate.of(2025, 6, 19),
          LocalDate.of(2025, 7, 4),
          LocalDate.of(2025, 9, 1),
          LocalDate.of(2025, 11, 27),
          LocalDate.of(2025, 12, 25),
          // 2026
          LocalDate.of(2026, 1, 1),
          LocalDate.of(2026, 1, 19),
          LocalDate.of(2026, 2, 16),
          LocalDate.of(2026, 4, 3),
          LocalDate.of(2026, 5, 25),
          LocalDate.of(2026, 6, 19),
          LocalDate.of(2026, 7, 3),
          LocalDate.of(2026, 9, 7),
          LocalDate.of(2026, 11, 26),
          LocalDate.of(2026, 12, 25));

  private static boolean isTradingDay(LocalDate d) {
    return d.getDayOfWeek() != DayOfWeek.SATURDAY
        && d.getDayOfWeek() != DayOfWeek.SUNDAY
        && !NYSE_HOLIDAYS.contains(d);
  }

  private static List<LocalDate> buildTradingDays(LocalDate from, LocalDate to) {
    List<LocalDate> days = new ArrayList<>();
    for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
      if (isTradingDay(d)) days.add(d);
    }
    return days;
  }

  /** Loaded once per test class; keyed by symbol, ordered oldest-first (blank dates precede). */
  record CloseRow(String date, double close) {}

  private static Map<String, List<CloseRow>> loadCloses() throws IOException {
    var result = new java.util.LinkedHashMap<String, List<CloseRow>>();
    try (InputStream is =
        BounceRulesTest.class.getClassLoader().getResourceAsStream("bounce/bounce-closes.csv")) {
      assertThat(is).as("bounce-closes.csv must be on the classpath").isNotNull();
      new BufferedReader(new InputStreamReader(is))
          .lines()
          .skip(1)
          .filter(l -> !l.isBlank())
          .forEach(
              line -> {
                String[] p = line.split(",", -1);
                String sym = p[0];
                String date = p[1];
                double close = Double.parseDouble(p[2]);
                result.computeIfAbsent(sym, k -> new ArrayList<>()).add(new CloseRow(date, close));
              });
    }
    return result;
  }

  /** Closes for {@code symbol} with blank date or date strictly before {@code beforeDate}. */
  private static List<Double> closesFor(
      Map<String, List<CloseRow>> all, String symbol, String beforeDate) {
    List<CloseRow> rows = all.getOrDefault(symbol, List.of());
    List<Double> values = new ArrayList<>(rows.size());
    for (CloseRow r : rows) {
      if (r.date().isEmpty() || r.date().compareTo(beforeDate) < 0) {
        values.add(r.close());
      }
    }
    return values;
  }

  // ── Fixture tests ──────────────────────────────────────────────────────────────────────────────

  /**
   * For every non-skip row in bounce-rule-days.csv: {@code BounceRules.decide()} must match the
   * {@code expected} column. Prints "N signals / N rows matched, M mismatches".
   */
  @Test
  void decide_matchesFixture() throws IOException {
    var allCloses = loadCloses();
    int signals = 0;
    int rowsMatched = 0;
    int mismatches = 0;

    try (InputStream is =
        getClass().getClassLoader().getResourceAsStream("bounce/bounce-rule-days.csv")) {
      assertThat(is).as("bounce-rule-days.csv must be on the classpath").isNotNull();
      List<String> lines =
          new BufferedReader(new InputStreamReader(is))
              .lines()
              .skip(1)
              .filter(l -> !l.isBlank())
              .toList();

      for (String line : lines) {
        String[] p = line.split(",", -1);
        String date = p[0];
        String symbol = p[1];
        double price = Double.parseDouble(p[2]);
        double prevClose = Double.parseDouble(p[3]);
        String skip = p[6];
        String expected = p[7];

        if (!skip.isBlank()) continue; // event / early-close days are not evaluated here

        List<Double> closes = closesFor(allCloses, symbol, date);
        double ema = BounceRules.ema10(closes);
        String result = BounceRules.decide(symbol, price, prevClose, ema);

        String resultStr = result != null ? result : "";
        if (!resultStr.equals(expected)) {
          mismatches++;
          System.err.printf(
              "MISMATCH: %s %s price=%.4f prev=%.4f ema=%.6f result=%s expected=%s%n",
              date, symbol, price, prevClose, ema, result, expected);
        }
        rowsMatched++;
        if (!expected.isBlank()) signals++;
      }
    }

    System.out.printf(
        "decide_matchesFixture: %d signals / %d rows matched, %d mismatches%n",
        signals, rowsMatched, mismatches);
    assertThat(signals).as("expected signal count").isEqualTo(156);
    assertThat(mismatches).as("mismatches against fixture").isEqualTo(0);
  }

  /**
   * For every row: {@code |BounceRules.ema10(closes) − fixture_ema10| ≤ 1e-4}. Prints max
   * deviation.
   */
  @Test
  void ema10_matchesFixture() throws IOException {
    var allCloses = loadCloses();
    double maxDeviation = 0.0;
    int rows = 0;

    try (InputStream is =
        getClass().getClassLoader().getResourceAsStream("bounce/bounce-rule-days.csv")) {
      assertThat(is).as("bounce-rule-days.csv must be on the classpath").isNotNull();
      List<String> lines =
          new BufferedReader(new InputStreamReader(is))
              .lines()
              .skip(1)
              .filter(l -> !l.isBlank())
              .toList();

      for (String line : lines) {
        String[] p = line.split(",", -1);
        String date = p[0];
        String symbol = p[1];
        double fixtureEma = Double.parseDouble(p[4]);

        List<Double> closes = closesFor(allCloses, symbol, date);
        double computedEma = BounceRules.ema10(closes);
        double dev = Math.abs(computedEma - fixtureEma);
        if (dev > maxDeviation) maxDeviation = dev;

        assertThat(dev)
            .as(
                "EMA deviation for %s %s (computed=%.8f fixture=%.8f)",
                date, symbol, computedEma, fixtureEma)
            .isLessThanOrEqualTo(1e-4);
        rows++;
      }
    }

    System.out.printf("ema10_matchesFixture: %d rows, max deviation %.8f%n", rows, maxDeviation);
  }

  /** For every row: fixture's {@code prev_close} equals the last dated close before that date. */
  @Test
  void prevClose_matchesFixture() throws IOException {
    var allCloses = loadCloses();

    try (InputStream is =
        getClass().getClassLoader().getResourceAsStream("bounce/bounce-rule-days.csv")) {
      assertThat(is).as("bounce-rule-days.csv must be on the classpath").isNotNull();
      List<String> lines =
          new BufferedReader(new InputStreamReader(is))
              .lines()
              .skip(1)
              .filter(l -> !l.isBlank())
              .toList();

      for (String line : lines) {
        String[] p = line.split(",", -1);
        String date = p[0];
        String symbol = p[1];
        double fixturePrevClose = Double.parseDouble(p[3]);

        // Last dated close strictly before this date
        List<CloseRow> rows = allCloses.getOrDefault(symbol, List.of());
        double lastBefore = Double.NaN;
        for (CloseRow r : rows) {
          if (!r.date().isEmpty() && r.date().compareTo(date) < 0) {
            lastBefore = r.close();
          }
        }

        if (!Double.isNaN(lastBefore)) {
          assertThat(lastBefore)
              .as("prev_close for %s %s", date, symbol)
              .isEqualTo(fixturePrevClose);
        }
      }
    }
  }

  /**
   * For every row with an OCC symbol: {@code BounceRules.expiry(signalDate, tradingDays)} must
   * match the fixture's expiry column. Trading days use the explicit NYSE holiday list above.
   */
  @Test
  void expiry_matchesFixture() throws IOException {
    List<LocalDate> allTradingDays =
        buildTradingDays(LocalDate.of(2024, 1, 1), LocalDate.of(2027, 1, 1));
    int checked = 0;

    try (InputStream is =
        getClass().getClassLoader().getResourceAsStream("bounce/bounce-rule-days.csv")) {
      assertThat(is).as("bounce-rule-days.csv must be on the classpath").isNotNull();
      List<String> lines =
          new BufferedReader(new InputStreamReader(is))
              .lines()
              .skip(1)
              .filter(l -> !l.isBlank())
              .toList();

      for (String line : lines) {
        String[] p = line.split(",", -1);
        if (p[8].isBlank() || p[9].isBlank()) continue; // no OCC or expiry

        LocalDate signalDate = LocalDate.parse(p[0]);
        LocalDate fixtureExpiry = LocalDate.parse(p[9]);

        // Supply only future days relative to signalDate to keep the slice small
        List<LocalDate> futureDays = new ArrayList<>();
        for (LocalDate d : allTradingDays) {
          if (!d.isBefore(signalDate)) futureDays.add(d);
        }

        LocalDate computed = BounceRules.expiry(signalDate, futureDays);
        assertThat(computed).as("expiry for signal date %s", signalDate).isEqualTo(fixtureExpiry);
        checked++;
      }
    }

    System.out.printf("expiry_matchesFixture: checked %d rows%n", checked);
    assertThat(checked).isEqualTo(150);
  }

  /** For every traded row: the OCC parses to the fixture's {@code expected} right and expiry. */
  @Test
  void occ_parsesToRightAndExpiry() throws IOException {
    int checked = 0;

    try (InputStream is =
        getClass().getClassLoader().getResourceAsStream("bounce/bounce-rule-days.csv")) {
      assertThat(is).as("bounce-rule-days.csv must be on the classpath").isNotNull();
      List<String> lines =
          new BufferedReader(new InputStreamReader(is))
              .lines()
              .skip(1)
              .filter(l -> !l.isBlank())
              .toList();

      for (String line : lines) {
        String[] p = line.split(",", -1);
        if (p[7].isBlank() || p[8].isBlank()) continue; // no signal or no OCC

        String expectedRight = p[7]; // "C" or "P"
        String occ = p[8];
        LocalDate expectedExpiry = LocalDate.parse(p[9]);

        assertThat(OccSymbol.rightOf(occ)).as("right for OCC %s", occ).isEqualTo(expectedRight);
        assertThat(OccSymbol.expiryOf(occ)).as("expiry for OCC %s", occ).isEqualTo(expectedExpiry);
        checked++;
      }
    }

    assertThat(checked).isEqualTo(150);
  }

  // ── sizeMultiplier ────────────────────────────────────────────────────────────────────────────

  @Test
  void sizeMultiplier_vixAbove22_returnsHalfWithReason() {
    BounceRules.SizeDecision r =
        BounceRules.sizeMultiplier(22.01, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 1));
    assertThat(r.multiplier()).isEqualTo(0.5);
    assertThat(r.reason()).isEqualTo("vix_above_22");
  }

  @Test
  void sizeMultiplier_vixNull_returnsHalfWithReason() {
    BounceRules.SizeDecision r = BounceRules.sizeMultiplier(null, null, LocalDate.of(2024, 3, 1));
    assertThat(r.multiplier()).isEqualTo(0.5);
    assertThat(r.reason()).isEqualTo("vix_missing");
  }

  @Test
  void sizeMultiplier_vixStale_returnsHalfWithReason() {
    BounceRules.SizeDecision r =
        BounceRules.sizeMultiplier(15.0, LocalDate.of(2024, 2, 29), LocalDate.of(2024, 3, 1));
    assertThat(r.multiplier()).isEqualTo(0.5);
    assertThat(r.reason()).isEqualTo("vix_stale");
  }

  @Test
  void sizeMultiplier_vixOk_returnsFullSize() {
    BounceRules.SizeDecision r =
        BounceRules.sizeMultiplier(15.42, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 1));
    assertThat(r.multiplier()).isEqualTo(1.0);
    assertThat(r.reason()).isNull();
  }

  @Test
  void sizeMultiplier_vixExactly22_returnsFullSize() {
    BounceRules.SizeDecision r =
        BounceRules.sizeMultiplier(22.0, LocalDate.of(2024, 3, 1), LocalDate.of(2024, 3, 1));
    assertThat(r.multiplier()).isEqualTo(1.0);
    assertThat(r.reason()).isNull();
  }

  // ── changePct percent rounding + put boundary ─────────────────────────────────────────────────

  /**
   * changePct must return a PERCENT rounded to 5 decimal places, not a fraction. For example,
   * -0.5746% as a percent rounded to 5 decimals is -0.57460, not -0.00575 (the fraction rounded to
   * 5 decimals).
   */
  @Test
  void changePct_returnsPercentNotFraction() {
    // -0.5746% drop: fraction is -0.005746, percent is -0.5746.
    // The fraction rounded to 5 decimal places would be -0.00575; the percent is -0.57460.
    double result = BounceRules.changePct(99.4254, 100.0);
    assertThat(result).isEqualTo(-0.5746);
  }

  /**
   * A drop of exactly 0.5746% rounds to -0.57460 as percent (5 decimal places). Since -0.57460 >
   * -0.575, the put threshold is NOT met, so there should be no signal.
   */
  @Test
  void decide_put_boundary_minus0_5746pct_noPut() {
    // prevClose=100.0, now=99.4254 → change = -0.5746%; ema10=99.0 (now > ema10, put condition 2
    // met)
    // -0.5746% → no put because -0.57460 > -0.575 threshold
    assertThat(BounceRules.decide("SPY", 99.4254, 100.0, 99.0)).isNull();
  }

  /** A drop of exactly 0.575% rounds to -0.57500, which is exactly at threshold → put. */
  @Test
  void decide_put_boundary_exactly_minus0_575pct_isPut() {
    // prevClose=100.0, now=99.425 → change = -0.575% exactly; ema10=99.0
    assertThat(BounceRules.decide("SPY", 99.425, 100.0, 99.0)).isEqualTo("P");
  }

  /** A drop of -0.57499% rounds to -0.57499, which is above the -0.575 threshold → no put. */
  @Test
  void decide_put_boundary_minus0_57499pct_noPut() {
    // prevClose=100.0, now=99.42501 → change = -0.57499%; ema10=99.0
    assertThat(BounceRules.decide("SPY", 99.42501, 100.0, 99.0)).isNull();
  }

  // ── v2: decideV2 ─────────────────────────────────────────────────────────────────────────────

  /** SPY +0.15000% and price exactly equal to EMA → C (call). */
  @Test
  void decideV2_callAtThreshold_priceAtEma_isCall() {
    // changePct = (100.15 - 100.0) / 100.0 * 100 = 0.15000 exactly
    // now == ema10 (equality is "below" per isAbove strict-greater check in page)
    assertThat(BounceRules.decideV2("SPY", 100.15, 100.0, 100.15)).isEqualTo("C");
  }

  /** SPY +0.14999% — just below the 0.15 threshold → no signal. */
  @Test
  void decideV2_callJustBelowThreshold_noSignal() {
    // changePct = (100.14999 - 100.0) / 100.0 * 100 ≈ 0.14999 < 0.15
    assertThat(BounceRules.decideV2("SPY", 100.14999, 100.0, 101.0)).isNull();
  }

  /** SPY +0.15% but price strictly above EMA → no call (not "below" the average). */
  @Test
  void decideV2_callAboveEma_noSignal() {
    // changePct = 0.15%, now = 100.15 > ema10 = 100.0
    assertThat(BounceRules.decideV2("SPY", 100.15, 100.0, 100.0)).isNull();
  }

  /** SPY −0.25000% and price above EMA → P (put). */
  @Test
  void decideV2_putAtThreshold_aboveEma_isPut() {
    // changePct = (99.75 - 100.0) / 100.0 * 100 = -0.25000 exactly
    // now = 99.75 > ema10 = 99.0 (above average → put condition met)
    assertThat(BounceRules.decideV2("SPY", 99.75, 100.0, 99.0)).isEqualTo("P");
  }

  /** SPY −0.24999% — just above the -0.25 threshold → no signal. */
  @Test
  void decideV2_putJustBelowThreshold_noSignal() {
    // Math.abs(-0.24999) = 0.24999 < 0.25
    assertThat(BounceRules.decideV2("SPY", 99.75001, 100.0, 99.0)).isNull();
  }

  /** AAPL −0.30% above EMA → no signal (stocks have no puts in v2). */
  @Test
  void decideV2_putForStock_noSignal() {
    assertThat(BounceRules.decideV2("AAPL", 199.4, 200.0, 198.0)).isNull();
  }

  /** SPY −0.25% with price exactly at the EMA → no put (put needs price strictly above EMA). */
  @Test
  void decideV2_putAtEma_noSignal() {
    // now == ema10, but put requires now > ema10 strictly
    assertThat(BounceRules.decideV2("SPY", 99.75, 100.0, 99.75)).isNull();
  }

  // ── v2: vixGate ──────────────────────────────────────────────────────────────────────────────

  private static final LocalDate FRI = LocalDate.of(2026, 1, 16);
  private static final LocalDate MLK_DAY = LocalDate.of(2026, 1, 19);
  private static final LocalDate TUE = LocalDate.of(2026, 1, 20);

  /** Cboe publishes a VIX close on most market holidays; the next day uses it, not "stale". */
  @Test
  void vixGate_closeFromAMarketHoliday_isUsed() {
    var put = BounceRules.vixGate("P", 18.84, MLK_DAY, FRI, TUE);
    assertThat(put.skipReason()).isNull();
    assertThat(put.multiplier()).isEqualTo(1.0);
    assertThat(BounceRules.vixGate("P", 21.2, MLK_DAY, FRI, TUE).skipReason())
        .isEqualTo("vix_above_19");
    assertThat(BounceRules.vixGate("C", 18.84, MLK_DAY, FRI, TUE).multiplier()).isEqualTo(1.0);
  }

  /** The signal day's own close is not known at 14:55 CT, so a row dated today is refused. */
  @Test
  void vixGate_closeDatedToday_isStale() {
    assertThat(BounceRules.vixGate("P", 15.0, TUE, FRI, TUE).skipReason()).isEqualTo("vix_stale");
    assertThat(BounceRules.vixGate("C", 15.0, TUE, FRI, TUE).sizeReason()).isEqualTo("vix_stale");
  }

  /** Call with VIX 12.99 (< 13) → half size, reason vix_below_13. */
  @Test
  void vixGate_callBelowLo_halfSize() {
    var r =
        BounceRules.vixGate(
            "C",
            12.99,
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 29));
    assertThat(r.skipReason()).isNull();
    assertThat(r.sizeReason()).isEqualTo("vix_below_13");
    assertThat(r.multiplier()).isEqualTo(0.5);
  }

  /** Call with VIX exactly 13.0 → full size, no reason (boundary is strictly less-than). */
  @Test
  void vixGate_callAtLo_fullSize() {
    var r =
        BounceRules.vixGate(
            "C",
            13.0,
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 29));
    assertThat(r.skipReason()).isNull();
    assertThat(r.sizeReason()).isNull();
    assertThat(r.multiplier()).isEqualTo(1.0);
  }

  /** Put with VIX 19.01 (> 19) → skipped, reason vix_above_19. */
  @Test
  void vixGate_putAboveHi_skip() {
    var r =
        BounceRules.vixGate(
            "P",
            19.01,
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 29));
    assertThat(r.skipReason()).isEqualTo("vix_above_19");
    assertThat(r.sizeReason()).isNull();
  }

  /** Put with VIX exactly 19.0 → not skipped (boundary is strictly greater-than). */
  @Test
  void vixGate_putAtHi_noSkip() {
    var r =
        BounceRules.vixGate(
            "P",
            19.0,
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 29));
    assertThat(r.skipReason()).isNull();
    assertThat(r.multiplier()).isEqualTo(1.0);
  }

  /** Call with null VIX → half size, reason vix_missing (don't skip calls on missing VIX). */
  @Test
  void vixGate_callMissingVix_halfSize() {
    var r =
        BounceRules.vixGate(
            "C", null, null, LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 29));
    assertThat(r.skipReason()).isNull();
    assertThat(r.sizeReason()).isEqualTo("vix_missing");
    assertThat(r.multiplier()).isEqualTo(0.5);
  }

  /** Put with stale VIX date → skipped, reason vix_stale. */
  @Test
  void vixGate_putStaleVix_skip() {
    var r =
        BounceRules.vixGate(
            "P",
            15.0,
            LocalDate.of(2026, 12, 26),
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 29));
    assertThat(r.skipReason()).isEqualTo("vix_stale");
  }

  /** Call with VIX 25.0 → full size (the old above-22 half-size rule is gone in v2). */
  @Test
  void vixGate_callHighVix25_fullSize() {
    var r =
        BounceRules.vixGate(
            "C",
            25.0,
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 29));
    assertThat(r.skipReason()).isNull();
    assertThat(r.sizeReason()).isNull();
    assertThat(r.multiplier()).isEqualTo(1.0);
  }

  // ── v2: moveRatio ────────────────────────────────────────────────────────────────────────────

  /**
   * Builds a 61-close sequence given a starting price and 60 returns. Close[0]=start, then each
   * subsequent close multiplies by (1 + return).
   */
  private static List<Double> buildCloses(double start, double[] returns) {
    List<Double> closes = new ArrayList<>(returns.length + 1);
    closes.add(start);
    double c = start;
    for (double r : returns) {
      c = c * (1.0 + r);
      closes.add(c);
    }
    return closes;
  }

  /** Builds 60 alternating +r/-r returns (60 values, 30 pairs). */
  private static double[] alternatingReturns(double r) {
    double[] ret = new double[60];
    for (int i = 0; i < 60; i++) ret[i] = (i % 2 == 0) ? r : -r;
    return ret;
  }

  /** Stock returns exactly 2× SPY returns → ratio rounds to 2.000. */
  @Test
  void moveRatio_twoXReturns_gives2() {
    // SPY and stock each have 61 closes (60 alternating returns of ±1% and ±2% respectively).
    // std(stock) / std(SPY) = 2.0 exactly.
    List<Double> spy = buildCloses(100.0, alternatingReturns(0.01));
    List<Double> stock = buildCloses(100.0, alternatingReturns(0.02));
    Double ratio = BounceRules.moveRatio(stock, spy);
    assertThat(ratio).isNotNull();
    assertThat(ratio).isEqualTo(2.000);
  }

  /** Stock returns 0.5× SPY → raw ratio 0.5, clipped to lower bound → 1.000. */
  @Test
  void moveRatio_halfXReturns_clippedTo1() {
    List<Double> spy = buildCloses(100.0, alternatingReturns(0.01));
    List<Double> stock = buildCloses(100.0, alternatingReturns(0.005));
    Double ratio = BounceRules.moveRatio(stock, spy);
    assertThat(ratio).isNotNull();
    assertThat(ratio).isEqualTo(1.000);
  }

  /** Stock returns 8× SPY → raw ratio 8.0, clipped to upper bound → 6.000. */
  @Test
  void moveRatio_eightXReturns_clippedTo6() {
    List<Double> spy = buildCloses(100.0, alternatingReturns(0.01));
    List<Double> stock = buildCloses(100.0, alternatingReturns(0.08));
    Double ratio = BounceRules.moveRatio(stock, spy);
    assertThat(ratio).isNotNull();
    assertThat(ratio).isEqualTo(6.000);
  }

  /** Fewer than 61 closes in either list → null. */
  @Test
  void moveRatio_tooFewCloses_returnsNull() {
    // 60 closes each — one short of the required 61
    List<Double> spy = IntStream.range(0, 60).mapToObj(i -> 100.0 + i).toList();
    List<Double> stock = IntStream.range(0, 60).mapToObj(i -> 100.0 + i * 1.5).toList();
    assertThat(BounceRules.moveRatio(stock, spy)).isNull();
  }

  /** Lists of different sizes (last dates would differ) → null. */
  @Test
  void moveRatio_differentListSizes_returnsNull() {
    // stock has 61 entries, SPY has 62 — they represent different date ranges
    List<Double> spy = IntStream.range(0, 62).mapToObj(i -> 100.0 + i * 0.1).toList();
    List<Double> stock = IntStream.range(0, 61).mapToObj(i -> 100.0 + i * 0.15).toList();
    assertThat(BounceRules.moveRatio(stock, spy)).isNull();
  }

  // ── v2: weeklyExpiries / stockExpiry ─────────────────────────────────────────────────────────

  /**
   * Mon 2026-12-28, QQQ expiry 2027-01-04 (q=7 days): weekly candidates are Thu 12-31 (3 d,
   * |3-7|=4) and Fri 01-08 (11 d, |11-7|=4). Tie → earlier → 12-31.
   */
  @Test
  void stockExpiry_tie_picksEarlier() {
    // 2026-12-28 is Monday. Trading days in the window:
    // Week 12-28..01-03: 12-28 Mon,12-29 Tue,12-30 Wed,12-31 Thu (01-01 holiday,01-02 Sat,01-03
    // Sun)
    // Week 01-04..01-10: 01-04 Mon,01-05 Tue,01-06 Wed,01-07 Thu,01-08 Fri (01-09 Sat,01-10 Sun)
    LocalDate today = LocalDate.of(2026, 12, 28);
    LocalDate windowEnd = today.plusDays(14); // 2027-01-11
    List<LocalDate> tradingDays =
        List.of(
            LocalDate.of(2026, 12, 28),
            LocalDate.of(2026, 12, 29),
            LocalDate.of(2026, 12, 30),
            LocalDate.of(2026, 12, 31),
            // 2027-01-01 is New Year's Day (holiday)
            LocalDate.of(2027, 1, 4),
            LocalDate.of(2027, 1, 5),
            LocalDate.of(2027, 1, 6),
            LocalDate.of(2027, 1, 7),
            LocalDate.of(2027, 1, 8));
    LocalDate qqqExpiry =
        BounceRules.expiry(today, tradingDays); // first day >= 12-28+4=01-01 → 01-04
    assertThat(qqqExpiry).isEqualTo(LocalDate.of(2027, 1, 4));
    LocalDate result = BounceRules.stockExpiry(today, qqqExpiry, tradingDays, windowEnd);
    assertThat(result).isEqualTo(LocalDate.of(2026, 12, 31));
  }

  /**
   * Tue 2027-01-05, QQQ expiry Mon 01-11 (q=6 days): weekly candidates Fri 01-08 (3 d, |3-6|=3) and
   * Fri 01-15 (10 d, |10-6|=4). Clear winner → 01-08.
   */
  @Test
  void stockExpiry_clear_win() {
    LocalDate today = LocalDate.of(2027, 1, 5);
    LocalDate windowEnd = today.plusDays(14); // 01-19
    List<LocalDate> tradingDays =
        List.of(
            LocalDate.of(2027, 1, 4),
            LocalDate.of(2027, 1, 5),
            LocalDate.of(2027, 1, 6),
            LocalDate.of(2027, 1, 7),
            LocalDate.of(2027, 1, 8),
            // 01-09 Sat, 01-10 Sun
            LocalDate.of(2027, 1, 11),
            LocalDate.of(2027, 1, 12),
            LocalDate.of(2027, 1, 13),
            LocalDate.of(2027, 1, 14),
            LocalDate.of(2027, 1, 15),
            // 01-16 Sat, 01-17 Sun
            LocalDate.of(2027, 1, 18));
    LocalDate qqqExpiry =
        BounceRules.expiry(today, tradingDays); // first day >= 01-05+4=01-09 → 01-11
    assertThat(qqqExpiry).isEqualTo(LocalDate.of(2027, 1, 11));
    LocalDate result = BounceRules.stockExpiry(today, qqqExpiry, tradingDays, windowEnd);
    assertThat(result).isEqualTo(LocalDate.of(2027, 1, 8));
  }

  /**
   * A window whose last week is partial (its Sunday falls after windowEnd) never contributes a
   * weekly expiry.
   */
  @Test
  void weeklyExpiries_partialWeek_notIncluded() {
    // Window ends 2026-12-30 (Wednesday). Week Mon 12-28..Sun 01-03 has Sunday 01-03 > 12-30 →
    // partial, not included. No complete weeks exist in the window.
    LocalDate windowEnd = LocalDate.of(2026, 12, 30);
    List<LocalDate> tradingDays =
        List.of(LocalDate.of(2026, 12, 28), LocalDate.of(2026, 12, 29), LocalDate.of(2026, 12, 30));
    assertThat(BounceRules.weeklyExpiries(tradingDays, windowEnd)).isEmpty();
  }

  // ── v2: maxContracts ─────────────────────────────────────────────────────────────────────────

  /** SPY → 100, QQQ → 50, any stock → 25. */
  @Test
  void maxContracts_spyQqqStock() {
    assertThat(BounceRules.maxContracts("SPY")).isEqualTo(100);
    assertThat(BounceRules.maxContracts("QQQ")).isEqualTo(50);
    assertThat(BounceRules.maxContracts("AAPL")).isEqualTo(25);
    assertThat(BounceRules.maxContracts("TSLA")).isEqualTo(25);
  }
}
