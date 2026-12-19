package com.ohmytradeagent.marketdata.activities;

import com.ohmytradeagent.contract.activities.EntryLiquidityActivity;
import com.ohmytradeagent.marketdata.provider.MarketDataProvider;
import org.springframework.stereotype.Component;

/**
 * Worker-side {@link EntryLiquidityActivity}: a pure read through the {@link MarketDataProvider}.
 * The provider swallows its own failures into an empty answer, which maps to null here.
 */
@Component
public class EntryLiquidityActivityImpl implements EntryLiquidityActivity {

  private final MarketDataProvider provider;

  public EntryLiquidityActivityImpl(MarketDataProvider provider) {
    this.provider = provider;
  }

  @Override
  public Double avgDailyDollarVolume(String ticker) {
    return provider.avgDailyDollarVolume(ticker, ADV_SESSIONS).orElse(null);
  }

  @Override
  public Long optionDayVolume(String occSymbol) {
    return provider.optionDayVolume(occSymbol).orElse(null);
  }
}
