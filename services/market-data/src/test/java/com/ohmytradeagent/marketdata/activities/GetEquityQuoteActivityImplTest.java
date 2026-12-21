package com.ohmytradeagent.marketdata.activities;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.EquityQuoteResult;
import com.ohmytradeagent.contract.GetEquityQuoteRequest;
import com.ohmytradeagent.marketdata.provider.MarketDataProvider;
import com.ohmytradeagent.marketdata.provider.Quote;
import com.ohmytradeagent.marketdata.provider.inmemory.InMemoryMarketData;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * PLAN-2026-12-21 Phase 2: the confirm-on-fire quote read returns every data problem as UNAVAILABLE
 * (never thrown), so a watchlist leg rejects the fire and keeps watching.
 */
class GetEquityQuoteActivityImplTest {

  private static final OffsetDateTime QUOTED_AT = OffsetDateTime.parse("2026-12-21T18:20:32Z");

  private static GetEquityQuoteRequest request() {
    return new GetEquityQuoteRequest()
        .withSchemaVersion(1L)
        .withTenantId("staging_paper")
        .withStrategyId("watchlist-trigger-v1")
        .withTicker("SPY");
  }

  private static Clock clockAt(OffsetDateTime t) {
    return Clock.fixed(t.toInstant(), ZoneOffset.UTC);
  }

  private static MarketDataProvider quoting(String bid, String ask) {
    MarketDataProvider provider = mock(MarketDataProvider.class);
    when(provider.latestEquityQuote("SPY"))
        .thenReturn(new Quote("SPY", new BigDecimal(bid), null, new BigDecimal(ask), QUOTED_AT));
    return provider;
  }

  @Test
  void freshQuote_isOk_withBidAskAndTheQuotesOwnTime() {
    EquityQuoteResult r =
        new GetEquityQuoteActivityImpl(
                quoting("730.36", "730.37"), clockAt(QUOTED_AT.plusSeconds(1)))
            .getEquityQuote(request());

    assertThat(r.getStatus()).isEqualTo(EquityQuoteResult.Status.OK);
    assertThat(r.getTicker()).isEqualTo("SPY");
    assertThat(r.getBid()).isEqualByComparingTo("730.36");
    assertThat(r.getAsk()).isEqualByComparingTo("730.37");
    assertThat(r.getQuotedAt()).isEqualTo(QUOTED_AT);
    assertThat(r.getError()).isNull();
  }

  @Test
  void httpFailure_isUnavailable_notThrown() {
    MarketDataProvider provider = mock(MarketDataProvider.class);
    when(provider.latestEquityQuote("SPY"))
        .thenThrow(new IllegalStateException("403 Forbidden: {\"message\":\"forbidden\"}"));

    EquityQuoteResult r =
        new GetEquityQuoteActivityImpl(provider, clockAt(QUOTED_AT)).getEquityQuote(request());

    assertThat(r.getStatus()).isEqualTo(EquityQuoteResult.Status.UNAVAILABLE);
    assertThat(r.getError()).contains("403");
    assertThat(r.getBid()).isNull();
  }

  @Test
  void missingFields_isUnavailable_notThrown() {
    MarketDataProvider provider = mock(MarketDataProvider.class);
    when(provider.latestEquityQuote("SPY"))
        .thenThrow(new IllegalStateException("incomplete quote for SPY"));

    EquityQuoteResult r =
        new GetEquityQuoteActivityImpl(provider, clockAt(QUOTED_AT)).getEquityQuote(request());

    assertThat(r.getStatus()).isEqualTo(EquityQuoteResult.Status.UNAVAILABLE);
    assertThat(r.getError()).contains("incomplete quote");
  }

  @Test
  void quoteOlderThanFifteenSeconds_isUnavailable_andKeepsThePricesForTheAudit() {
    EquityQuoteResult r =
        new GetEquityQuoteActivityImpl(
                quoting("730.36", "730.37"),
                clockAt(QUOTED_AT.plusSeconds(15).plusNanos(1_000_000)))
            .getEquityQuote(request());

    assertThat(r.getStatus()).isEqualTo(EquityQuoteResult.Status.UNAVAILABLE);
    assertThat(r.getError()).contains("stale");
    assertThat(r.getBid()).isEqualByComparingTo("730.36");
    assertThat(r.getQuotedAt()).isEqualTo(QUOTED_AT);
  }

  @Test
  void quoteExactlyFifteenSecondsOld_isStillOk() {
    EquityQuoteResult r =
        new GetEquityQuoteActivityImpl(
                quoting("730.36", "730.37"), clockAt(QUOTED_AT.plusSeconds(15)))
            .getEquityQuote(request());

    assertThat(r.getStatus()).isEqualTo(EquityQuoteResult.Status.OK);
  }

  @Test
  void providerWithoutAStockQuote_isUnavailable() {
    EquityQuoteResult r =
        new GetEquityQuoteActivityImpl(new InMemoryMarketData(), clockAt(QUOTED_AT))
            .getEquityQuote(request());

    assertThat(r.getStatus()).isEqualTo(EquityQuoteResult.Status.UNAVAILABLE);
    assertThat(r.getError()).isNotBlank();
  }

  /** Two constructors: the Spring one must be marked, or context refresh aborts at pod start. */
  @Test
  void springBuildsTheActivityFromTheProviderAlone() {
    new ApplicationContextRunner()
        .withBean(MarketDataProvider.class, () -> mock(MarketDataProvider.class))
        .withBean(GetEquityQuoteActivityImpl.class)
        .run(ctx -> assertThat(ctx).hasNotFailed().hasSingleBean(GetEquityQuoteActivityImpl.class));
  }
}
