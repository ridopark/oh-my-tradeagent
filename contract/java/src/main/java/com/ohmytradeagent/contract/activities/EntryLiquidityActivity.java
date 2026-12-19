package com.ohmytradeagent.contract.activities;

import io.temporal.activity.ActivityInterface;

/**
 * Liquidity reads for the watchlist entry filters ({@code
 * StrategyConfig.entry_min_avg_dollar_volume} and {@code entry_min_option_volume}). Served by
 * market-data-svc on the {@code market-data} task queue. Both return null when the provider has no
 * answer; the caller decides what that means.
 */
@ActivityInterface
public interface EntryLiquidityActivity {

  /** Sessions averaged by {@link #avgDailyDollarVolume}. */
  int ADV_SESSIONS = 20;

  /**
   * The stock's average daily dollar volume over the last {@link #ADV_SESSIONS} completed sessions
   * (today excluded), in dollars. Null when fewer than half that many sessions are available.
   */
  Double avgDailyDollarVolume(String ticker);

  /**
   * Contracts of {@code occSymbol} traded so far today. Null when the provider has no daily bar.
   */
  Long optionDayVolume(String occSymbol);
}
