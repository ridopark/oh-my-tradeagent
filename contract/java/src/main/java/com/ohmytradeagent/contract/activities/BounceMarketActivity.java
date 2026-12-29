package com.ohmytradeagent.contract.activities;

import io.temporal.activity.ActivityInterface;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Closing Bell Bounce (PLAN-2026-12-23 Phase 1) cross-service contract. Implementation lives in
 * {@code services/market-data}; the bounce session workflow declares a stub against this interface
 * on the {@code market-data} task queue. Everything non-deterministic the session needs — the
 * underlying's NBBO mid, daily closes and the contract chain — is behind these reads.
 *
 * <p>No method throws on missing or stale data: a non-null {@code reason} in the result means the
 * datum is not usable and the session records it as-is (fail-closed, no signal).
 *
 * <p><b>Contract pick basis difference:</b> the research page selected among contracts that TRADED
 * in the prior 10 minutes using trade prices; {@link #pickContract} instead selects among two-sided
 * quotes (bid &gt; 0 and ask &gt; 0) using the quote mid. The audit row records this as {@code
 * pick_basis=quote_mid}.
 */
@ActivityInterface
public interface BounceMarketActivity {

  /**
   * NBBO mid of {@code symbol} (from the equity quote, not the last trade) and the {@code closes}
   * most-recent daily closes (today's partial bar excluded), oldest first. At most {@code closes}
   * closes are returned.
   *
   * <p>Using the NBBO mid instead of the last trade avoids off-market prints (e.g. a pre-market
   * trade at 09:00 ET that is still the "last trade" at 15:55 ET). The research page used a 2:55 PM
   * trade/bar price; the audit row records this difference as {@code price_basis=nbbo_mid}.
   *
   * @param symbol underlying ticker (e.g. {@code SPY}, {@code QQQ})
   * @param closes number of daily closes to return (result capped to this count); 0 reads the price
   *     only, with an empty {@code closes} and no {@code no_closes} reason
   * @return snapshot with {@code reason=null} on success; {@code no_price} when the quote is
   *     unavailable, bid &lt;= 0, ask &lt;= 0, or ask &lt; bid; {@code stale_price} when the quote
   *     time is missing or older than 60 seconds (priceAt is still populated for the stale case so
   *     callers can observe the actual quote time); {@code no_closes} when daily close data is
   *     unavailable (price and priceAt are still populated)
   */
  UnderlyingSnapshot underlying(String symbol, int closes);

  /**
   * The closes half of {@link #underlying}, for reading ahead of the entry minute. They are final
   * by then: today's partial bar is excluded.
   *
   * @return at most {@code closes} split-adjusted daily closes, oldest first; empty when
   *     unavailable
   */
  List<DailyClose> dailyCloses(String symbol, int closes);

  /**
   * Picks the contract on {@code symbol}/{@code right}/{@code expiry} whose quote mid is closest to
   * {@code targetPremium} among two-sided quotes (bid &gt; 0 and ask &gt; 0). Ties go to the lower
   * strike.
   *
   * @param right "C" for call, "P" for put
   * @return pick with {@code reason=null} on success; {@code no_chain} when no two-sided quote
   *     exists for the right on that expiry; {@code stale_quote} when the best quote is older than
   *     60 seconds (all fields still populated so callers can observe the actual quote time)
   */
  ContractPick pickContract(
      String symbol, String right, LocalDate expiry, BigDecimal targetPremium);

  /**
   * Last row of Cboe's public VIX History CSV ({@code
   * https://cdn.cboe.com/api/global/us_indices/daily_prices/VIX_History.csv}). Fetched with a
   * 10-second timeout and <em>no custom headers</em>.
   *
   * @return close with {@code reason=null} on success; {@code vix_unavailable} on HTTP failure,
   *     non-200 response, or malformed CSV
   */
  VixClose vixPrevClose();

  /** A single completed daily close. */
  record DailyClose(LocalDate date, double close) {}

  /**
   * @param price NBBO mid at quote time; null when {@code reason} is set
   * @param bid NBBO bid at quote time; null when {@code reason} is set
   * @param ask NBBO ask at quote time; null when {@code reason} is set
   * @param priceAt time of the NBBO quote; null when {@code reason} is {@code no_price} or when the
   *     quote has no timestamp; populated for {@code stale_price} (non-null quote time) and success
   * @param closes daily closes oldest-first; null when {@code reason} is {@code no_price} or {@code
   *     stale_price}; empty list when {@code reason} is {@code no_closes}
   * @param reason null on success; otherwise why the snapshot is not usable
   */
  record UnderlyingSnapshot(
      BigDecimal price,
      BigDecimal bid,
      BigDecimal ask,
      OffsetDateTime priceAt,
      List<DailyClose> closes,
      String reason) {}

  /**
   * @param occ compact OCC; null when {@code reason} is {@code no_chain}
   * @param strike integer strike; 0 when {@code reason} is {@code no_chain}
   * @param bid bid at quote time; null when {@code reason} is {@code no_chain}
   * @param ask ask at quote time; null when {@code reason} is {@code no_chain}
   * @param mid mid at quote time; null when {@code reason} is {@code no_chain}
   * @param quoteAt time the quote was taken; null when {@code reason} is {@code no_chain};
   *     populated for {@code stale_quote} and success
   * @param reason null on success; otherwise why the pick is not usable
   */
  record ContractPick(
      String occ,
      int strike,
      BigDecimal bid,
      BigDecimal ask,
      BigDecimal mid,
      OffsetDateTime quoteAt,
      String reason) {}

  /**
   * @param date date of the VIX close; null when {@code reason} is set
   * @param close VIX closing value; 0 when {@code reason} is set
   * @param reason null on success; otherwise why the close is not usable
   */
  record VixClose(LocalDate date, double close, String reason) {}
}
