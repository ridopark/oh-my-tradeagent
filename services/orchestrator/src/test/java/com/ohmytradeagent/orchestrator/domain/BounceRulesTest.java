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
}
