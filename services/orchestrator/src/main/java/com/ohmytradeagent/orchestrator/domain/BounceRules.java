package com.ohmytradeagent.orchestrator.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Pure rules for the Closing Bell Bounce paper strategy. All rule constants are frozen in code and
 * cannot drift via /config; a rule change needs a new PREREG, tag, and start date under the same
 * strategy id.
 *
 * <p>v1 rules (kept for replay of sessions started before the v2 deploy; delete in the follow-up PR
 * after all v1 sessions have completed):
 *
 * <ul>
 *   <li>Calls (SPY and QQQ): price above yesterday's close AND strictly below the 10-day EMA.
 *   <li>Puts (SPY only): price down at least 0.575% (5-decimal) AND strictly above the 10-day EMA.
 *   <li>Expiry: first trading day at least 4 calendar days after the signal date.
 *   <li>Size: 1.0×; 0.5× when yesterday's VIX close is strictly above 22, missing, or stale.
 * </ul>
 *
 * <p>v2 rules (behind the {@code bounce-rules-v2} Temporal version marker):
 *
 * <ul>
 *   <li>Symbols: {@link #SYMBOLS} (9 total); puts only on {@link #PUT_SYMBOLS} (SPY, QQQ).
 *   <li>Calls: up ≥ 0.15% and price at or below 10-day EMA. Puts: down ≥ 0.25% and price strictly
 *       above EMA.
 *   <li>VIX: calls halved when VIX strictly below 13; puts skipped when VIX strictly above 19;
 *       missing/stale VIX halves calls and skips puts.
 *   <li>Stocks: target premium = price × 0.20% × move-ratio-to-SPY (clipped [1,6], 3 dp).
 *   <li>Stock expiry: weekly expiry closest in calendar days to QQQ's expiry, at least 3 days out.
 * </ul>
 *
 * <p>Contract selection ({@code pickContract}) lives in market-data only; there is no copy of that
 * logic in this class.
 */
public final class BounceRules {

  private BounceRules() {}

  // --- Phase 3 order-window constants (PLAN-2026-12-24) ---

  /** Total entry window: 4 minutes from 15:55 ET to 15:59 ET. */
  public static final Duration ENTRY_WINDOW = Duration.ofMinutes(4);

  /**
   * How the entry order is priced. Every limit is the ask plus {@code room}, never above the
   * decision-time ask plus {@code cap}; with {@code midpointFirst} the first order is instead
   * limited to the decision-time bid/ask midpoint. After {@code repriceAfter} unfilled, an order
   * whose limit the ask has passed is cancelled and replaced; with {@code repeat} that goes on
   * until the cap.
   */
  public record EntryPricing(
      Duration repriceAfter,
      BigDecimal room,
      BigDecimal cap,
      boolean repeat,
      boolean midpointFirst) {}

  /** Paper test v4: the midpoint for the first 10 s, then v3's pricing. */
  public static final EntryPricing ENTRY_PRICING =
      new EntryPricing(
          Duration.ofSeconds(10), new BigDecimal("0.05"), new BigDecimal("0.15"), true, true);

  /** Paper test v3: 5 % room, 10 s, up to 15 % above the decision-time ask. Only for replay. */
  public static final EntryPricing ENTRY_PRICING_V3 =
      new EntryPricing(
          Duration.ofSeconds(10), new BigDecimal("0.05"), new BigDecimal("0.15"), true, false);

  /** Before v3: at the ask, one re-price after 60 s, up to 10 %. Only for replay. */
  public static final EntryPricing ENTRY_PRICING_V2 =
      new EntryPricing(
          Duration.ofSeconds(60), BigDecimal.ZERO, new BigDecimal("0.10"), false, false);

  /** Poll interval for getOrderStatus while the entry order is live (5 seconds). */
  public static final Duration FILL_POLL = Duration.ofSeconds(5);

  /**
   * Interval between settle() re-checks when the order is still live at the deadline (B9). SPY and
   * QQQ options trade until 16:15 ET, giving up to 20 minutes of settle retries.
   */
  public static final Duration DEADLINE_RECHECK_INTERVAL = Duration.ofSeconds(15);

  /**
   * Maximum wait after cancelAt for a live order to resolve (B9). SPY/QQQ options trade until 16:15
   * ET; a 15:59 deadline + 20 min = 16:19 covers all standard expiry.
   */
  public static final Duration DEADLINE_MAX_WAIT = Duration.ofMinutes(20);

  /** Contract target premium = 0.20% of the underlying price. */
  public static final double TARGET_PREMIUM_RATIO = 0.002;

  /** Maximum contracts per signal for SPY. */
  public static final int MAX_SPY_CONTRACTS = 100;

  /** Maximum contracts per signal for QQQ (half of SPY per plan). */
  public static final int MAX_QQQ_CONTRACTS = 50;

  // --- v2 constants ---

  /** Maximum contracts per signal for a single stock. */
  public static final int MAX_STOCK_CONTRACTS = 25;

  /**
   * All nine v2 symbols in session order: two index funds then the Magnificent 7. Calls on all;
   * puts only on {@link #PUT_SYMBOLS}.
   */
  public static final List<String> SYMBOLS =
      List.of("SPY", "QQQ", "AAPL", "MSFT", "NVDA", "AMZN", "GOOGL", "META", "TSLA");

  /** The seven stocks (Magnificent 7). */
  public static final List<String> STOCKS =
      List.of("AAPL", "MSFT", "NVDA", "AMZN", "GOOGL", "META", "TSLA");

  /** Symbols eligible for puts (index funds only). */
  public static final Set<String> PUT_SYMBOLS = Set.of("SPY", "QQQ");

  /** v2 call threshold: price must be up at least this percent (5-decimal). */
  private static final double V2_MIN_CALL_UP_PCT = 0.15;

  /** v2 put threshold: price must be down at least this percent (5-decimal absolute value). */
  private static final double V2_MIN_PUT_DOWN_PCT = 0.25;

  /** v2 VIX lower threshold: calls are halved when VIX is strictly below this. */
  private static final double V2_VIX_LO = 13.0;

  /** v2 VIX upper threshold: puts are skipped when VIX is strictly above this. */
  private static final double V2_VIX_HI = 19.0;

  /** Move ratio clip: lower bound. */
  private static final double RATIO_MIN = 1.0;

  /** Move ratio clip: upper bound. */
  private static final double RATIO_MAX = 6.0;

  /** Move ratio decimal scale (HALF_UP). */
  private static final int RATIO_SCALE = 3;

  /** Number of closes required to compute one move ratio (61 → 60 returns). */
  public static final int RATIO_WINDOW = 61;

  /** Minimum calendar days from today to a stock weekly expiry. */
  private static final int STOCK_MIN_EXPIRY_DAYS = 3;

  /** EMA period (10-day). Multiplier = 2 / (period + 1). */
  private static final int EMA_PERIOD = 10;

  private static final double EMA_MULTIPLIER = 2.0 / (EMA_PERIOD + 1.0);

  /** Put rule: price must be down at least this percent (5-decimal rounded). */
  private static final double MIN_PUT_DOWN_PCT = -0.575;

  /** VIX threshold: a close strictly above this triggers half-size. */
  private static final double VIX_HIGH_THRESHOLD = 22.0;

  /** Minimum calendar days between signal date and expiry. */
  private static final int MIN_EXPIRY_CALENDAR_DAYS = 4;

  /** Decimal scale for {@link #changePct}. Matches the page's Python {@code round(..., 5)}. */
  private static final int CHANGE_PCT_SCALE = 5;

  /**
   * Price change as a PERCENT, rounded to 5 decimal places (HALF_UP). Matches the research page's
   * Python {@code round((now - prevClose) / prevClose * 100, 5)}. For example, (496.84 − 496.76) /
   * 496.76 × 100 = 0.01611…%, rounded to 0.01611.
   *
   * <p>Note: returning a percent (not a fraction) means -0.5746% rounds to -0.57460, which is above
   * the -0.575 threshold and correctly produces no signal — rounding the fraction first would give
   * -0.00575, triggering a false put.
   */
  public static double changePct(double now, double prevClose) {
    double pct = (now - prevClose) / prevClose * 100.0;
    return BigDecimal.valueOf(pct).setScale(CHANGE_PCT_SCALE, RoundingMode.HALF_UP).doubleValue();
  }

  /**
   * EMA(10) over a list of closes, oldest first. Seeds with the first close; subsequent values
   * apply the multiplier {@code 2/(10+1) ≈ 0.18182}. Caller supplies all history rows before the
   * check date, including blank-dated pre-history rows; with 120+ rows the seed influence is
   * negligible.
   *
   * @param closes oldest-first list; must not be empty
   */
  public static double ema10(List<Double> closes) {
    if (closes.isEmpty()) {
      throw new IllegalArgumentException("closes must not be empty");
    }
    double ema = closes.get(0);
    for (int i = 1; i < closes.size(); i++) {
      ema = ema * (1.0 - EMA_MULTIPLIER) + closes.get(i) * EMA_MULTIPLIER;
    }
    return ema;
  }

  /**
   * Decides the trade direction for one fund at the check time.
   *
   * <ul>
   *   <li>Returns {@code "C"} when the fund is above yesterday's close AND below the 10-day EMA.
   *   <li>Returns {@code "P"} (SPY only) when the fund is down at least 0.575% (5-decimal) AND
   *       above the 10-day EMA.
   *   <li>Returns {@code null} otherwise (no trade).
   * </ul>
   *
   * @param symbol the fund ticker ("SPY" or "QQQ")
   * @param now the 2:55 PM price
   * @param prevClose yesterday's closing price
   * @param ema10 the 10-day EMA through yesterday's close (not including today)
   */
  public static String decide(String symbol, double now, double prevClose, double ema10) {
    // Call rule (both SPY and QQQ): up from yesterday AND below the 10-day average.
    if (now > prevClose && now < ema10) {
      return "C";
    }
    // Put rule (SPY only): down at least 0.575% (5-decimal) AND above the 10-day average.
    if ("SPY".equals(symbol) && changePct(now, prevClose) <= MIN_PUT_DOWN_PCT && now > ema10) {
      return "P";
    }
    return null;
  }

  /**
   * First trading day at least {@value #MIN_EXPIRY_CALENDAR_DAYS} calendar days after {@code
   * today}, taken from the supplied sorted list of trading days.
   *
   * @param today the signal date
   * @param tradingDays ascending list of trading days; must extend at least 10 days beyond today
   * @return the expiry date, or {@code null} if {@code tradingDays} cannot answer
   */
  public static LocalDate expiry(LocalDate today, List<LocalDate> tradingDays) {
    LocalDate minDate = today.plusDays(MIN_EXPIRY_CALENDAR_DAYS);
    for (LocalDate d : tradingDays) {
      if (!d.isBefore(minDate)) {
        return d;
      }
    }
    return null;
  }

  /**
   * Contract-size multiplier based on yesterday's VIX close.
   *
   * <ul>
   *   <li>{@code 0.5, "vix_missing"} — when {@code vixClose} is null.
   *   <li>{@code 0.5, "vix_stale"} — when {@code vixDate} is null or not equal to {@code
   *       prevTradingDay}.
   *   <li>{@code 0.5, "vix_above_22"} — when the VIX close is strictly above 22.
   *   <li>{@code 1.0, null} — otherwise (VIX is fresh and at or below 22).
   * </ul>
   *
   * @param vixClose the VIX closing value from the last available row, or null
   * @param vixDate the date that VIX row is for, or null
   * @param prevTradingDay the trading day immediately before the signal date
   */
  public static SizeDecision sizeMultiplier(
      Double vixClose, LocalDate vixDate, LocalDate prevTradingDay) {
    if (vixClose == null) {
      return new SizeDecision(0.5, "vix_missing");
    }
    if (vixDate == null || !vixDate.equals(prevTradingDay)) {
      return new SizeDecision(0.5, "vix_stale");
    }
    if (vixClose > VIX_HIGH_THRESHOLD) {
      return new SizeDecision(0.5, "vix_above_22");
    }
    return new SizeDecision(1.0, null);
  }

  /**
   * Maximum contracts for the given symbol: {@value #MAX_SPY_CONTRACTS} for SPY, {@value
   * #MAX_QQQ_CONTRACTS} for QQQ, {@value #MAX_STOCK_CONTRACTS} for every other symbol (v2 stocks).
   */
  public static int maxContracts(String symbol) {
    if ("QQQ".equals(symbol)) return MAX_QQQ_CONTRACTS;
    if (STOCKS.contains(symbol)) return MAX_STOCK_CONTRACTS;
    return MAX_SPY_CONTRACTS;
  }

  /**
   * Result of {@link #sizeMultiplier}: the multiplier (1.0 or 0.5) and the reason it was halved
   * ({@code null} when full size).
   */
  public record SizeDecision(double multiplier, String reason) {}

  // ── v2 rules ──────────────────────────────────────────────────────────────────────────────────

  /**
   * v2 signal decision for one symbol.
   *
   * <ul>
   *   <li>Returns {@code "C"} when the fund is up at least {@value #V2_MIN_CALL_UP_PCT}% (5
   *       decimal) AND price is at or below the 10-day EMA.
   *   <li>Returns {@code "P"} when {@code symbol} is in {@link #PUT_SYMBOLS}, the fund is down at
   *       least {@value #V2_MIN_PUT_DOWN_PCT}% (5 decimal absolute), AND price is strictly above
   *       the 10-day EMA.
   *   <li>Returns {@code null} otherwise.
   * </ul>
   *
   * <p>Boundaries: call uses {@code chg >= 0.15} (page {@code |chg| >= move - 1e-9}); equality on
   * the EMA is "below" (page {@code isAbove} is strict greater-than); put needs strict {@code now >
   * ema10} (page {@code isAbove == true}). Page source: app_ui.js {@code fits} and {@code isAbove}.
   *
   * @param symbol the ticker symbol
   * @param now the 2:55 PM price
   * @param prevClose yesterday's split-adjusted closing price
   * @param ema10 the 10-day EMA through yesterday's split-adjusted close
   */
  public static String decideV2(String symbol, double now, double prevClose, double ema10) {
    double chg = changePct(now, prevClose);
    // Call: up at least 0.15% AND at or below the 10-day average.
    if (chg > 0 && chg >= V2_MIN_CALL_UP_PCT && now <= ema10) {
      return "C";
    }
    // Put: PUT_SYMBOLS only, down at least 0.25% AND strictly above the 10-day average.
    if (PUT_SYMBOLS.contains(symbol)
        && chg < 0
        && Math.abs(chg) >= V2_MIN_PUT_DOWN_PCT
        && now > ema10) {
      return "P";
    }
    return null;
  }

  /**
   * v2 VIX gate: decides whether to skip the trade or halve the size, based on yesterday's VIX
   * close and the trade direction.
   *
   * <ul>
   *   <li>VIX missing (null close) or stale (dated before prevTradingDay, or not before today):
   *       calls halved with reason {@code vix_missing}/{@code vix_stale}; puts skipped with the
   *       same reason. A date between the two is a market holiday: Cboe publishes a close on most
   *       of them, and the research uses it for the next trading day.
   *   <li>VIX strictly below {@value #V2_VIX_LO} and direction {@code "C"}: halved with reason
   *       {@code vix_below_13}.
   *   <li>VIX strictly above {@value #V2_VIX_HI} and direction {@code "P"}: skipped with reason
   *       {@code vix_above_19}.
   *   <li>Otherwise: full size, no skip.
   * </ul>
   *
   * <p>Boundaries are strict (page {@code x < lo} / {@code x > hi}, app_ui.js {@code vixDo}).
   *
   * @param right {@code "C"} for a call, {@code "P"} for a put
   * @param vixClose yesterday's VIX close, or {@code null} when unavailable
   * @param vixDate the date the VIX close is for, or {@code null}
   * @param prevTradingDay the trading day immediately before the signal date
   * @param today the signal date
   */
  public static VixGateResult vixGate(
      String right, Double vixClose, LocalDate vixDate, LocalDate prevTradingDay, LocalDate today) {
    // Missing or stale: calls halved, puts skipped.
    if (vixClose == null) {
      return "P".equals(right)
          ? new VixGateResult(0.0, "vix_missing", null)
          : new VixGateResult(0.5, null, "vix_missing");
    }
    if (vixDate == null || vixDate.isBefore(prevTradingDay) || !vixDate.isBefore(today)) {
      return "P".equals(right)
          ? new VixGateResult(0.0, "vix_stale", null)
          : new VixGateResult(0.5, null, "vix_stale");
    }
    // Fresh VIX boundaries (strictly less-than / strictly greater-than).
    if ("C".equals(right) && vixClose < V2_VIX_LO) {
      return new VixGateResult(0.5, null, "vix_below_13");
    }
    if ("P".equals(right) && vixClose > V2_VIX_HI) {
      return new VixGateResult(0.0, "vix_above_19", null);
    }
    return new VixGateResult(1.0, null, null);
  }

  /**
   * v2 move ratio of {@code stockCloses} to {@code spyCloses}: the sample standard deviation of the
   * stock's last 60 daily returns divided by SPY's, clipped to [{@value #RATIO_MIN}, {@value
   * #RATIO_MAX}] and rounded to {@value #RATIO_SCALE} decimal places (HALF_UP).
   *
   * <p>Both lists must be oldest-first through yesterday, with the same size and at least {@value
   * #RATIO_WINDOW} entries; otherwise returns {@code null}. Matches grid61.py line 8: {@code
   * r.rolling(60).std().shift()} with pandas default {@code ddof=1}.
   *
   * <p>SPY and QQQ have a fixed ratio of 1.0; callers must not invoke this method for them.
   *
   * @param stockCloses split-adjusted closes for the stock, oldest-first
   * @param spyCloses split-adjusted closes for SPY, oldest-first (same date range)
   * @return the clipped ratio rounded to 3 dp, or {@code null} if the lists are too short or
   *     misaligned
   */
  public static Double moveRatio(List<Double> stockCloses, List<Double> spyCloses) {
    int n = stockCloses.size();
    if (n < RATIO_WINDOW || spyCloses.size() != n) return null;

    // Compute 60 returns from the last 61 closes.
    int from = n - RATIO_WINDOW;
    double[] stockRets = new double[60];
    double[] spyRets = new double[60];
    for (int i = 0; i < 60; i++) {
      stockRets[i] = stockCloses.get(from + i + 1) / stockCloses.get(from + i) - 1.0;
      spyRets[i] = spyCloses.get(from + i + 1) / spyCloses.get(from + i) - 1.0;
    }
    double stockVar = sampleVariance(stockRets);
    double spyVar = sampleVariance(spyRets);

    if (spyVar == 0.0) return null;

    double ratio = Math.sqrt(stockVar / spyVar);
    ratio = Math.max(RATIO_MIN, Math.min(RATIO_MAX, ratio));
    return BigDecimal.valueOf(ratio).setScale(RATIO_SCALE, RoundingMode.HALF_UP).doubleValue();
  }

  /** Sample variance (ddof=1) of {@code data}. */
  private static double sampleVariance(double[] data) {
    int n = data.length;
    if (n < 2) return 0.0;
    double sum = 0.0;
    for (double v : data) sum += v;
    double mean = sum / n;
    double varSum = 0.0;
    for (double v : data) varSum += (v - mean) * (v - mean);
    return varSum / (n - 1);
  }

  /**
   * v2 target premium for a contract: {@code price × 0.20% × ratio}. For SPY and QQQ use {@code
   * ratio = 1.0}.
   *
   * @param price the split-adjusted 2:55 PM price
   * @param ratio the move ratio from {@link #moveRatio}, or 1.0 for index funds
   */
  public static double targetPremium(double price, double ratio) {
    return price * TARGET_PREMIUM_RATIO * ratio;
  }

  /**
   * All weekly expiries within the trading-days window whose containing Mon–Sun week ends (Sunday)
   * on or before {@code windowEnd}. Each entry is the last trading day in its week. Partial weeks —
   * those whose Sunday falls after {@code windowEnd} — are excluded.
   *
   * <p>Matches grid61.py line 10: {@code wk = ds.groupby(...to_period('W')).max()}.
   *
   * @param tradingDays ascending list of trading days covering at least the window
   * @param windowEnd last date to include (inclusive, as a week-Sunday boundary)
   */
  public static List<LocalDate> weeklyExpiries(List<LocalDate> tradingDays, LocalDate windowEnd) {
    List<LocalDate> result = new ArrayList<>();
    for (int i = 0; i < tradingDays.size(); i++) {
      LocalDate d = tradingDays.get(i);
      LocalDate sunday = d.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
      if (sunday.isAfter(windowEnd)) continue; // partial last week excluded
      // Last day of its week if the next trading day is in a different Mon-Sun week.
      boolean isLastInWeek;
      if (i + 1 >= tradingDays.size()) {
        isLastInWeek = true;
      } else {
        LocalDate nextSunday =
            tradingDays.get(i + 1).with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY));
        isLastInWeek = !nextSunday.equals(sunday);
      }
      if (isLastInWeek) {
        result.add(d);
      }
    }
    return result;
  }

  /**
   * v2 stock expiry: among the weekly expiries (from {@link #weeklyExpiries}) that are at least
   * {@value #STOCK_MIN_EXPIRY_DAYS} calendar days after {@code today}, the one whose calendar
   * distance to {@code today} is closest to {@code qqqExpiry}'s distance to {@code today}. Ties go
   * to the earlier weekly expiry (matches grid61.py line 15 tuple key {@code (abs_diff, date)}).
   *
   * @param today the signal date
   * @param qqqExpiry the QQQ expiry computed by {@link #expiry}
   * @param tradingDays ascending list of trading days for the window
   * @param windowEnd passed to {@link #weeklyExpiries}
   * @return the chosen expiry, or {@code null} when no eligible weekly expiry exists
   */
  public static LocalDate stockExpiry(
      LocalDate today, LocalDate qqqExpiry, List<LocalDate> tradingDays, LocalDate windowEnd) {
    int qDays = (int) ChronoUnit.DAYS.between(today, qqqExpiry);
    List<LocalDate> weeklies = weeklyExpiries(tradingDays, windowEnd);
    LocalDate best = null;
    int bestDist = Integer.MAX_VALUE;
    for (LocalDate w : weeklies) {
      int wDays = (int) ChronoUnit.DAYS.between(today, w);
      if (wDays < STOCK_MIN_EXPIRY_DAYS) continue;
      int dist = Math.abs(wDays - qDays);
      if (best == null || dist < bestDist || (dist == bestDist && w.isBefore(best))) {
        best = w;
        bestDist = dist;
      }
    }
    return best;
  }

  /**
   * Result of {@link #vixGate}: the size multiplier, an optional skip reason (non-null means the
   * trade is gated out entirely), and an optional size reason (non-null means the size is halved).
   * When {@code skipReason} is non-null, {@code multiplier} is 0.0 and {@code sizeReason} is null.
   */
  public record VixGateResult(double multiplier, String skipReason, String sizeReason) {}
}
