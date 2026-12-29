package com.ohmytradeagent.marketdata.activities;

import com.ohmytradeagent.contract.activities.BounceMarketActivity;
import com.ohmytradeagent.marketdata.provider.MarketDataProvider;
import com.ohmytradeagent.marketdata.provider.Quote;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Closing Bell Bounce (PLAN-2026-12-23 Phase 1) worker-side implementation of {@link
 * BounceMarketActivity}, registered on the {@code market-data} task queue.
 *
 * <p><b>Price source:</b> {@link #underlying} reads the NBBO mid from {@link
 * MarketDataProvider#latestEquityQuote} (not the last trade). The research page used a 2:55 PM
 * trade/bar price; live uses the NBBO mid. The audit row records this difference.
 *
 * <p><b>Contract pick vs page:</b> the research page selected among contracts that TRADED in the
 * prior 10 minutes using trade prices; {@link #pickContract} selects among two-sided quotes (bid
 * &gt; 0 and ask &gt; 0) using the quote mid. The selection rule (closest mid to targetPremium; tie
 * → lower strike) lives only here; there is no copy in {@code BounceRules}.
 *
 * <p>No method throws on missing or stale data; all error paths return a non-null {@code reason}.
 */
@Component
public class BounceMarketActivityImpl implements BounceMarketActivity {

  static final String VIX_CSV_URL =
      "https://cdn.cboe.com/api/global/us_indices/daily_prices/VIX_History.csv";

  /** Trades or quotes older than this at activity-run time are considered stale (A3). */
  static final Duration STALENESS = Duration.ofSeconds(60);

  private static final DateTimeFormatter VIX_DATE_FMT =
      DateTimeFormatter.ofPattern("MM/dd/yyyy", Locale.US);

  private final MarketDataProvider provider;
  private final HttpClient httpClient;
  private final Clock clock;
  private final String vixUrl;

  @Autowired
  public BounceMarketActivityImpl(MarketDataProvider provider) {
    this(provider, productionHttpClient(), Clock.systemUTC(), VIX_CSV_URL);
  }

  /** Cboe redirects the VIX file to another host, and the JDK client does not follow by default. */
  static HttpClient productionHttpClient() {
    return HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build();
  }

  /** Visible for tests: inject clock, http client, and VIX URL. */
  BounceMarketActivityImpl(
      MarketDataProvider provider, HttpClient httpClient, Clock clock, String vixUrl) {
    this.provider = provider;
    this.httpClient = httpClient;
    this.clock = clock;
    this.vixUrl = vixUrl;
  }

  @Override
  public UnderlyingSnapshot underlying(String symbol, int closes) {
    // A3: use the NBBO mid from latestEquityQuote (not the last trade, which can be an off-market
    // print). Retry once for transient failures before returning no_price.
    Quote quote;
    try {
      quote = provider.latestEquityQuote(symbol);
    } catch (Exception first) {
      try {
        quote = provider.latestEquityQuote(symbol);
      } catch (Exception second) {
        return new UnderlyingSnapshot(null, null, null, null, null, "no_price");
      }
    }

    // Validate NBBO: both sides must be positive and ask must be >= bid.
    if (quote.bid() == null
        || quote.ask() == null
        || quote.bid().compareTo(BigDecimal.ZERO) <= 0
        || quote.ask().compareTo(BigDecimal.ZERO) <= 0
        || quote.ask().compareTo(quote.bid()) < 0) {
      return new UnderlyingSnapshot(null, null, null, null, null, "no_price");
    }

    OffsetDateTime priceAt = quote.retrievedAt();

    // A3: a null quote time or a quote older than 60 s is not usable.
    if (priceAt == null) {
      return new UnderlyingSnapshot(null, null, null, null, null, "stale_price");
    }
    if (Duration.between(priceAt.toInstant(), clock.instant()).compareTo(STALENESS) > 0) {
      return new UnderlyingSnapshot(null, null, null, priceAt, null, "stale_price");
    }

    BigDecimal price = quote.mid();
    BigDecimal bid = quote.bid();
    BigDecimal ask = quote.ask();

    if (closes == 0) {
      return new UnderlyingSnapshot(price, bid, ask, priceAt, List.of(), null);
    }
    List<DailyClose> dailyCloses = dailyCloses(symbol, closes);
    if (dailyCloses.isEmpty()) {
      return new UnderlyingSnapshot(price, bid, ask, priceAt, List.of(), "no_closes");
    }
    return new UnderlyingSnapshot(price, bid, ask, priceAt, dailyCloses, null);
  }

  @Override
  public List<DailyClose> dailyCloses(String symbol, int closes) {
    List<DailyClose> dailyCloses = provider.dailyCloses(symbol, closes);
    // Cap to the requested count in case the provider returns more.
    return dailyCloses.size() > closes
        ? dailyCloses.subList(dailyCloses.size() - closes, dailyCloses.size())
        : dailyCloses;
  }

  @Override
  public ContractPick pickContract(
      String symbol, String right, LocalDate expiry, BigDecimal targetPremium) {
    if (right == null || right.isEmpty()) {
      return new ContractPick(null, 0, null, null, null, null, "no_chain");
    }
    char rightChar = right.charAt(0);
    Map<String, Quote> chain = provider.optionChainQuotes(symbol, expiry);

    ContractPick best = pickBest(chain, rightChar, targetPremium);
    if (best == null) {
      return new ContractPick(null, 0, null, null, null, null, "no_chain");
    }

    // A3: a quote older than 60 s is recorded with reason stale_quote but its values are kept so
    // callers can observe the actual quote time and market data.
    if (best.quoteAt() != null
        && Duration.between(best.quoteAt().toInstant(), clock.instant()).compareTo(STALENESS) > 0) {
      return new ContractPick(
          best.occ(),
          best.strike(),
          best.bid(),
          best.ask(),
          best.mid(),
          best.quoteAt(),
          "stale_quote");
    }

    return best;
  }

  /**
   * Log-distance selection: filters to {@code rightChar}, requires bid &gt; 0 and ask &gt; 0, picks
   * the contract minimising {@code |ln(mid / targetPremium)|} (pick61.py:12); ties go to the lower
   * strike compared on the raw 8-digit OCC suffix (not the truncated int).
   */
  static ContractPick pickBest(Map<String, Quote> chain, char rightChar, BigDecimal targetPremium) {
    ContractPick best = null;
    double bestDist = Double.MAX_VALUE;
    long bestStrikeRaw = Long.MAX_VALUE;

    for (Map.Entry<String, Quote> e : chain.entrySet()) {
      try {
        String occ = e.getKey();
        Quote q = e.getValue();
        if (rightOf(occ) != rightChar) {
          continue;
        }
        if (q.bid() == null
            || q.ask() == null
            || q.bid().compareTo(BigDecimal.ZERO) <= 0
            || q.ask().compareTo(BigDecimal.ZERO) <= 0) {
          continue;
        }
        int strike = strikeOf(occ);
        long strikeRaw = Long.parseLong(occ.substring(occ.length() - 8));
        double dist = Math.abs(Math.log(q.mid().doubleValue() / targetPremium.doubleValue()));
        if (best == null || dist < bestDist || (dist == bestDist && strikeRaw < bestStrikeRaw)) {
          best = new ContractPick(occ, strike, q.bid(), q.ask(), q.mid(), q.retrievedAt(), null);
          bestDist = dist;
          bestStrikeRaw = strikeRaw;
        }
      } catch (RuntimeException ex) {
        // Skip malformed chain keys (unexpected format, non-numeric strike, etc.)
        continue;
      }
    }

    return best;
  }

  /** The right character (C or P) from a compact OCC; it is at position {@code len − 9}. */
  static char rightOf(String compactOcc) {
    return compactOcc.charAt(compactOcc.length() - 9);
  }

  /**
   * Integer strike from a compact OCC: the last 8 digits encode {@code strike × 1000}, so divide by
   * 1000.
   */
  static int strikeOf(String compactOcc) {
    return (int) (Long.parseLong(compactOcc.substring(compactOcc.length() - 8)) / 1000);
  }

  @Override
  public VixClose vixPrevClose() {
    try {
      HttpRequest req =
          HttpRequest.newBuilder()
              .uri(URI.create(vixUrl))
              .timeout(Duration.ofSeconds(10))
              .GET()
              .build();
      HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() != 200) {
        return new VixClose(null, 0, "vix_unavailable");
      }
      return parseVixCsv(resp.body());
    } catch (Exception e) {
      return new VixClose(null, 0, "vix_unavailable");
    }
  }

  /**
   * Parses the last data row of Cboe's {@code VIX_History.csv} (header: {@code
   * DATE,OPEN,HIGH,LOW,CLOSE}; date format {@code MM/DD/YYYY}). Returns {@code vix_unavailable}
   * when no parseable row is found.
   */
  static VixClose parseVixCsv(String csv) {
    String lastRow = null;
    for (String line : csv.split("\n")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("DATE")) {
        continue;
      }
      lastRow = trimmed;
    }
    if (lastRow == null) {
      return new VixClose(null, 0, "vix_unavailable");
    }
    try {
      String[] cols = lastRow.split(",");
      if (cols.length < 5) {
        return new VixClose(null, 0, "vix_unavailable");
      }
      LocalDate date = LocalDate.parse(cols[0].trim(), VIX_DATE_FMT);
      double close = Double.parseDouble(cols[4].trim());
      return new VixClose(date, close, null);
    } catch (Exception e) {
      return new VixClose(null, 0, "vix_unavailable");
    }
  }
}
