package com.ohmytradeagent.marketdata.activities;

import com.ohmytradeagent.contract.activities.WatchlistReferenceActivity;
import com.ohmytradeagent.marketdata.provider.MarketDataProvider;
import java.time.LocalDate;
import org.springframework.stereotype.Component;

/**
 * Worker-side {@link WatchlistReferenceActivity}: a pure read through the {@link
 * MarketDataProvider}. The provider swallows its own failures into an empty answer, which maps to
 * null here.
 */
@Component
public class WatchlistReferenceActivityImpl implements WatchlistReferenceActivity {

  private final MarketDataProvider provider;

  public WatchlistReferenceActivityImpl(MarketDataProvider provider) {
    this.provider = provider;
  }

  @Override
  public Reference reference(String ticker, LocalDate etDate) {
    return provider.watchlistReference(ticker, etDate).orElse(null);
  }
}
