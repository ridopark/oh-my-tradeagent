package com.ohmytradeagent.orchestrator.domain;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.util.List;

/**
 * Pure rules for the Closing Bell Bounce paper strategy (Phase 1). All rule constants are frozen in
 * code and cannot drift via /config; a rule change requires a {@code -v2} strategy id.
 *
 * <p>Rules (all times CT; constants here are ET equivalents):
 *
 * <ul>
 *   <li>Check time: 2:55 PM CT (15:55 ET).
 *   <li>Calls (SPY and QQQ): price above yesterday's close AND below the 10-day EMA.
 *   <li>Puts (SPY only): price down at least 0.575% (5-decimal percent rounded) AND above the
 *       10-day EMA.
 *   <li>Expiry: first trading day at least 4 calendar days after the signal date.
 *   <li>Size: 1.0×; 0.5× when yesterday's VIX close is above 22, missing, or stale.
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

  /** Cancel and re-price after this long unfilled (60 seconds). */
  public static final Duration REPEG_AFTER = Duration.ofSeconds(60);

  /** Maximum re-price above the first limit (10 %). */
  public static final double REPEG_CEILING_PCT = 0.10;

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
   * #MAX_QQQ_CONTRACTS} for QQQ.
   */
  public static int maxContracts(String symbol) {
    return "QQQ".equals(symbol) ? MAX_QQQ_CONTRACTS : MAX_SPY_CONTRACTS;
  }

  /**
   * Result of {@link #sizeMultiplier}: the multiplier (1.0 or 0.5) and the reason it was halved
   * ({@code null} when full size).
   */
  public record SizeDecision(double multiplier, String reason) {}
}
