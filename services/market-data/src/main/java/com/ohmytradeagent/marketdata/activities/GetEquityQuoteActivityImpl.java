package com.ohmytradeagent.marketdata.activities;

import com.ohmytradeagent.contract.EquityQuoteResult;
import com.ohmytradeagent.contract.GetEquityQuoteRequest;
import com.ohmytradeagent.contract.activities.GetEquityQuoteActivity;
import com.ohmytradeagent.marketdata.provider.MarketDataProvider;
import com.ohmytradeagent.marketdata.provider.Quote;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * PLAN-2026-12-21 Phase 2 worker-side {@link GetEquityQuoteActivity}: the latest NBBO of a stock,
 * read through the {@link MarketDataProvider} when a watchlist leg decides to fire.
 *
 * <p>Never throws: a provider failure (HTTP error, missing field, no stock quote in this provider)
 * or a quote older than {@link #MAX_QUOTE_AGE} by the injected clock returns {@code UNAVAILABLE}
 * with the reason, so the leg rejects the fire and keeps watching instead of retrying. Registered
 * on the {@code market-data} task queue with {@link GetOptionQuoteActivityImpl}.
 */
@Component
public class GetEquityQuoteActivityImpl implements GetEquityQuoteActivity {

  private static final Logger log = LoggerFactory.getLogger(GetEquityQuoteActivityImpl.class);

  /** Oldest quote that may confirm a cross: the same bound as an equity tick's staleness. */
  static final Duration MAX_QUOTE_AGE = Duration.ofSeconds(15);

  private final MarketDataProvider provider;
  private final Clock clock;

  @Autowired
  public GetEquityQuoteActivityImpl(MarketDataProvider provider) {
    this(provider, Clock.systemUTC());
  }

  /** Visible for tests: inject a fixed clock. */
  GetEquityQuoteActivityImpl(MarketDataProvider provider, Clock clock) {
    this.provider = provider;
    this.clock = clock;
  }

  @Override
  public EquityQuoteResult getEquityQuote(GetEquityQuoteRequest req) {
    EquityQuoteResult result =
        new EquityQuoteResult().withSchemaVersion(1L).withTicker(req.getTicker());
    try {
      Quote q = provider.latestEquityQuote(req.getTicker());
      result.withBid(q.bid()).withAsk(q.ask()).withQuotedAt(q.retrievedAt());
      Duration age = Duration.between(q.retrievedAt().toInstant(), clock.instant());
      if (age.compareTo(MAX_QUOTE_AGE) > 0) {
        return unavailable(req, result, "stale quote: " + age.toMillis() + " ms old");
      }
      return result.withStatus(EquityQuoteResult.Status.OK);
    } catch (RuntimeException e) {
      return unavailable(
          req, result, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
    }
  }

  private static EquityQuoteResult unavailable(
      GetEquityQuoteRequest req, EquityQuoteResult result, String reason) {
    log.warn(
        "getEquityQuote unavailable for tenant={} strategy={} ticker={}: {}",
        req.getTenantId(),
        req.getStrategyId(),
        req.getTicker(),
        reason);
    return result.withStatus(EquityQuoteResult.Status.UNAVAILABLE).withError(reason);
  }
}
