package com.ohmytradeagent.tdbff.watchlist;

import com.ohmytradeagent.tdbff.proximity.MarketDataQuoteClient;
import com.ohmytradeagent.tdbff.proximity.MarketDataQuoteClient.EquityBar;
import com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.DatedIdeas;
import com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea;
import jakarta.annotation.PreDestroy;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Today's watchlist for the /live chain picker: the recorded ideas plus, per idea, whether and when
 * the stock crossed its level ({@link WatchlistCrossing}) and where it is now.
 *
 * <p>Bars are read once per ticker (several ideas share a ticker) and cached for {@link #BARS_TTL}:
 * every viewer opening the picker would otherwise re-read the whole session from Alpaca. A ticker
 * whose bars cannot be read leaves its ideas {@code unknown} — never "waiting", which would claim
 * the stock has not crossed.
 */
@Component
public class WatchlistToday {

  private static final Logger log = LoggerFactory.getLogger(WatchlistToday.class);

  static final ZoneId ET = ZoneId.of("America/New_York");
  private static final LocalTime OPEN = LocalTime.of(9, 30);
  private static final LocalTime CLOSE = LocalTime.of(16, 0);
  private static final Duration BARS_TTL = Duration.ofSeconds(30);

  /** One idea as the picker shows it. {@code crossedAt}/{@code last} are null when unknown. */
  public record IdeaView(
      Idea idea, String status, Instant crossedAt, BigDecimal last, BigDecimal distancePct) {}

  /**
   * {@code ideas} is null when nothing was posted for {@code etDate}. Then {@code previous} is the
   * most recent earlier list, for display only (null when there is none): its ideas are NOT today's
   * and carry no crossing status. {@code replica} is the replicated list (null when there is none
   * or it could not be read).
   */
  public record Today(
      LocalDate etDate, List<IdeaView> ideas, DatedIdeas previous, Replica replica) {}

  /**
   * The replicated list for {@code etDate} (today's, else the most recent earlier one). {@code
   * views} carries the same crossing status as today's posted ideas when it is today's list, and is
   * null for an earlier list, which is display only like {@link Today#previous()}.
   */
  public record Replica(LocalDate etDate, List<Idea> ideas, List<IdeaView> views) {}

  private record CachedBars(Instant readAt, List<EquityBar> bars) {}

  private final WatchlistDailyReader reader;
  private final MarketDataQuoteClient marketData;
  private final Clock clock;
  private final Map<String, CachedBars> barsCache = new ConcurrentHashMap<>();
  // Bounded fan-out: a watchlist is ~5-20 tickers, and each read is one Alpaca call or more.
  private final ExecutorService pool = Executors.newFixedThreadPool(4);

  @Autowired
  public WatchlistToday(WatchlistDailyReader reader, MarketDataQuoteClient marketData) {
    this(reader, marketData, Clock.systemUTC());
  }

  WatchlistToday(WatchlistDailyReader reader, MarketDataQuoteClient marketData, Clock clock) {
    this.reader = reader;
    this.marketData = marketData;
    this.clock = clock;
  }

  @PreDestroy
  void shutdown() {
    pool.shutdownNow();
  }

  /**
   * Throws when the watchlist itself cannot be read (the caller answers 503). A replicated list
   * that cannot be read is logged and left out, never failing the posted list.
   */
  public Today today() {
    ZonedDateTime now = clock.instant().atZone(ET);
    LocalDate etDate = now.toLocalDate();
    List<Idea> ideas = reader.ideasFor(etDate);
    DatedIdeas replica = replicaOnOrBefore(etDate);
    boolean replicaIsToday = replica != null && replica.etDate().equals(etDate);

    // One bars read per ticker across both lists: the replica repeats the posted list's stocks.
    Map<String, CompletableFuture<List<EquityBar>>> barsByTicker = new LinkedHashMap<>();
    List<Idea> live = new ArrayList<>(ideas == null ? List.of() : ideas);
    if (replicaIsToday) {
      live.addAll(replica.ideas());
    }
    for (Idea idea : live) {
      barsByTicker.computeIfAbsent(
          idea.ticker(), t -> CompletableFuture.supplyAsync(() -> sessionBars(t, now), pool));
    }

    Replica replicaOut =
        replica == null
            ? null
            : new Replica(
                replica.etDate(),
                replica.ideas(),
                replicaIsToday ? views(replica.ideas(), barsByTicker) : null);
    if (ideas == null) {
      return new Today(etDate, null, reader.latestBefore(etDate), replicaOut);
    }
    return new Today(etDate, views(ideas, barsByTicker), null, replicaOut);
  }

  private DatedIdeas replicaOnOrBefore(LocalDate etDate) {
    try {
      return reader.replicaOnOrBefore(etDate);
    } catch (RuntimeException e) {
      log.warn("watchlist replica read failed: {}", e.getMessage());
      return null;
    }
  }

  private static List<IdeaView> views(
      List<Idea> ideas, Map<String, CompletableFuture<List<EquityBar>>> barsByTicker) {
    List<IdeaView> out = new ArrayList<>();
    for (Idea idea : ideas) {
      out.add(view(idea, barsByTicker.get(idea.ticker()).join()));
    }
    return out;
  }

  static IdeaView view(Idea idea, List<EquityBar> bars) {
    if (bars == null) {
      return new IdeaView(idea, "unknown", null, null, null);
    }
    BigDecimal last = bars.isEmpty() ? null : bars.get(bars.size() - 1).close();
    BigDecimal distance =
        last == null
            ? null
            : last.subtract(idea.level())
                .multiply(BigDecimal.valueOf(100))
                .divide(idea.level(), 2, RoundingMode.HALF_UP);
    Instant crossedAt = WatchlistCrossing.firstCross(bars, idea.direction(), idea.level());
    return new IdeaView(idea, crossedAt == null ? "waiting" : "crossed", crossedAt, last, distance);
  }

  /**
   * Today's regular-session bars so far, or null when they could not be read. Before the open this
   * is an empty list: nothing has crossed yet.
   */
  private List<EquityBar> sessionBars(String ticker, ZonedDateTime now) {
    ZonedDateTime open = now.with(OPEN);
    if (now.isBefore(open)) {
      return List.of();
    }
    CachedBars cached = barsCache.get(ticker);
    Instant nowInstant = now.toInstant();
    if (cached != null
        && cached.readAt().atZone(ET).toLocalDate().equals(now.toLocalDate())
        && cached.readAt().plus(BARS_TTL).isAfter(nowInstant)) {
      return cached.bars();
    }
    ZonedDateTime end = now.isAfter(now.with(CLOSE)) ? now.with(CLOSE) : now;
    List<EquityBar> bars = marketData.equityBars1m(ticker, open.toInstant(), end.toInstant());
    if (bars != null) {
      barsCache.put(ticker, new CachedBars(nowInstant, bars));
    }
    return bars;
  }
}
