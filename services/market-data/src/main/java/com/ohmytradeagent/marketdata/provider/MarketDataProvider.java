package com.ohmytradeagent.marketdata.provider;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Phase 2c.2 provider-agnostic port for option market data. Implementations live under {@code
 * provider/<vendor>/} (e.g. {@link com.ohmytradeagent.marketdata.provider.alpaca}) and are selected
 * at boot via {@code market-data.provider=<vendor>}.
 *
 * <p>Two methods, no state on the port itself:
 *
 * <ul>
 *   <li>{@link #snapshotQuote(String)} — one-shot REST quote, used for sanity checks and seeding.
 *   <li>{@link #subscribePremium(String, Consumer)} — push subscription. The provider drives the
 *       given {@link Consumer} for each premium tick until the returned {@link Subscription} is
 *       {@link Subscription#close() closed}.
 * </ul>
 *
 * <p>Phase 2c.2 keeps the legacy {@code PremiumStreamSource} for in-memory test fan-out; production
 * code paths (the Alpaca adapter) implement this port directly.
 */
public interface MarketDataProvider {

  /**
   * Returns the current bid/mid/ask premium for {@code occSymbol}, or {@link Optional#empty()} when
   * the provider's snapshot is unavailable or stale.
   */
  Optional<Quote> snapshotQuote(String occSymbol);

  /**
   * One-shot REST last-trade price for an underlying equity {@code ticker} (e.g. {@code NVDA}), or
   * {@link Optional#empty()} when the snapshot is unavailable. Display-only (the dashboard /live
   * underlying spot); never drives a trigger, so it is NOT subject to the RTH/feed-entitlement gate
   * that {@link #subscribeEquity} enforces.
   */
  Optional<BigDecimal> snapshotEquityPrice(String ticker);

  /**
   * Like {@link #snapshotEquityPrice} but returns the last trade as a {@link Tick} stamped with the
   * TRADE's own time (not fetch time), so a display can tell a stale print from a fresh one. Empty
   * when unavailable or the trade carries no parseable timestamp. Display-only. Default empty.
   */
  default Optional<Tick> snapshotEquityTrade(String ticker) {
    return Optional.empty();
  }

  /**
   * Latest NBBO of the stock {@code ticker} on the configured stock feed, as a {@link Quote} whose
   * {@code retrievedAt} is the quote's own time. Read when a watchlist leg decides to fire, to
   * confirm the cross before buying. Unlike the display reads above it THROWS when the quote cannot
   * be read or a field is missing, so the caller can say why; {@code GetEquityQuoteActivityImpl}
   * turns that into UNAVAILABLE. Default: no stock quote here (the in-memory dev provider).
   */
  default Quote latestEquityQuote(String ticker) {
    throw new UnsupportedOperationException("no stock quote from this market-data provider");
  }

  /**
   * One-shot REST snapshot of {@code occSymbol}'s implied volatility + greeks (#783), or {@link
   * Optional#empty()} when the provider has none. Display/recording-only — never drives a trigger.
   * Default empty so providers without a greeks surface (in-memory test fan-out) need no change.
   */
  default Optional<OptionGreeks> snapshotGreeks(String occSymbol) {
    return Optional.empty();
  }

  /**
   * Historical 1-minute bars for a stock {@code ticker} with start time in {@code [start, end)},
   * oldest first (gated condor richness σ, PLAN-2026-10-05 Phase 2). Default empty.
   */
  default java.util.List<Bar> stockBars1Min(
      String ticker, java.time.Instant start, java.time.Instant end) {
    return java.util.List.of();
  }

  /**
   * 1-minute bars with high/low for a stock {@code ticker} with start time in {@code [start, end)},
   * oldest first, for the /live chain picker. {@link Optional#empty()} means the bars could not be
   * read; an empty list is a real "no bars yet" (e.g. before the open). Default empty
   * (unavailable).
   */
  default Optional<java.util.List<EquityBar>> equityBars1Min(
      String ticker, java.time.Instant start, java.time.Instant end) {
    return Optional.empty();
  }

  /**
   * Historical 1-minute bars per OCC (compact or space-padded; result keyed by the caller's form)
   * with start time in {@code [start, end)}, oldest first. Symbols with no bars are absent. Default
   * empty.
   */
  default java.util.Map<String, java.util.List<Bar>> optionBars1Min(
      java.util.Collection<String> occSymbols, java.time.Instant start, java.time.Instant end) {
    return java.util.Map.of();
  }

  /**
   * Live NBBO for every {@code underlying} option contract expiring on {@code expiration}, keyed by
   * COMPACT OCC. Contracts with no two-sided quote are absent. Default empty.
   */
  default java.util.Map<String, Quote> optionChainQuotes(
      String underlying, java.time.LocalDate expiration) {
    return java.util.Map.of();
  }

  /**
   * Every {@code underlying} contract of one side ({@code right} = 'C' or 'P') expiring on {@code
   * expiration}, strike ascending, for the /live chain picker. Display-only.
   *
   * <p>{@link Optional#empty()} means the chain could not be READ (provider error, or this provider
   * has no chain surface) and is reported upstream as unavailable. An empty list is a real answer:
   * nothing listed. Keeping the two apart is the point — an outage must never look like "no
   * options".
   */
  default Optional<java.util.List<ChainContract>> optionChain(
      String underlying, java.time.LocalDate expiration, char right) {
    return Optional.empty();
  }

  /**
   * Average daily dollar volume (volume × volume-weighted price) of {@code ticker} over its last
   * {@code sessions} completed sessions, today excluded. Empty when fewer than half that many
   * sessions are available or the read fails.
   */
  default Optional<Double> avgDailyDollarVolume(String ticker, int sessions) {
    return Optional.empty();
  }

  /**
   * Daily close prices for {@code ticker} over the last {@code sessions} completed sessions, today
   * excluded, oldest first. Returns an empty list when no sessions are available or the read fails.
   * Used by the closing-bell-bounce activity (PLAN-2026-12-23 Phase 1).
   */
  default java.util.List<com.ohmytradeagent.contract.activities.BounceMarketActivity.DailyClose>
      dailyCloses(String ticker, int sessions) {
    return java.util.List.of();
  }

  /** Contracts of {@code occSymbol} traded so far today. Empty when unknown or the read fails. */
  default Optional<Long> optionDayVolume(String occSymbol) {
    return Optional.empty();
  }

  /**
   * Prior close, average true range and pre-09:15 ET price of {@code ticker} for {@code etDate}
   * (see {@link com.ohmytradeagent.contract.activities.WatchlistReferenceActivity.Reference}).
   * Empty when the figures are unusable or the read fails.
   */
  default Optional<com.ohmytradeagent.contract.activities.WatchlistReferenceActivity.Reference>
      watchlistReference(String ticker, java.time.LocalDate etDate) {
    return Optional.empty();
  }

  /**
   * The listed expirations for {@code underlying} from today on, with the spot they were probed
   * around, for the /live chain picker. Display-only. Empty means unavailable, exactly as for
   * {@link #optionChain}.
   */
  default Optional<OptionExpirations> optionExpirations(String underlying) {
    return Optional.empty();
  }

  /**
   * Opens a push subscription for {@code occSymbol}. Each premium tick from the provider feed is
   * delivered to {@code onTick}. Subscriptions are independent: closing one does not affect other
   * subscribers on the same symbol.
   */
  Subscription subscribePremium(String occSymbol, Consumer<Tick> onTick);

  /**
   * Opens a push subscription for an underlying equity {@code ticker} (e.g. {@code NVDA}). Each
   * stock trade print from the provider feed is delivered to {@code onTick} as a {@link Tick} whose
   * {@code premium} carries the last trade price. Halted/stale prints are dropped by the
   * implementation and never delivered. Subscriptions are independent: closing one does not affect
   * other subscribers on the same ticker.
   *
   * <p>Live use is gated: a provider whose stock-data feed is not explicitly configured MUST fail
   * closed (loud audit, no connect) rather than drive triggers off a wrong/delayed feed.
   */
  Subscription subscribeEquity(String ticker, Consumer<Tick> onTick);

  /**
   * Per-contract liveness of the option-premium poll, keyed by the SPACE-PADDED OCC. Display-only:
   * the tenant-dashboard BFF reads it so /live can distinguish an armed trail that is being fed
   * from one armed over a subscription nobody services (#717).
   *
   * <p>Defaulted to empty rather than abstract on purpose. A provider that does not poll (the
   * in-memory test/dev fan-out) has nothing truthful to report, and an empty map is read downstream
   * as "liveness unknown" — which renders the badge in its existing, pre-#717 form. Forcing a
   * fabricated implementation would make the dev provider assert a liveness it cannot observe.
   */
  default java.util.Map<String, PremiumFeedStatus> premiumFeedStatus() {
    return java.util.Map.of();
  }

  /**
   * True when a trail premium poll is running for {@code occSymbol} (compact or space-padded form).
   * Read-only: lets the display-marks path reuse that poll's quote instead of polling a second
   * time. Default false (providers that do not poll).
   */
  default boolean premiumPollActive(String occSymbol) {
    return false;
  }

  /**
   * The quote from the last successful trail premium poll for {@code occSymbol} (compact or
   * space-padded form), or empty when none has landed. Read-only; never triggers a request.
   */
  default Optional<Quote> lastPolledQuote(String occSymbol) {
    return Optional.empty();
  }

  /**
   * The last stock trade already received on the equity stream for {@code ticker}, or empty.
   * Passive: never subscribes, never changes stream dispatch. Display-only.
   */
  default Optional<Tick> lastEquityTick(String ticker) {
    return Optional.empty();
  }
}
