package com.ohmytradeagent.marketdata.provider.alpaca;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.marketdata.provider.ChainContract;
import com.ohmytradeagent.marketdata.provider.PremiumFeedStatus;
import com.ohmytradeagent.marketdata.provider.Quote;
import com.ohmytradeagent.marketdata.provider.Subscription;
import com.ohmytradeagent.marketdata.provider.Tick;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

/**
 * Drives {@link AlpacaMarketData} against an in-process {@link MockWebServer} for the REST snapshot
 * path. The option-premium feed is a REST poll (not a WS): tests exercise {@link
 * AlpacaMarketData#pollOnce} directly against an enqueued snapshot for the fan-out, and the stock
 * trade stream's message handler via {@link AlpacaMarketData#dispatchStockWsMessage}.
 */
class AlpacaMarketDataTest {

  private MockWebServer server;
  private AlpacaMarketData provider;
  private final ObjectMapper mapper = new ObjectMapper();
  private ScheduledExecutorService scheduler;

  @BeforeEach
  void start() throws IOException {
    server = new MockWebServer();
    server.start();
    RestClient client =
        RestClient.builder()
            .baseUrl(server.url("/").toString().replaceAll("/$", ""))
            .defaultHeader("APCA-API-KEY-ID", "key-id-for-test")
            .defaultHeader("APCA-API-SECRET-KEY", "key-secret-for-test")
            .defaultHeader("Accept", "application/json")
            .build();
    AlpacaMarketDataProperties props =
        new AlpacaMarketDataProperties(
            server.url("/").toString().replaceAll("/$", ""),
            "wss://example.invalid/should-not-connect",
            "key-id-for-test",
            "key-secret-for-test",
            "",
            "",
            null);
    scheduler = Executors.newSingleThreadScheduledExecutor();
    provider = new AlpacaMarketData(client, mapper, props, HttpClient.newHttpClient(), scheduler);
  }

  @AfterEach
  void stop() throws IOException {
    scheduler.shutdownNow();
    server.shutdown();
  }

  @Test
  void snapshotQuote_happyPath_extractsBidAskAndMid() throws Exception {
    // Alpaca keys the snapshot response by the COMPACT OCC it received (no space-padding).
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(
                "{\"snapshots\":{\"NVDA260516C00140000\":{\"latestQuote\":"
                    + "{\"bp\":1.20,\"ap\":1.30,\"t\":\"2026-05-15T17:22:31.123Z\"}}}}"));

    // Caller passes the space-padded canonical OCC; the provider must compact it for Alpaca.
    Optional<Quote> q = provider.snapshotQuote("NVDA  260516C00140000");

    assertThat(q).isPresent();
    Quote quote = q.get();
    assertThat(quote.bid()).isEqualByComparingTo("1.20");
    assertThat(quote.ask()).isEqualByComparingTo("1.30");
    assertThat(quote.mid()).isEqualByComparingTo("1.25");

    RecordedRequest req = server.takeRequest();
    assertThat(req.getMethod()).isEqualTo("GET");
    assertThat(req.getPath()).startsWith("/v1beta1/options/snapshots");
    // Regression guard: the request must carry the COMPACT symbol — a padded OCC 400s
    // ("invalid symbol") at Alpaca and silently degrades bounded limits to marketable.
    assertThat(req.getPath()).contains("NVDA260516C00140000");
    assertThat(req.getPath()).doesNotContain("%20").doesNotContain("+");
    assertThat(req.getHeader("APCA-API-KEY-ID")).isEqualTo("key-id-for-test");
  }

  @Test
  void optionDayVolume_readsTodaysDailyBar_withCompactSymbol() throws Exception {
    String today = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")) + "T05:00:00Z";
    server.enqueue(
        json(
            "{\"snapshots\":{\"NVDA260516C00140000\":{\"dailyBar\":{\"v\":742,\"t\":\""
                + today
                + "\"}}}}"));
    assertThat(provider.optionDayVolume("NVDA  260516C00140000")).contains(742L);
    assertThat(server.takeRequest().getPath()).contains("NVDA260516C00140000");
  }

  // Before the first trade of the day the snapshot still holds yesterday's bar: that is zero today.
  @Test
  void dayVolume_barFromAnEarlierSession_countsAsZeroToday() throws Exception {
    java.time.LocalDate today = java.time.LocalDate.parse("2026-12-21");
    JsonNode stale = mapper.readTree("{\"v\":9000,\"t\":\"2026-12-18T05:00:00Z\"}");
    JsonNode fresh = mapper.readTree("{\"v\":9000,\"t\":\"2026-12-21T05:00:00Z\"}");
    assertThat(AlpacaMarketData.dayVolume(stale, today)).contains(0L);
    assertThat(AlpacaMarketData.dayVolume(fresh, today)).contains(9000L);
    assertThat(AlpacaMarketData.dayVolume(mapper.readTree("{\"v\":9000}"), today)).isEmpty();
  }

  @Test
  void optionDayVolume_noDailyBar_orHttpError_isEmpty() {
    server.enqueue(json("{\"snapshots\":{\"NVDA260516C00140000\":{}}}"));
    assertThat(provider.optionDayVolume("NVDA  260516C00140000")).isEmpty();
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{}"));
    assertThat(provider.optionDayVolume("NVDA  260516C00140000")).isEmpty();
  }

  @Test
  void avgDollarVolume_averagesLastSessions_excludesToday_andNeedsHalfTheSessions()
      throws Exception {
    java.time.LocalDate today = java.time.LocalDate.parse("2026-12-18");
    StringBuilder bars = new StringBuilder("[");
    // 12 earlier sessions of $100 x 1,000,000 shares, then today's partial bar (must be ignored).
    for (int d = 1; d <= 12; d++) {
      bars.append(
          String.format("{\"t\":\"2026-12-%02dT05:00:00Z\",\"v\":1000000,\"vw\":100.0},", d));
    }
    bars.append("{\"t\":\"2026-12-18T05:00:00Z\",\"v\":999999999,\"vw\":100.0}]");
    JsonNode node = mapper.readTree(bars.toString());
    assertThat(AlpacaMarketData.avgDollarVolume(node, today, 20)).contains(1.0e8);
    // Only the last `sessions` bars count.
    assertThat(AlpacaMarketData.avgDollarVolume(node, today, 4)).contains(1.0e8);
    // Fewer than half the sessions asked for: no answer.
    assertThat(AlpacaMarketData.avgDollarVolume(node, today, 30)).isEmpty();
  }

  @Test
  void avgDailyDollarVolume_httpError_isEmpty() {
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{}"));
    assertThat(provider.avgDailyDollarVolume("NVDA", 20)).isEmpty();
  }

  // --- dailyCloses (closing-bell-bounce EMA input) ---

  @Test
  void dailyCloses_assertsQueryParams_andDropsTodaysBar() throws Exception {
    // Three bars: two before today, one for today — today must be excluded.
    java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York"));
    java.time.LocalDate d1 = today.minusDays(2);
    java.time.LocalDate d2 = today.minusDays(1);
    String bars =
        "["
            + "{\"t\":\""
            + d1
            + "T05:00:00Z\",\"c\":100.0},"
            + "{\"t\":\""
            + d2
            + "T05:00:00Z\",\"c\":101.5},"
            + "{\"t\":\""
            + today
            + "T05:00:00Z\",\"c\":999.0}"
            + "]";
    server.enqueue(json("{\"bars\":" + bars + "}"));

    var result = provider.dailyCloses("SPY", 10);

    // Today's bar must be excluded; the two older ones must appear oldest-first.
    assertThat(result).hasSize(2);
    assertThat(result.get(0).date()).isEqualTo(d1);
    assertThat(result.get(0).close()).isEqualTo(100.0);
    assertThat(result.get(1).date()).isEqualTo(d2);
    assertThat(result.get(1).close()).isEqualTo(101.5);

    // Query parameters must match the expected Alpaca daily bars endpoint.
    // dailyCloses uses split-adjusted closes so the EMA and move-ratio are split-adjusted.
    RecordedRequest req = server.takeRequest();
    assertThat(req.getPath())
        .startsWith("/v2/stocks/SPY/bars")
        .contains("timeframe=1Day")
        .contains("feed=sip")
        .contains("adjustment=split");
  }

  @Test
  void dailyCloses_httpError_returnsEmptyList() {
    server.enqueue(new MockResponse().setResponseCode(503));
    assertThat(provider.dailyCloses("SPY", 10)).isEmpty();
  }

  // --- watchlist reference (replicated list): prior close, average true range, pre-09:15 price ---

  private static final java.time.LocalDate REF_DAY = java.time.LocalDate.parse("2026-12-21");

  /**
   * {@code count} daily bars ending 2026-12-19, oldest first: the oldest has a huge range, the
   * middle ones are 102/100/101, the newest gaps up to 110/109/109.5; then the etDate bar.
   */
  private static String dailyBars(int count) {
    StringBuilder bars = new StringBuilder("[");
    for (int i = 0; i < count; i++) {
      String day = java.time.LocalDate.parse("2026-12-19").minusDays(count - 1 - i).toString();
      String hlc =
          i == 0
              ? "\"h\":200,\"l\":1,\"c\":100"
              : i == count - 1
                  ? "\"h\":110,\"l\":109,\"c\":109.5"
                  : "\"h\":102,\"l\":100,\"c\":101";
      bars.append("{\"t\":\"").append(day).append("T05:00:00Z\",").append(hlc).append("},");
    }
    return bars.append("{\"t\":\"2026-12-21T05:00:00Z\",\"h\":999,\"l\":1,\"c\":500}]").toString();
  }

  private static String minuteBar(String utc, double close) {
    return "{\"t\":\"2026-12-21T" + utc + ":00Z\",\"c\":" + close + "}";
  }

  @Test
  void watchlistReference_averagesTrueRangeOverExactly14Sessions() throws Exception {
    // 15 bars: the 14 newest are averaged, the oldest only lends its close (100) to the next one.
    // 13 sessions of true range 2 (102-100, with prior closes 100 and 101) and the last one 9
    // (110 against the prior close 101): (13*2 + 9) / 14 = 2.5, over the prior close 109.5.
    var ref =
        AlpacaMarketData.watchlistReference(
                mapper.readTree(dailyBars(15)), java.util.List.of(), REF_DAY)
            .orElseThrow();
    assertThat(ref.priorClose()).isEqualTo(109.5);
    assertThat(ref.avgRangePct())
        .isCloseTo(2.5 / 109.5, org.assertj.core.data.Offset.offset(1e-12));
    // No premarket bar: the price is the prior close.
    assertThat(ref.price()).isEqualTo(109.5);

    // A 16th, older bar changes nothing: its huge range is outside the 14 sessions.
    var longer =
        AlpacaMarketData.watchlistReference(
                mapper.readTree(dailyBars(16)), java.util.List.of(), REF_DAY)
            .orElseThrow();
    assertThat(longer.avgRangePct())
        .isCloseTo(2.5 / 109.5, org.assertj.core.data.Offset.offset(1e-12));
  }

  @Test
  void watchlistReference_tooFewBars_orUnusableFigures_isEmpty() throws Exception {
    assertThat(
            AlpacaMarketData.watchlistReference(
                mapper.readTree(dailyBars(14)), java.util.List.of(), REF_DAY))
        .isEmpty();
    // Flat bars: an average range of zero is not usable.
    StringBuilder flat = new StringBuilder("[");
    for (int d = 1; d <= 15; d++) {
      flat.append(
          String.format(
              "{\"t\":\"2026-12-%02dT05:00:00Z\",\"h\":50,\"l\":50,\"c\":50}%s",
              d, d < 15 ? "," : "]"));
    }
    assertThat(
            AlpacaMarketData.watchlistReference(
                mapper.readTree(flat.toString()), java.util.List.of(), REF_DAY))
        .isEmpty();
  }

  @Test
  void premarketPrice_isTheLastBarFrom0400UpToButNotIncluding0915NewYork() throws Exception {
    // New York is UTC-5 on 2026-12-21: 04:00 = 09:00Z, 09:15 = 14:15Z.
    JsonNode bars =
        mapper.readTree(
            "["
                + minuteBar("08:59", 1.0)
                + ","
                + minuteBar("09:00", 2.0)
                + ","
                + minuteBar("14:14", 3.0)
                + ","
                + minuteBar("14:15", 4.0)
                + "]");
    assertThat(AlpacaMarketData.premarketPrice(bars, REF_DAY)).hasValue(3.0);

    JsonNode firstOnly =
        mapper.readTree("[" + minuteBar("08:59", 1.0) + "," + minuteBar("09:00", 2.0) + "]");
    assertThat(AlpacaMarketData.premarketPrice(firstOnly, REF_DAY)).hasValue(2.0);

    JsonNode outside =
        mapper.readTree("[" + minuteBar("08:59", 1.0) + "," + minuteBar("14:15", 4.0) + "]");
    assertThat(AlpacaMarketData.premarketPrice(outside, REF_DAY)).isEmpty();
    // ...and the reference then falls back to the prior close.
    assertThat(
            AlpacaMarketData.watchlistReference(mapper.readTree(dailyBars(15)), outside, REF_DAY)
                .orElseThrow()
                .price())
        .isEqualTo(109.5);
    assertThat(
            AlpacaMarketData.watchlistReference(mapper.readTree(dailyBars(15)), bars, REF_DAY)
                .orElseThrow()
                .price())
        .isEqualTo(3.0);
  }

  @Test
  void watchlistReference_readsDailyThenPremarketBars_andHttpErrorIsEmpty() throws Exception {
    server.enqueue(json("{\"bars\":" + dailyBars(15) + "}"));
    server.enqueue(
        json("{\"bars\":[" + minuteBar("13:00", 111.25) + "],\"next_page_token\":null}"));

    assertThat(provider.watchlistReference("NVDA", REF_DAY).orElseThrow().price())
        .isEqualTo(111.25);
    assertThat(server.takeRequest().getPath())
        .startsWith("/v2/stocks/NVDA/bars?")
        .contains("timeframe=1Day")
        .contains("feed=sip")
        .contains("adjustment=raw");
    assertThat(server.takeRequest().getPath())
        .contains("timeframe=1Min")
        .contains("start=2026-12-21T09:00:00Z")
        .contains("end=2026-12-21T14:15:00Z");

    server.enqueue(new MockResponse().setResponseCode(503).setBody("{}"));
    assertThat(provider.watchlistReference("NVDA", REF_DAY)).isEmpty();
    // The daily bars read, the premarket read fails: unusable, not a silent prior-close price.
    server.enqueue(json("{\"bars\":" + dailyBars(15) + "}"));
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{}"));
    assertThat(provider.watchlistReference("NVDA", REF_DAY)).isEmpty();
  }

  @Test
  void snapshotQuote_missingLatestQuote_returnsEmpty() {
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"snapshots\":{}}"));

    Optional<Quote> q = provider.snapshotQuote("NVDA  260516C00140000");
    assertThat(q).isEmpty();
  }

  @Test
  void snapshotQuote_5xx_returnsEmpty() {
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"message\":\"down\"}"));
    Optional<Quote> q = provider.snapshotQuote("NVDA  260516C00140000");
    assertThat(q).isEmpty();
  }

  @Test
  void snapshotEquityTrade_carriesTheTradesOwnTimestamp() throws Exception {
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"latestTrade\":{\"p\":140.10,\"t\":\"2026-10-01T13:30:00.25Z\"}}"));

    Optional<Tick> t = provider.snapshotEquityTrade("NVDA");

    assertThat(t).isPresent();
    assertThat(t.get().occSymbol()).isEqualTo("NVDA");
    assertThat(t.get().premium()).isEqualByComparingTo("140.10");
    assertThat(t.get().retrievedAt().toInstant())
        .isEqualTo(Instant.parse("2026-10-01T13:30:00.25Z"));
    assertThat(server.takeRequest().getPath()).isEqualTo("/v2/stocks/NVDA/snapshot");
  }

  @Test
  void snapshotEquityTrade_missingOrBadTimestamp_returnsEmptyRatherThanAFreshStamp() {
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"latestTrade\":{\"p\":140.10}}"));
    assertThat(provider.snapshotEquityTrade("NVDA")).isEmpty();
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"latestTrade\":{\"p\":140.10,\"t\":\"garbage\"}}"));
    assertThat(provider.snapshotEquityTrade("NVDA")).isEmpty();
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{}"));
    assertThat(provider.snapshotEquityTrade("NVDA")).isEmpty();
  }

  // --- PLAN-2026-12-21 Phase 2 latestEquityQuote: the confirm-on-fire NBBO read ---

  @Test
  void latestEquityQuote_readsTheSipNbboWithTheQuotesOwnTime() throws Exception {
    server.enqueue(
        json(
            "{\"symbol\":\"SPY\",\"quote\":{\"t\":\"2026-12-21T18:20:32.240104Z\",\"ax\":\"V\","
                + "\"ap\":730.37,\"as\":2,\"bx\":\"Q\",\"bp\":730.36,\"bs\":3,\"c\":[\"R\"],"
                + "\"z\":\"B\"}}"));

    Quote q = provider.latestEquityQuote("SPY");

    assertThat(q.occSymbol()).isEqualTo("SPY");
    assertThat(q.bid()).isEqualByComparingTo("730.36");
    assertThat(q.ask()).isEqualByComparingTo("730.37");
    assertThat(q.retrievedAt().toInstant()).isEqualTo(Instant.parse("2026-12-21T18:20:32.240104Z"));
    // No stock feed configured in this fixture: the consolidated (SIP) quote is the default.
    assertThat(server.takeRequest().getPath()).isEqualTo("/v2/stocks/SPY/quotes/latest?feed=sip");
  }

  @Test
  void latestEquityQuote_readsTheConfiguredStockFeed() throws Exception {
    String base = server.url("/").toString().replaceAll("/$", "");
    AlpacaMarketData iex =
        new AlpacaMarketData(
            RestClient.builder().baseUrl(base).build(),
            mapper,
            new AlpacaMarketDataProperties(base, "", "k", "s", "", "iex", null),
            HttpClient.newHttpClient(),
            scheduler);
    server.enqueue(
        json("{\"symbol\":\"SPY\",\"quote\":{\"t\":\"2026-12-21T18:20:32Z\",\"ap\":1,\"bp\":1}}"));

    iex.latestEquityQuote("SPY");

    assertThat(server.takeRequest().getPath()).isEqualTo("/v2/stocks/SPY/quotes/latest?feed=iex");
  }

  @Test
  void latestEquityQuote_httpError_throwsWithTheStatus() {
    server.enqueue(new MockResponse().setResponseCode(403).setBody("{\"message\":\"forbidden\"}"));

    assertThatThrownBy(() -> provider.latestEquityQuote("SPY")).hasMessageContaining("403");
  }

  @Test
  void latestEquityQuote_missingField_throwsRatherThanGuessing() {
    // No bid: a one-sided quote cannot confirm anything.
    server.enqueue(
        json("{\"symbol\":\"SPY\",\"quote\":{\"t\":\"2026-12-21T18:20:32Z\",\"ap\":1}}"));
    assertThatThrownBy(() -> provider.latestEquityQuote("SPY"))
        .isInstanceOf(IllegalStateException.class);
    // No quote time: never stamp an old quote with the fetch time.
    server.enqueue(json("{\"symbol\":\"SPY\",\"quote\":{\"ap\":1,\"bp\":1}}"));
    assertThatThrownBy(() -> provider.latestEquityQuote("SPY"))
        .isInstanceOf(IllegalStateException.class);
    // No quote object at all.
    server.enqueue(json("{\"symbol\":\"SPY\"}"));
    assertThatThrownBy(() -> provider.latestEquityQuote("SPY"))
        .isInstanceOf(IllegalStateException.class);
  }

  // --- #783 snapshotGreeks: entry-time IV + greeks for the trade-context recorder ---

  @Test
  void snapshotGreeks_happyPath_extractsIvAndGreeks() throws Exception {
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(
                "{\"snapshots\":{\"NVDA260516C00140000\":{"
                    + "\"latestQuote\":{\"bp\":1.20,\"ap\":1.30,\"t\":\"2026-05-15T17:22:31Z\"},"
                    + "\"impliedVolatility\":0.5432,"
                    + "\"greeks\":{\"delta\":0.61,\"gamma\":0.042,\"theta\":-0.118,"
                    + "\"vega\":0.093,\"rho\":0.021}}}}"));

    Optional<com.ohmytradeagent.marketdata.provider.OptionGreeks> g =
        provider.snapshotGreeks("NVDA  260516C00140000");

    assertThat(g).isPresent();
    assertThat(g.get().impliedVolatility()).isEqualByComparingTo("0.5432");
    assertThat(g.get().delta()).isEqualByComparingTo("0.61");
    assertThat(g.get().gamma()).isEqualByComparingTo("0.042");
    assertThat(g.get().theta()).isEqualByComparingTo("-0.118");
    assertThat(g.get().vega()).isEqualByComparingTo("0.093");

    RecordedRequest req = server.takeRequest();
    assertThat(req.getPath()).startsWith("/v1beta1/options/snapshots");
    // Same compact-OCC contract as snapshotQuote: a padded symbol 400s at Alpaca.
    assertThat(req.getPath()).contains("NVDA260516C00140000");
    assertThat(req.getPath()).doesNotContain("%20").doesNotContain("+");
  }

  /** IV without a greeks node (Alpaca omits greeks on some illiquid contracts): partial record. */
  @Test
  void snapshotGreeks_missingGreeksNode_returnsIvWithNullGreeks() {
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(
                "{\"snapshots\":{\"NVDA260516C00140000\":{"
                    + "\"latestQuote\":{\"bp\":1.20,\"ap\":1.30},"
                    + "\"impliedVolatility\":0.44}}}"));

    Optional<com.ohmytradeagent.marketdata.provider.OptionGreeks> g =
        provider.snapshotGreeks("NVDA  260516C00140000");

    assertThat(g).isPresent();
    assertThat(g.get().impliedVolatility()).isEqualByComparingTo("0.44");
    assertThat(g.get().delta()).isNull();
    assertThat(g.get().theta()).isNull();
  }

  @Test
  void snapshotGreeks_missingSnapshotOrNoFields_returnsEmpty() {
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody("{\"snapshots\":{}}"));
    assertThat(provider.snapshotGreeks("NVDA  260516C00140000")).isEmpty();

    // Snapshot present but carrying neither impliedVolatility nor greeks: nothing to record.
    server.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(
                "{\"snapshots\":{\"NVDA260516C00140000\":{"
                    + "\"latestQuote\":{\"bp\":1.20,\"ap\":1.30}}}}"));
    assertThat(provider.snapshotGreeks("NVDA  260516C00140000")).isEmpty();
  }

  @Test
  void snapshotGreeks_5xx_returnsEmpty() {
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"message\":\"down\"}"));
    assertThat(provider.snapshotGreeks("NVDA  260516C00140000")).isEmpty();
  }

  // --- Phase 2c.3 option premium: REST poll fan-out (replaces the dead msgpack options WS) ---

  /**
   * Provider wired to the MockWebServer REST snapshot path but with the auto-start poll suppressed,
   * so a test can drive {@link AlpacaMarketData#pollOnce} deterministically (one enqueued snapshot
   * per call) instead of racing the recurring scheduler task against the mock dispatcher queue.
   */
  private AlpacaMarketData premiumProvider(com.ohmytradeagent.marketdata.health.FeedHealth fh) {
    RestClient client =
        RestClient.builder()
            .baseUrl(server.url("/").toString().replaceAll("/$", ""))
            .defaultHeader("APCA-API-KEY-ID", "key-id-for-test")
            .defaultHeader("APCA-API-SECRET-KEY", "key-secret-for-test")
            .defaultHeader("Accept", "application/json")
            .build();
    AlpacaMarketDataProperties props =
        new AlpacaMarketDataProperties(
            server.url("/").toString().replaceAll("/$", ""),
            "wss://example.invalid/should-not-connect",
            "key-id-for-test",
            "key-secret-for-test",
            "",
            "",
            null);
    return new AlpacaMarketData(client, mapper, props, HttpClient.newHttpClient(), scheduler, fh) {
      @Override
      void startPremiumPoll(String occSymbol) {
        // no-op: tests drive pollOnce() directly so the scheduler never races the enqueued snapshot
      }
    };
  }

  private static com.ohmytradeagent.marketdata.health.FeedHealth newFeedHealth() {
    return new com.ohmytradeagent.marketdata.health.FeedHealth(
        new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
  }

  private static MockResponse optionSnapshot(String bid, String ask) {
    return optionSnapshotFor("NVDA260516C00140000", bid, ask);
  }

  /** Snapshot with an explicit quote timestamp — the resample guard keys on it. */
  private static MockResponse optionSnapshotAt(String bid, String ask, String stamp) {
    return new MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(
            "{\"snapshots\":{\"NVDA260516C00140000\":{\"latestQuote\":{\"bp\":"
                + bid
                + ",\"ap\":"
                + ask
                + ",\"t\":\""
                + stamp
                + "\"}}}}");
  }

  private static MockResponse optionSnapshotFor(String compactOcc, String bid, String ask) {
    return new MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(
            "{\"snapshots\":{\""
                + compactOcc
                + "\":{\"latestQuote\":{\"bp\":"
                + bid
                + ",\"ap\":"
                + ask
                + ",\"t\":\"2026-05-15T17:22:31.123Z\"}}}}");
  }

  // --- option-premium outlier guard (the F1 equity guard's sibling; premium had none) ---

  private static final String OCC = "NVDA  260516C00140000";
  private static final String T1 = "2026-05-15T17:22:31.100Z";
  private static final String T2 = "2026-05-15T17:22:33.100Z";
  private static final String T3 = "2026-05-15T17:22:35.100Z";

  @Test
  void resampledQuote_sameTimestamp_isNotASecondObservation() {
    // THE break that falsified a workflow-side debounce. pollOnce emits on EVERY poll with no
    // dedup, and the timestamp comes from the QUOTE, not the poll. When the NBBO stops updating —
    // definitionally what happens when a bid is withdrawn and nothing requotes — consecutive polls
    // return the SAME quote. Counting that as two agreeing observations proves nothing.
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("1.20", "1.30", T1)); // identical quote, resampled
    p.pollOnce(OCC);

    assertThat(rx).hasSize(1);
  }

  @Test
  void withdrawnBid_isRejected() {
    // The realistic blown book. mid = (0 + 1.30)/2 = 0.65 is an arithmetic artifact, not a price
    // anything can be sold into — and it halves the premium in one tick.
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    // ask 2.00 with NO bid gives mid 1.00 — only 20% from the 1.25 reference, so it sails through
    // the outlier band. Only the no-bid check can reject it, which is what makes this test pin that
    // check rather than the band. (An earlier version used ask 1.30 -> mid 0.65, rejected by the
    // band regardless, so it passed with the bid check deleted.)
    server.enqueue(optionSnapshotAt("0", "2.00", T2));
    p.pollOnce(OCC);

    assertThat(rx).hasSize(1);
    assertThat(rx.get(0).premium()).isEqualByComparingTo("1.25");
  }

  @Test
  void uncorroboratedOutlier_isHeldAndNeverFansOut() {
    // 1.25 -> 0.30 is a 76% collapse, past the 35% band. Held, not emitted. The market then proves
    // it was a phantom by quoting normally again.
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("0.25", "0.35", T2)); // phantom, out of band
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("1.20", "1.30", T3)); // back to reality
    p.pollOnce(OCC);

    assertThat(rx).hasSize(2);
    assertThat(rx.get(0).premium()).isEqualByComparingTo("1.25");
    assertThat(rx.get(1).premium()).isEqualByComparingTo("1.25");
  }

  @Test
  void corroboratedMove_isAdmittedOnePollLate() {
    // A genuine violent move must NOT be lost — only delayed by one poll. Out-of-band means held
    // for corroboration, not dropped.
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("0.25", "0.35", T2)); // held
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("0.26", "0.34", T3)); // agrees with the CANDIDATE -> admitted
    p.pollOnce(OCC);

    assertThat(rx).hasSize(2);
    assertThat(rx.get(1).premium()).isEqualByComparingTo("0.30");
  }

  @Test
  void twoDisagreeingPhantomsDoNotCorroborateEachOther() {
    // The hole a workflow-side rule had: it required only that the second print also differ from
    // the stale reference, so any two outliers blessed each other. Agreement must be against the
    // CANDIDATE. 0.30 and 0.90 are both far from 1.25 AND far from each other -> neither admitted.
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("0.25", "0.35", T2)); // candidate 0.30
    p.pollOnce(OCC);
    // 0.60 is 52% from the 1.25 reference AND 100% from the 0.30 candidate — genuinely far from
    // both. (0.90 would NOT work: it is only 28% from the reference, inside the band, so it is
    // legitimately accepted on the reference test and never reaches the corroboration branch.)
    server.enqueue(optionSnapshotAt("0.55", "0.65", T3));
    p.pollOnce(OCC);

    assertThat(rx).hasSize(1);
  }

  @Test
  void ordinaryFastMoveWithinTheBandIsNotDelayed() {
    // The band must not fight the real market: option premium routinely moves tens of percent
    // between 2s polls, and an equity-tight band would reject that constantly.
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("1.55", "1.65", T2)); // +28%, inside the 35% band
    p.pollOnce(OCC);

    assertThat(rx).hasSize(2);
    assertThat(rx.get(1).premium()).isEqualByComparingTo("1.60");
  }

  @Test
  void rallyThenReverse_bothTicksReachTheWorkflow_soTheRunnerStillExits() {
    // The exact sequence from watchlistTimeStop_afterTarget_runnerExitsViaChandelier — the
    // PLAN-2026-07-23 Fork A regression test, which encodes "post-target the time-stop is ignored
    // and the trail governs the runner". On eod_force_flatten=false tenants that trail is the ONLY
    // automatic exit, so a filter that swallows either of these ticks strands a real-money runner.
    //
    // An earlier WORKFLOW-side version of this guard broke exactly here: it corroborated the
    // RATCHET, so the tick confirming a new high was the pullback itself, and min() then set the
    // peak to the reversal price instead of the high — loosening the giveback AND failing to fire.
    // A feed-layer guard cannot do that: it decides only whether a QUOTE IS REAL, and never touches
    // the peak. Both moves here are ordinary (+25%, -10%), well inside the band, so both pass
    // through untouched and the workflow sees precisely what it saw before the guard existed.
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("3.15", "3.25", T1)); // arm at 3.20
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("3.95", "4.05", T2)); // rally to 4.00, the high
    p.pollOnce(OCC);
    server.enqueue(optionSnapshotAt("3.55", "3.65", T3)); // reverse to 3.60, which must FIRE
    p.pollOnce(OCC);

    assertThat(rx).hasSize(3);
    assertThat(rx.get(1).premium()).isEqualByComparingTo("4.00");
    assertThat(rx.get(2).premium()).isEqualByComparingTo("3.60");
  }

  @Test
  void pollOnce_snapshot_fansOutTickWithBidAskMid_andMarksOptionConnected() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh = newFeedHealth();
    AlpacaMarketData p = premiumProvider(fh);
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium("NVDA  260516C00140000", rx::add);

    server.enqueue(optionSnapshot("1.20", "1.30"));
    p.pollOnce("NVDA  260516C00140000");

    assertThat(rx).hasSize(1);
    assertThat(rx.get(0).occSymbol()).isEqualTo("NVDA  260516C00140000");
    assertThat(rx.get(0).premium()).isEqualByComparingTo("1.25");
    assertThat(rx.get(0).bid()).isEqualByComparingTo("1.20");
    assertThat(rx.get(0).ask()).isEqualByComparingTo("1.30");
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.OPTION)).isTrue();
  }

  @Test
  void pollOnce_unsubscribedSymbol_emitsNoTick() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh = newFeedHealth();
    AlpacaMarketData p = premiumProvider(fh);
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium("NVDA  260516C00140000", rx::add);

    // A snapshot for a symbol nobody subscribed to must reach no listeners.
    server.enqueue(optionSnapshot("1.20", "1.30"));
    p.pollOnce("AAPL  260516C00190000");

    assertThat(rx).isEmpty();
  }

  @Test
  void pollOnce_emptySnapshot_emitsNoTick_andDoesNotDisconnectOnSingleMiss() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh = newFeedHealth();
    AlpacaMarketData p = premiumProvider(fh);
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium("NVDA  260516C00140000", rx::add);

    // One good poll marks the feed connected.
    server.enqueue(optionSnapshot("1.20", "1.30"));
    p.pollOnce("NVDA  260516C00140000");
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.OPTION)).isTrue();

    // A single empty snapshot: no tick, and one miss is below the disconnect threshold.
    server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"snapshots\":{}}"));
    p.pollOnce("NVDA  260516C00140000");

    assertThat(rx).hasSize(1); // still just the one good tick
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.OPTION)).isTrue();
  }

  @Test
  void pollOnce_429_emitsNoTick() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh = newFeedHealth();
    AlpacaMarketData p = premiumProvider(fh);
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium("NVDA  260516C00140000", rx::add);

    // Rate-limited: snapshotQuote swallows the HTTP error -> no tick, the recurring task survives.
    server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"message\":\"rate limit\"}"));
    p.pollOnce("NVDA  260516C00140000");

    assertThat(rx).isEmpty();
  }

  @Test
  void pollOnce_repeatedFailures_marksOptionDisconnected() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh = newFeedHealth();
    AlpacaMarketData p = premiumProvider(fh);
    p.subscribePremium("NVDA  260516C00140000", t -> {});

    // Connected after a good poll, then three straight misses crosses the disconnect threshold.
    server.enqueue(optionSnapshot("1.20", "1.30"));
    p.pollOnce("NVDA  260516C00140000");
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.OPTION)).isTrue();

    for (int i = 0; i < 3; i++) {
      server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"message\":\"down\"}"));
      p.pollOnce("NVDA  260516C00140000");
    }

    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.OPTION)).isFalse();
  }

  @Test
  void pollOnce_oneHealthyOcc_keepsOptionConnected_whileAnotherFailsPastThreshold() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh = newFeedHealth();
    AlpacaMarketData p = premiumProvider(fh);
    p.subscribePremium("NVDA  260516C00140000", t -> {});
    p.subscribePremium("AAPL  260516C00190000", t -> {});

    // NVDA is healthy...
    server.enqueue(optionSnapshotFor("NVDA260516C00140000", "1.20", "1.30"));
    p.pollOnce("NVDA  260516C00140000");

    // ...while AAPL fails three straight polls (past the per-OCC threshold).
    for (int i = 0; i < 3; i++) {
      server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"message\":\"down\"}"));
      p.pollOnce("AAPL  260516C00190000");
    }

    // One healthy contract proves the feed is alive: the aggregate gauge must stay connected. The
    // OPTION feed only flips disconnected when EVERY subscribed OCC is failing.
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.OPTION)).isTrue();
  }

  /**
   * Lifecycle: the per-OCC poll starts once on the first subscriber and is cancelled only when the
   * last subscriber leaves. Overrides {@code startPremiumPoll}/{@code stopPremiumPoll} to count the
   * lifecycle without real scheduling or REST calls.
   */
  @Test
  void premiumPoll_startsOnFirstSubscriber_stopsOnLastUnsubscribe() {
    AtomicInteger starts = new AtomicInteger();
    AtomicInteger stops = new AtomicInteger();
    AlpacaMarketData p = lifecycleCountingProvider(starts, stops);

    Subscription s1 = p.subscribePremium("NVDA  260516C00140000", t -> {});
    Subscription s2 = p.subscribePremium("NVDA  260516C00140000", t -> {});
    assertThat(starts.get()).isEqualTo(1); // second subscriber does not start a second poll
    assertThat(stops.get()).isZero();

    s1.close();
    assertThat(stops.get()).isZero(); // s2 still open -> poll stays alive

    s2.close();
    assertThat(stops.get()).isEqualTo(1); // last subscriber gone -> poll cancelled
  }

  /**
   * Concurrency: 16 first-subscribers on the same symbol behind a barrier must start exactly one
   * poll — the {@code isEmpty()->add->startPremiumPoll} compound in {@code subscribePremium} is
   * held under the per-symbol lock.
   */
  @Test
  void subscribePremium_startsPollExactlyOnce_underConcurrentFirstSubscribers() throws Exception {
    AtomicInteger starts = new AtomicInteger();
    AlpacaMarketData p = lifecycleCountingProvider(starts, new AtomicInteger());

    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      CyclicBarrier barrier = new CyclicBarrier(threads);
      CountDownLatch done = new CountDownLatch(threads);
      for (int i = 0; i < threads; i++) {
        pool.submit(
            () -> {
              try {
                barrier.await();
                p.subscribePremium("NVDA  260516C00140000", t -> {});
              } catch (Exception ignored) {
                // drain the latch so the assertion reports rather than hanging on done.await()
              } finally {
                done.countDown();
              }
            });
      }
      assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
    } finally {
      pool.shutdownNow();
    }

    assertThat(starts.get()).isEqualTo(1);
  }

  private AlpacaMarketData lifecycleCountingProvider(AtomicInteger starts, AtomicInteger stops) {
    RestClient client =
        RestClient.builder().baseUrl(server.url("/").toString().replaceAll("/$", "")).build();
    AlpacaMarketDataProperties props =
        new AlpacaMarketDataProperties(
            server.url("/").toString().replaceAll("/$", ""),
            "wss://example.invalid/should-not-connect",
            "key-id-for-test",
            "key-secret-for-test",
            "",
            "",
            null);
    return new AlpacaMarketData(client, mapper, props, HttpClient.newHttpClient(), scheduler) {
      @Override
      void startPremiumPoll(String occSymbol) {
        starts.incrementAndGet();
      }

      @Override
      void stopPremiumPoll(String occSymbol) {
        stops.incrementAndGet();
      }
    };
  }

  // --- Phase 2 (watchlist-trigger): equity stock-feed ---

  private AlpacaMarketData equityProvider() {
    AlpacaMarketDataProperties props =
        new AlpacaMarketDataProperties(
            server.url("/").toString().replaceAll("/$", ""),
            "wss://example.invalid/should-not-connect",
            "key-id-for-test",
            "key-secret-for-test",
            "",
            "iex", // stock-feed=iex => effective stock URL set => gate OPEN
            null);
    RestClient client = RestClient.builder().baseUrl(props.dataBaseUrl()).build();
    // Subclass to skip the real WS connect (subscribeEquity's first-subscriber path would otherwise
    // attempt to dial the derived wss URL); the fan-out is exercised via dispatchStockWsMessage.
    return new AlpacaMarketData(client, mapper, props, HttpClient.newHttpClient(), scheduler) {
      @Override
      void sendStockSubscribe(String ticker) {
        // no-op: test drives dispatchStockWsMessage directly
      }
    };
  }

  @Test
  void subscribeEquity_tradeRecord_fansOutTickWithLastPrice() {
    AlpacaMarketData eq = equityProvider();
    CopyOnWriteArrayList<Tick> received = new CopyOnWriteArrayList<>();
    eq.subscribeEquity("NVDA", received::add);

    eq.dispatchStockWsMessage(
        "[{\"T\":\"t\",\"S\":\"NVDA\",\"p\":140.12,\"t\":\"2026-06-20T13:31:00Z\"}]");

    assertThat(received).hasSize(1);
    assertThat(received.get(0).occSymbol()).isEqualTo("NVDA");
    assertThat(received.get(0).premium()).isEqualByComparingTo("140.12");
  }

  @Test
  void subscribeEquity_haltedOrStaleTrade_isDropped() {
    AlpacaMarketData eq = equityProvider();
    CopyOnWriteArrayList<Tick> received = new CopyOnWriteArrayList<>();
    eq.subscribeEquity("NVDA", received::add);

    // condition "H" = price variation, "P" = prior reference price
    eq.dispatchStockWsMessage(
        "[{\"T\":\"t\",\"S\":\"NVDA\",\"p\":140.12,\"t\":\"2026-06-20T13:31:00Z\",\"c\":[\"H\"]}]");
    eq.dispatchStockWsMessage(
        "[{\"T\":\"t\",\"S\":\"NVDA\",\"p\":140.50,\"t\":\"2026-06-20T13:31:01Z\",\"c\":[\"P\"]}]");

    assertThat(received).isEmpty();
  }

  @Test
  void subscribeEquity_quoteOrStatusRecord_emitsNoTick() {
    AlpacaMarketData eq = equityProvider();
    CopyOnWriteArrayList<Tick> received = new CopyOnWriteArrayList<>();
    eq.subscribeEquity("NVDA", received::add);

    eq.dispatchStockWsMessage(
        "[{\"T\":\"q\",\"S\":\"NVDA\",\"bp\":140.0,\"ap\":140.2,\"t\":\"2026-06-20T13:31:00Z\"}]");
    eq.dispatchStockWsMessage("[{\"T\":\"status\",\"S\":\"NVDA\",\"sc\":\"H\"}]");

    assertThat(received).isEmpty();
  }

  private AlpacaMarketData equityProviderRecording(
      com.ohmytradeagent.marketdata.health.FeedHealth feedHealth,
      java.util.List<String> subscribed) {
    AlpacaMarketDataProperties props =
        new AlpacaMarketDataProperties(
            server.url("/").toString().replaceAll("/$", ""),
            "wss://example.invalid/should-not-connect",
            "key-id-for-test",
            "key-secret-for-test",
            "",
            "iex",
            null);
    RestClient client = RestClient.builder().baseUrl(props.dataBaseUrl()).build();
    return new AlpacaMarketData(
        client, mapper, props, HttpClient.newHttpClient(), scheduler, feedHealth) {
      @Override
      void sendStockSubscribe(String ticker) {
        subscribed.add(ticker); // record instead of dialing a real WS
      }
    };
  }

  @Test
  void stockAuthenticatedFrame_marksConnectedAndResubscribesAllTickers() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh =
        new com.ohmytradeagent.marketdata.health.FeedHealth(
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    CopyOnWriteArrayList<String> subscribed = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = equityProviderRecording(fh, subscribed);
    eq.subscribeEquity("NVDA", t -> {});
    eq.subscribeEquity("SPY", t -> {});
    subscribed.clear();
    assertThat(eq.stockAuthenticated).isFalse();
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.EQUITY)).isFalse();

    eq.dispatchStockWsMessage("[{\"T\":\"success\",\"msg\":\"authenticated\"}]");

    assertThat(eq.stockAuthenticated).isTrue();
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.EQUITY)).isTrue();
    assertThat(subscribed).containsExactlyInAnyOrder("NVDA", "SPY");
  }

  @Test
  void stockConnectedGreeting_doesNotAuthenticate() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh =
        new com.ohmytradeagent.marketdata.health.FeedHealth(
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    AlpacaMarketData eq = equityProviderRecording(fh, new CopyOnWriteArrayList<>());

    eq.dispatchStockWsMessage("[{\"T\":\"success\",\"msg\":\"connected\"}]");

    assertThat(eq.stockAuthenticated).isFalse();
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.EQUITY)).isFalse();
  }

  @Test
  void stockErrorFrame_doesNotAuthenticate() {
    com.ohmytradeagent.marketdata.health.FeedHealth fh =
        new com.ohmytradeagent.marketdata.health.FeedHealth(
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    AlpacaMarketData eq = equityProviderRecording(fh, new CopyOnWriteArrayList<>());

    eq.dispatchStockWsMessage("[{\"T\":\"error\",\"code\":402,\"msg\":\"auth failed\"}]");

    assertThat(eq.stockAuthenticated).isFalse();
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.EQUITY)).isFalse();
  }

  @Test
  void authAction_buildsMessageAuthFrameWithConfiguredCreds() throws Exception {
    AlpacaMarketData eq =
        equityProviderRecording(
            new com.ohmytradeagent.marketdata.health.FeedHealth(
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry()),
            new CopyOnWriteArrayList<>());

    com.fasterxml.jackson.databind.JsonNode auth = mapper.readTree(eq.authAction());

    assertThat(auth.get("action").asText()).isEqualTo("auth");
    assertThat(auth.get("key").asText()).isEqualTo("key-id-for-test");
    assertThat(auth.get("secret").asText()).isEqualTo("key-secret-for-test");
  }

  @Test
  void sendStockSubscribe_gatedUntilAuthenticated() {
    java.net.http.WebSocket fake = org.mockito.Mockito.mock(java.net.http.WebSocket.class);
    org.mockito.Mockito.when(
            fake.sendText(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyBoolean()))
        .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(fake));
    AlpacaMarketDataProperties props =
        new AlpacaMarketDataProperties(
            server.url("/").toString().replaceAll("/$", ""),
            "wss://example.invalid/should-not-connect",
            "key-id-for-test",
            "key-secret-for-test",
            "",
            "iex",
            null);
    RestClient client = RestClient.builder().baseUrl(props.dataBaseUrl()).build();
    AlpacaMarketData eq =
        new AlpacaMarketData(client, mapper, props, HttpClient.newHttpClient(), scheduler) {
          @Override
          java.net.http.WebSocket ensureStockWs() {
            return fake; // skip the real connect/auth; exercise the real sendStockSubscribe gate
          }
        };

    // Pre-auth: the real sendStockSubscribe must NOT send a subscribe frame.
    eq.sendStockSubscribe("NVDA");
    org.mockito.Mockito.verify(fake, org.mockito.Mockito.never())
        .sendText(
            org.mockito.ArgumentMatchers.contains("subscribe"),
            org.mockito.ArgumentMatchers.anyBoolean());

    // After the `authenticated` control frame, a subscribe IS sent.
    eq.dispatchStockWsMessage("[{\"T\":\"success\",\"msg\":\"authenticated\"}]");
    eq.sendStockSubscribe("NVDA");
    org.mockito.Mockito.verify(fake, org.mockito.Mockito.atLeastOnce())
        .sendText(
            org.mockito.ArgumentMatchers.contains("\"subscribe\""),
            org.mockito.ArgumentMatchers.eq(true));
  }

  @Test
  void effectiveStockDataWsUrl_allowsIexAndSip_caseInsensitive() {
    assertThat(propsWithFeed("iex").effectiveStockDataWsUrl())
        .contains("wss://stream.data.alpaca.markets/v2/iex");
    assertThat(propsWithFeed("SIP").effectiveStockDataWsUrl())
        .contains("wss://stream.data.alpaca.markets/v2/sip");
  }

  @Test
  void effectiveStockDataWsUrl_unknownFeed_failsFast() {
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> propsWithFeed("bogus").effectiveStockDataWsUrl())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("iex")
        .hasMessageContaining("sip");
  }

  @Test
  void effectiveStockDataWsUrl_blankFeed_staysGated() {
    assertThat(propsWithFeed("").effectiveStockDataWsUrl()).isEmpty();
  }

  // --- Phase 1 (F1): single-tick gross/phantom outlier guard on the equity trigger feed ---

  private JsonNode tradeRec(String price) throws Exception {
    return mapper.readTree(
        "{\"T\":\"t\",\"S\":\"NVDA\",\"p\":" + price + ",\"t\":\"2026-07-30T13:31:00Z\"}");
  }

  @Test
  void recordToEquityTick_rejectsGrossOutlierPrint() throws Exception {
    // INCIDENT REPRO: seed ~196, then a lone 201.00 (2.55% > 2%) is a gross/phantom print.
    assertThat(provider.recordToEquityTick(tradeRec("196.00"))).isNotNull();
    assertThat(provider.recordToEquityTick(tradeRec("201.00"))).isNull();

    // The phantom reverted: a following ~196 print is in-band vs the UNCHANGED reference (196),
    // so it is accepted — proving the outlier never advanced lastAccepted.
    Tick revert = provider.recordToEquityTick(tradeRec("196.10"));
    assertThat(revert).isNotNull();
    assertThat(revert.premium()).isEqualByComparingTo("196.10");
  }

  @Test
  void recordToEquityTick_acceptsInBandMove() throws Exception {
    assertThat(provider.recordToEquityTick(tradeRec("196.00"))).isNotNull();

    Tick moved = provider.recordToEquityTick(tradeRec("199.00")); // 1.53% < 2%
    assertThat(moved).isNotNull();
    assertThat(moved.premium()).isEqualByComparingTo("199.00");

    // Reference advanced to 199: 200.50 is >2% vs the original 196 but in-band vs 199 -> accepted.
    Tick next = provider.recordToEquityTick(tradeRec("200.50"));
    assertThat(next).isNotNull();
    assertThat(next.premium()).isEqualByComparingTo("200.50");
  }

  @Test
  void recordToEquityTick_firstPrintSeedsReference() throws Exception {
    Tick first = provider.recordToEquityTick(tradeRec("196.00"));
    assertThat(first).isNotNull();
    assertThat(first.premium()).isEqualByComparingTo("196.00");

    // Seeded: a subsequent in-band print is accepted against the seeded reference.
    assertThat(provider.recordToEquityTick(tradeRec("196.50"))).isNotNull();
  }

  @Test
  void recordToEquityTick_rejectsNonPositivePrice() throws Exception {
    // A non-positive equity print is aberrant: dropped and NEVER seeded as the reference (seeding 0
    // would make deviation() divide-by-zero and silently blind the ticker's feed).
    assertThat(provider.recordToEquityTick(tradeRec("0.00"))).isNull();
    assertThat(provider.recordToEquityTick(tradeRec("-5.00"))).isNull();

    // The bad prints never became the reference: the first positive print still seeds and is
    // accepted, and subsequent in-band prints keep flowing (no divide-by-zero, feed not poisoned).
    Tick seed = provider.recordToEquityTick(tradeRec("196.00"));
    assertThat(seed).isNotNull();
    assertThat(seed.premium()).isEqualByComparingTo("196.00");
    assertThat(provider.recordToEquityTick(tradeRec("196.50"))).isNotNull();
  }

  @Test
  void recordToEquityTick_corroboratedGapAccepted() throws Exception {
    assertThat(provider.recordToEquityTick(tradeRec("196.00"))).isNotNull();
    // 201 is >2% vs 196 -> dropped and held as the pending candidate.
    assertThat(provider.recordToEquityTick(tradeRec("201.00"))).isNull();

    // 202 corroborates the pending 201 (within 2% of it) -> accepted, reference advances to 202.
    Tick corroborated = provider.recordToEquityTick(tradeRec("202.00"));
    assertThat(corroborated).isNotNull();
    assertThat(corroborated.premium()).isEqualByComparingTo("202.00");

    // No deadlock: a print in-band vs the advanced reference (202) is accepted.
    Tick next = provider.recordToEquityTick(tradeRec("203.00"));
    assertThat(next).isNotNull();
    assertThat(next.premium()).isEqualByComparingTo("203.00");
  }

  @Test
  void recordToEquityTick_rejectionEmitsObservabilityLog() throws Exception {
    ch.qos.logback.classic.Logger logbackLogger =
        (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AlpacaMarketData.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logbackLogger.addAppender(appender);
    try {
      provider.recordToEquityTick(tradeRec("196.00"));
      provider.recordToEquityTick(tradeRec("201.00")); // rejected outlier
    } finally {
      logbackLogger.detachAppender(appender);
    }

    assertThat(appender.list)
        .anySatisfy(
            e -> {
              String msg = e.getFormattedMessage();
              assertThat(msg).contains("AUDIT stock-tick-outlier-rejected");
              assertThat(msg).contains("ticker=NVDA");
              assertThat(msg).contains("last=201");
              assertThat(msg).contains("ref=196");
              assertThat(msg).contains("devPct=");
            });
  }

  @Test
  void dispatchStockWsMessage_outlierNotFannedOut() {
    AlpacaMarketData eq = equityProvider();
    CopyOnWriteArrayList<Tick> received = new CopyOnWriteArrayList<>();
    eq.subscribeEquity("NVDA", received::add);

    eq.dispatchStockWsMessage(
        "[{\"T\":\"t\",\"S\":\"NVDA\",\"p\":196.00,\"t\":\"2026-07-30T13:31:00Z\"}]");
    // A lone >2% jump (phantom) must reach no subscriber.
    eq.dispatchStockWsMessage(
        "[{\"T\":\"t\",\"S\":\"NVDA\",\"p\":201.00,\"t\":\"2026-07-30T13:31:01Z\"}]");

    assertThat(received).hasSize(1);
    assertThat(received.get(0).premium()).isEqualByComparingTo("196.00");
  }

  // --- PLAN-2026-12-21 P1: only trades that can set the last sale price reach the triggers ---

  /** A trade record with condition list {@code conditions} (a JSON array), or none when null. */
  private JsonNode tradeRec(String ticker, String price, String conditions) throws Exception {
    return mapper.readTree(
        "{\"T\":\"t\",\"S\":\""
            + ticker
            + "\",\"p\":"
            + price
            + ",\"t\":\"2026-12-21T18:20:32Z\""
            + (conditions == null ? "" : ",\"c\":" + conditions)
            + "}");
  }

  @Test
  void recordToEquityTick_dropsTheQualifiedContingentPrintThatFiredSpy_2026_12_21()
      throws Exception {
    // INCIDENT REPRO: SPY traded 730.37. This print sat 0.48% below it, inside the 2% outlier
    // band, and fired the "put below 728" leg. The record as it came off the stream:
    assertThat(provider.recordToEquityTick(tradeRec("SPY", "730.37", "[\" \"]"))).isNotNull();
    JsonNode print =
        mapper.readTree(
            "{\"T\":\"t\",\"S\":\"SPY\",\"p\":726.8977,\"s\":127084,\"x\":\"D\","
                + "\"c\":[\" \",\"7\",\"V\"],\"t\":\"2026-12-21T18:20:32.223324878Z\"}");
    assertThat(provider.recordToEquityTick(print)).isNull();
  }

  @Test
  void recordToEquityTick_dropsTheQqqDerivativelyPricedPrintsOfThatMorning() throws Exception {
    // QQQ traded about 675.15 while its stream carried these two.
    assertThat(provider.recordToEquityTick(tradeRec("QQQ", "675.15", "[\"@\"]"))).isNotNull();
    assertThat(provider.recordToEquityTick(tradeRec("QQQ", "676.3347", "[\"@\",\"4\",\"I\"]")))
        .isNull();
    assertThat(provider.recordToEquityTick(tradeRec("QQQ", "675.497", "[\"@\",\"4\",\"W\"]")))
        .isNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "B", "C", "G", "H", "I", "M", "N", "P", "Q", "R", "T", "U", "V", "W", "Z", "4", "7"
      })
  void recordToEquityTick_dropsEachCodeThatCannotSetTheLastSale(String code) throws Exception {
    assertThat(provider.recordToEquityTick(tradeRec("NVDA", "140.12", "[\"" + code + "\"]")))
        .isNull();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        " ", "@", "A", "D", "E", "F", "K", "L", "O", "S", "X", "Y", "1", "5", "6", "8", "9"
      })
  void recordToEquityTick_passesEveryOtherCode(String code) throws Exception {
    Tick tick = provider.recordToEquityTick(tradeRec("NVDA", "140.12", "[\"" + code + "\"]"));
    assertThat(tick).isNotNull();
    assertThat(tick.premium()).isEqualByComparingTo("140.12");
  }

  @Test
  void recordToEquityTick_oneIneligibleCodeDropsAnOtherwiseRegularPrint() throws Exception {
    assertThat(provider.recordToEquityTick(tradeRec("NVDA", "140.12", "[\"@\",\"F\"]")))
        .isNotNull();
    assertThat(provider.recordToEquityTick(tradeRec("NVDA", "140.13", "[\"@\",\"F\",\"I\"]")))
        .isNull();
  }

  @Test
  void recordToEquityTick_passesAPrintWithNoConditionList() throws Exception {
    assertThat(provider.recordToEquityTick(tradeRec("NVDA", "140.12", null))).isNotNull();
  }

  @Test
  void recordToEquityTick_droppedPrintNeverReachesTheOutlierGuard() throws Exception {
    assertThat(provider.recordToEquityTick(tradeRec("NVDA", "196.00", "[\"@\"]"))).isNotNull();
    // Had this print reached the guard it would be held as the pending candidate, and the next
    // out-of-band print would then be accepted as its corroboration.
    assertThat(provider.recordToEquityTick(tradeRec("NVDA", "201.00", "[\"4\"]"))).isNull();
    assertThat(provider.recordToEquityTick(tradeRec("NVDA", "201.50", "[\"@\"]"))).isNull();
  }

  private static AlpacaMarketDataProperties propsWithFeed(String feed) {
    return new AlpacaMarketDataProperties(
        "https://data.alpaca.markets",
        "wss://example.invalid/should-not-connect",
        "key-id-for-test",
        "key-secret-for-test",
        "",
        feed,
        null);
  }

  @Test
  void subscribeEquity_failsClosed_whenStockFeedUnconfigured() {
    // Both stock-data-ws-url and stock-feed blank => gate CLOSED: must throw, never connect.
    AlpacaMarketDataProperties props =
        new AlpacaMarketDataProperties(
            server.url("/").toString().replaceAll("/$", ""),
            "wss://example.invalid/should-not-connect",
            "key-id-for-test",
            "key-secret-for-test",
            "",
            "",
            null);
    RestClient client = RestClient.builder().baseUrl(props.dataBaseUrl()).build();
    AlpacaMarketData gated =
        new AlpacaMarketData(client, mapper, props, HttpClient.newHttpClient(), scheduler);

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> gated.subscribeEquity("NVDA", t -> {}))
        .isInstanceOf(StockFeedGatedException.class)
        .hasMessageContaining("gated");
  }

  /**
   * Fragmented WS delivery: {@code onText} may arrive in pieces (last=false ... last=true). The
   * listener accumulation must reassemble one message's fragments and reset before the next, so a
   * subsequent complete message never sees the prior message's buffer. Drives {@link
   * AlpacaMarketData#accumulateFrame} (the shared listener accumulator) directly.
   */
  @Test
  void accumulateFrame_reassemblesFragments_andResetsBetweenMessages() {
    StringBuilder buf = new StringBuilder();

    // Message 1 split across three onText calls; only the final (last=true) yields a frame.
    assertThat(AlpacaMarketData.accumulateFrame(buf, "[{\"T\":\"t\",", false)).isNull();
    assertThat(AlpacaMarketData.accumulateFrame(buf, "\"S\":\"NVDA\",", false)).isNull();
    String frame1 =
        AlpacaMarketData.accumulateFrame(
            buf, "\"p\":140.12,\"t\":\"2026-06-20T13:31:00Z\"}]", true);
    assertThat(frame1)
        .isEqualTo("[{\"T\":\"t\",\"S\":\"NVDA\",\"p\":140.12,\"t\":\"2026-06-20T13:31:00Z\"}]");

    // Message 2 (single complete frame) must NOT carry any residue of message 1.
    String frame2 =
        AlpacaMarketData.accumulateFrame(
            buf, "[{\"T\":\"t\",\"S\":\"AAPL\",\"p\":3.21,\"t\":\"2026-06-20T13:31:01Z\"}]", true);
    assertThat(frame2)
        .isEqualTo("[{\"T\":\"t\",\"S\":\"AAPL\",\"p\":3.21,\"t\":\"2026-06-20T13:31:01Z\"}]");
    assertThat(buf.length()).isZero();
  }

  // --- #717 premium-feed liveness: a poll that emits nothing still proves the feed is alive ---

  @Test
  void premiumFeedStatus_onEmit_countsThePollAndStampsBothClocks() {
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);

    assertThat(rx).hasSize(1);
    PremiumFeedStatus st = p.premiumFeedStatus().get(OCC);
    assertThat(st).isNotNull();
    assertThat(st.occSymbol()).isEqualTo(OCC);
    assertThat(st.subscribers()).isEqualTo(1);
    assertThat(st.pollOkCount()).isEqualTo(1L);
    assertThat(st.lastPollOkAt()).isNotNull();
    assertThat(st.lastEmitAt()).isNotNull();
    assertThat(st.consecutiveFailures()).isZero();
  }

  /**
   * The discriminating case, and the whole reason the badge reads the POLL stamp: a resampled quote
   * is rejected by the guard so NO tick is emitted, but the snapshot succeeded — the feed is alive.
   * Asserted on counters, not clock deltas, so it cannot reproduce the #771 clock-boundary flake.
   */
  @Test
  void premiumFeedStatus_guardRejectedQuote_advancesPollButNotEmit() {
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    Instant emitStamp = p.premiumFeedStatus().get(OCC).lastEmitAt();

    // SAME quote timestamp -> one observation resampled, not two. Rejected, no fan-out.
    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);

    assertThat(rx).hasSize(1);
    PremiumFeedStatus st = p.premiumFeedStatus().get(OCC);
    assertThat(st.pollOkCount()).isEqualTo(2L);
    assertThat(st.lastEmitAt()).isEqualTo(emitStamp);
    assertThat(st.consecutiveFailures()).isZero();
  }

  @Test
  void premiumFeedStatus_failedSnapshot_doesNotCountAsAGoodPoll() {
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    server.enqueue(new MockResponse().setResponseCode(200).setBody("{\"snapshots\":{}}"));
    p.pollOnce(OCC);

    PremiumFeedStatus st = p.premiumFeedStatus().get(OCC);
    assertThat(st.pollOkCount()).isEqualTo(1L);
    assertThat(st.consecutiveFailures()).isEqualTo(1);
  }

  @Test
  void premiumFeedStatus_afterLastUnsubscribe_dropsTheContract() {
    AlpacaMarketData p = premiumProvider(newFeedHealth());
    CopyOnWriteArrayList<Tick> rx = new CopyOnWriteArrayList<>();
    Subscription sub = p.subscribePremium(OCC, rx::add);

    server.enqueue(optionSnapshotAt("1.20", "1.30", T1));
    p.pollOnce(OCC);
    assertThat(p.premiumFeedStatus()).containsKey(OCC);

    sub.close();

    assertThat(p.premiumFeedStatus()).doesNotContainKey(OCC);
  }

  // --- gated condor (PLAN-2026-10-05 Phase 2): historical bars + 0DTE chain quotes ---

  @Test
  void stockBars1Min_followsPagination_andExcludesTheEndMinute() throws Exception {
    server.enqueue(
        json(
            "{\"bars\":[{\"t\":\"2026-10-02T13:30:00Z\",\"o\":1,\"c\":600.10},"
                + "{\"t\":\"2026-10-02T13:31:00Z\",\"o\":1,\"c\":600.20}],"
                + "\"next_page_token\":\"tok1\"}"));
    server.enqueue(
        json(
            "{\"bars\":[{\"t\":\"2026-10-02T13:32:00Z\",\"o\":1,\"c\":600.30}],"
                + "\"next_page_token\":null}"));

    java.util.List<com.ohmytradeagent.marketdata.provider.Bar> bars =
        provider.stockBars1Min(
            "SPY", Instant.parse("2026-10-02T13:30:00Z"), Instant.parse("2026-10-02T13:32:00Z"));

    // Alpaca's end is inclusive; the port's is exclusive.
    assertThat(bars)
        .extracting(com.ohmytradeagent.marketdata.provider.Bar::close)
        .containsExactly(600.10, 600.20);
    RecordedRequest first = server.takeRequest();
    assertThat(first.getPath())
        .startsWith("/v2/stocks/SPY/bars?")
        .contains("timeframe=1Min")
        .contains("feed=sip")
        .contains("start=2026-10-02T13:30:00Z")
        .doesNotContain("page_token");
    assertThat(server.takeRequest().getPath()).contains("page_token=tok1");
  }

  @Test
  void optionBars1Min_requestsCompactSymbols_keysByCallerForm() throws Exception {
    server.enqueue(
        json(
            "{\"bars\":{\"XSP261002C00600000\":[{\"t\":\"2026-10-02T17:59:00Z\",\"c\":1.25}]},"
                + "\"next_page_token\":null}"));

    java.util.Map<String, java.util.List<com.ohmytradeagent.marketdata.provider.Bar>> bars =
        provider.optionBars1Min(
            java.util.List.of("XSP   261002C00600000", "XSP   261002P00600000"),
            Instant.parse("2026-10-02T13:30:00Z"),
            Instant.parse("2026-10-02T18:00:00Z"));

    assertThat(bars).containsOnlyKeys("XSP   261002C00600000");
    assertThat(bars.get("XSP   261002C00600000").get(0).close()).isEqualTo(1.25);
    String path = server.takeRequest().getPath();
    assertThat(path)
        .startsWith("/v1beta1/options/bars?")
        .contains("XSP261002C00600000")
        .contains("XSP261002P00600000")
        .doesNotContain("%20");
  }

  @Test
  void optionChainQuotes_keepsTwoSidedQuotes_forTheExpiration() throws Exception {
    server.enqueue(
        json(
            "{\"snapshots\":{"
                + "\"XSP261005C00600000\":{\"latestQuote\":{\"bp\":1.00,\"ap\":1.10}},"
                + "\"XSP261005C00620000\":{\"latestQuote\":{\"bp\":0,\"ap\":0}},"
                + "\"XSP261005P00600000\":{}},\"next_page_token\":null}"));

    java.util.Map<String, Quote> chain =
        provider.optionChainQuotes("XSP", java.time.LocalDate.of(2026, 10, 5));

    assertThat(chain).containsOnlyKeys("XSP261005C00600000");
    assertThat(chain.get("XSP261005C00600000").mid()).isEqualByComparingTo("1.05");
    assertThat(server.takeRequest().getPath())
        .startsWith("/v1beta1/options/snapshots/XSP?")
        .contains("expiration_date=2026-10-05");
  }

  @Test
  void optionChainQuotes_5xx_returnsEmpty() {
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"message\":\"down\"}"));
    assertThat(provider.optionChainQuotes("XSP", java.time.LocalDate.of(2026, 10, 5))).isEmpty();
  }

  // --- /live chain picker: optionChain + optionExpirations ---

  @Test
  void optionChain_parsesEveryContract_strikeAscending_withNullsForMissingFields()
      throws Exception {
    server.enqueue(
        json(
            "{\"snapshots\":{"
                + "\"NVDA261016C00190000\":{\"latestQuote\":{\"bp\":0,\"ap\":0}},"
                + "\"NVDA261016C00182500\":{\"latestQuote\":{\"bp\":3.10,\"ap\":3.20},"
                + "\"dailyBar\":{\"v\":4210},\"impliedVolatility\":0.41,"
                + "\"greeks\":{\"delta\":0.52}}},\"next_page_token\":null}"));

    java.util.List<ChainContract> chain =
        provider.optionChain("NVDA", java.time.LocalDate.of(2026, 10, 16), 'C').orElseThrow();

    assertThat(chain)
        .extracting(ChainContract::occ)
        .containsExactly("NVDA261016C00182500", "NVDA261016C00190000");
    ChainContract atm = chain.get(0);
    assertThat(atm.strike()).isEqualByComparingTo("182.5");
    assertThat(atm.mid()).isEqualByComparingTo("3.15");
    assertThat(atm.impliedVolatility()).isEqualByComparingTo("0.41");
    assertThat(atm.delta()).isEqualByComparingTo("0.52");
    assertThat(atm.volume()).isEqualTo(4210L);
    // A 0.00 ask is "no offer": no ask, no mid — never a free contract.
    ChainContract wing = chain.get(1);
    assertThat(wing.ask()).isNull();
    assertThat(wing.mid()).isNull();
    assertThat(wing.volume()).isNull();
    assertThat(server.takeRequest().getPath())
        .startsWith("/v1beta1/options/snapshots/NVDA?")
        .contains("expiration_date=2026-10-16")
        .contains("type=call");
  }

  @Test
  void optionChain_put_requestsPuts() throws Exception {
    server.enqueue(json("{\"snapshots\":{},\"next_page_token\":null}"));
    provider.optionChain("NVDA", java.time.LocalDate.of(2026, 10, 16), 'P');
    assertThat(server.takeRequest().getPath()).contains("type=put");
  }

  @Test
  void optionChain_5xx_isUnavailable_notAnEmptyChain() {
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"message\":\"down\"}"));
    assertThat(provider.optionChain("NVDA", java.time.LocalDate.of(2026, 10, 16), 'C')).isEmpty();
  }

  @Test
  void optionChain_noContractsListed_isAnEmptyChain_notUnavailable() {
    server.enqueue(json("{\"snapshots\":{},\"next_page_token\":null}"));
    assertThat(provider.optionChain("NVDA", java.time.LocalDate.of(2026, 10, 16), 'C'))
        .hasValue(java.util.List.of());
  }

  @Test
  void optionChain_laterPageFails_isUnavailable_notATruncatedLadder() {
    server.enqueue(json("{\"snapshots\":{\"NVDA261016C00180000\":{}},\"next_page_token\":\"p2\"}"));
    server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"message\":\"rate\"}"));
    assertThat(provider.optionChain("NVDA", java.time.LocalDate.of(2026, 10, 16), 'C')).isEmpty();
  }

  @Test
  void optionExpirations_readsDistinctSortedDates_fromANearTheMoneyProbe() throws Exception {
    server.enqueue(json("{\"latestTrade\":{\"p\":200.00}}"));
    server.enqueue(
        json(
            "{\"snapshots\":{"
                + "\"NVDA261023C00200000\":{},\"NVDA261016C00195000\":{},"
                + "\"NVDA261016C00200000\":{}},\"next_page_token\":null}"));

    com.ohmytradeagent.marketdata.provider.OptionExpirations read =
        provider.optionExpirations("NVDA").orElseThrow();
    assertThat(read.spot()).isEqualByComparingTo("200.00");
    assertThat(read.expirations())
        .containsExactly(
            java.time.LocalDate.of(2026, 10, 16), java.time.LocalDate.of(2026, 10, 23));
    server.takeRequest(); // the spot read
    assertThat(server.takeRequest().getPath())
        .startsWith("/v1beta1/options/snapshots/NVDA?")
        .contains("type=call")
        .contains("strike_price_gte=180.00")
        .contains("strike_price_lte=220.00")
        .contains("expiration_date_gte=");
  }

  @Test
  void optionExpirations_probeFails_isUnavailable() {
    server.enqueue(json("{\"latestTrade\":{\"p\":200.00}}"));
    server.enqueue(new MockResponse().setResponseCode(403).setBody("{\"message\":\"auth\"}"));
    assertThat(provider.optionExpirations("NVDA")).isEmpty();
  }

  @Test
  void optionExpirations_stopsAtThePageCap_andKeepsWhatItRead() {
    server.enqueue(json("{\"latestTrade\":{\"p\":200.00}}"));
    for (int page = 1; page <= 6; page++) {
      server.enqueue(
          json(
              "{\"snapshots\":{\"NVDA2610"
                  + (10 + page)
                  + "C00200000\":{}},\"next_page_token\":\"p"
                  + (page + 1)
                  + "\"}"));
    }

    assertThat(provider.optionExpirations("NVDA").orElseThrow().expirations()).hasSize(5);
    assertThat(server.getRequestCount()).isEqualTo(1 + 5);
  }

  @Test
  void optionExpirations_noSpot_isUnavailable_withoutProbingTheChain() {
    server.enqueue(new MockResponse().setResponseCode(404).setBody("{}"));
    assertThat(provider.optionExpirations("NOPE")).isEmpty();
    assertThat(server.getRequestCount()).isEqualTo(1);
  }

  // --- /live chain picker: equityBars1Min ---

  @Test
  void equityBars1Min_parsesHighLowClose_andDropsTheInclusiveEndBar() throws Exception {
    server.enqueue(
        json(
            "{\"bars\":["
                + "{\"t\":\"2026-10-15T14:41:00Z\",\"o\":1,\"h\":180.90,\"l\":180.50,\"c\":180.80},"
                + "{\"t\":\"2026-10-15T14:42:00Z\",\"o\":1,\"h\":181.20,\"l\":180.70,\"c\":181.06}"
                + "],\"next_page_token\":null}"));

    java.util.List<com.ohmytradeagent.marketdata.provider.EquityBar> bars =
        provider
            .equityBars1Min(
                "NVDA",
                Instant.parse("2026-10-15T13:30:00Z"),
                Instant.parse("2026-10-15T14:42:00Z"))
            .orElseThrow();

    assertThat(bars).hasSize(1);
    assertThat(bars.get(0).high()).isEqualByComparingTo("180.90");
    assertThat(bars.get(0).low()).isEqualByComparingTo("180.50");
    assertThat(server.takeRequest().getPath())
        .startsWith("/v2/stocks/NVDA/bars?")
        .contains("timeframe=1Min")
        .contains("feed=sip");
  }

  @Test
  void equityBars1Min_laterPageFails_isUnavailable() {
    server.enqueue(
        json(
            "{\"bars\":[{\"t\":\"2026-10-15T13:30:00Z\",\"h\":1,\"l\":1,\"c\":1}],"
                + "\"next_page_token\":\"p2\"}"));
    server.enqueue(new MockResponse().setResponseCode(429).setBody("{\"message\":\"rate\"}"));

    assertThat(
            provider.equityBars1Min(
                "NVDA",
                Instant.parse("2026-10-15T13:30:00Z"),
                Instant.parse("2026-10-15T20:00:00Z")))
        .isEmpty();
  }

  @Test
  void equityBars1Min_noBarsYet_isAnEmptyList_notUnavailable() {
    server.enqueue(json("{\"bars\":null,\"next_page_token\":null}"));

    assertThat(
            provider.equityBars1Min(
                "NVDA",
                Instant.parse("2026-10-15T13:30:00Z"),
                Instant.parse("2026-10-15T13:31:00Z")))
        .hasValue(java.util.List.of());
  }

  private static MockResponse json(String body) {
    return new MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "application/json")
        .setBody(body);
  }

  // --- Stock socket silence watchdog (2026-10-20: socket silent 4h in RTH, nothing reconnected)
  // ---

  // A Tuesday at 14:35 ET (in RTH) and the same day at 17:00 ET (after the close).
  private static final java.time.ZonedDateTime RTH =
      java.time.ZonedDateTime.of(
          2026, 10, 20, 14, 35, 0, 0, com.ohmytradeagent.marketdata.MarketHours.ET);
  private static final java.time.ZonedDateTime AFTER_CLOSE = RTH.withHour(17);

  private static java.net.http.WebSocket fakeSocket() {
    java.net.http.WebSocket ws = org.mockito.Mockito.mock(java.net.http.WebSocket.class);
    org.mockito.Mockito.when(
            ws.sendText(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyBoolean()))
        .thenReturn(java.util.concurrent.CompletableFuture.completedFuture(ws));
    return ws;
  }

  /** A provider whose stock connects hand out {@code sockets} in order instead of dialing. */
  private AlpacaMarketData silenceProvider(
      com.ohmytradeagent.marketdata.health.FeedHealth fh,
      java.util.List<java.net.http.WebSocket> connects,
      java.net.http.WebSocket... sockets) {
    AlpacaMarketDataProperties props = propsWithFeed("iex");
    RestClient client = RestClient.builder().baseUrl(props.dataBaseUrl()).build();
    java.util.Iterator<java.net.http.WebSocket> next = java.util.List.of(sockets).iterator();
    return new AlpacaMarketData(client, mapper, props, HttpClient.newHttpClient(), scheduler, fh) {
      @Override
      java.net.http.WebSocket connectStockBlocking() {
        java.net.http.WebSocket ws = next.next();
        connects.add(ws);
        return ws;
      }
    };
  }

  private static com.ohmytradeagent.marketdata.health.FeedHealth feedHealth() {
    return new com.ohmytradeagent.marketdata.health.FeedHealth(
        new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
  }

  private static long silentFor(java.time.Duration d) {
    return System.currentTimeMillis() + d.toMillis();
  }

  @Test
  void silentStockSocket_inRth_withSubscribers_isReplacedAndResubscribed() {
    java.net.http.WebSocket dead = fakeSocket();
    java.net.http.WebSocket fresh = fakeSocket();
    var fh = feedHealth();
    java.util.List<java.net.http.WebSocket> connects = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = silenceProvider(fh, connects, dead, fresh);
    eq.subscribeEquity("SPY", t -> {});
    eq.dispatchStockWsMessage("[{\"T\":\"success\",\"msg\":\"authenticated\"}]");

    eq.checkStockSilence(silentFor(AlpacaMarketData.STOCK_SILENCE_RECONNECT.plusSeconds(1)), RTH);

    org.mockito.Mockito.verify(dead).abort();
    assertThat(connects).containsExactly(dead, fresh);
    assertThat(fh.connected(com.ohmytradeagent.marketdata.health.FeedHealth.Feed.EQUITY)).isFalse();
    // The new socket authenticates, then every registered ticker is subscribed on it.
    org.mockito.Mockito.verify(fresh)
        .sendText(
            org.mockito.ArgumentMatchers.contains("\"auth\""),
            org.mockito.ArgumentMatchers.eq(true));
    eq.dispatchStockWsMessage("[{\"T\":\"success\",\"msg\":\"authenticated\"}]");
    org.mockito.Mockito.verify(fresh)
        .sendText(
            org.mockito.ArgumentMatchers.argThat(
                (String m) -> m.contains("\"subscribe\"") && m.contains("SPY")),
            org.mockito.ArgumentMatchers.eq(true));
  }

  @Test
  void stockSocket_notReplaced_withinWindow_outsideRth_orWithoutSubscribers() {
    java.net.http.WebSocket ws = fakeSocket();
    java.util.List<java.net.http.WebSocket> connects = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = silenceProvider(feedHealth(), connects, ws);
    Subscription sub = eq.subscribeEquity("SPY", t -> {});
    long pastWindow = silentFor(AlpacaMarketData.STOCK_SILENCE_RECONNECT.plusSeconds(1));

    eq.checkStockSilence(silentFor(AlpacaMarketData.STOCK_SILENCE_RECONNECT.minusSeconds(5)), RTH);
    eq.checkStockSilence(pastWindow, AFTER_CLOSE);
    sub.close();
    eq.checkStockSilence(pastWindow, RTH);

    org.mockito.Mockito.verify(ws, org.mockito.Mockito.never()).abort();
    assertThat(connects).containsExactly(ws);
  }

  @Test
  void stockFrame_restartsTheSilenceWindow() throws Exception {
    java.net.http.WebSocket ws = fakeSocket();
    java.util.List<java.net.http.WebSocket> connects = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = silenceProvider(feedHealth(), connects, ws);
    eq.subscribeEquity("SPY", t -> {});
    Thread.sleep(20);
    long checkAt =
        System.currentTimeMillis() + AlpacaMarketData.STOCK_SILENCE_RECONNECT.toMillis() - 1;

    // Without the frame, checkAt is past the window measured from the connect, 20ms earlier.
    eq.dispatchStockWsMessage(
        "[{\"T\":\"t\",\"S\":\"SPY\",\"p\":771.00,\"t\":\"2026-10-20T18:35:00Z\"}]");
    eq.checkStockSilence(checkAt, RTH);

    org.mockito.Mockito.verify(ws, org.mockito.Mockito.never()).abort();
    assertThat(connects).containsExactly(ws);
  }

  // 2026-12-31: the previous day's socket was dead at the open, and the 60s rule cost 74s of
  // prices.
  @Test
  void unansweredSubscribe_replacesTheSocket_longBeforeTheSilenceWindow() {
    java.net.http.WebSocket dead = fakeSocket();
    java.net.http.WebSocket fresh = fakeSocket();
    java.util.List<java.net.http.WebSocket> connects = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = silenceProvider(feedHealth(), connects, dead, fresh);
    eq.subscribeEquity("SPY", t -> {});
    eq.dispatchStockWsMessage("[{\"T\":\"success\",\"msg\":\"authenticated\"}]");

    eq.checkStockSilence(
        silentFor(AlpacaMarketData.STOCK_SUBSCRIBE_REPLY_TIMEOUT.minusSeconds(1)), RTH);
    assertThat(connects).containsExactly(dead);
    eq.checkStockSilence(
        silentFor(AlpacaMarketData.STOCK_SUBSCRIBE_REPLY_TIMEOUT.plusSeconds(1)), RTH);

    org.mockito.Mockito.verify(dead).abort();
    assertThat(connects).containsExactly(dead, fresh);
  }

  @Test
  void answeredSubscribe_onAQuietTicker_keepsTheSocket() {
    java.net.http.WebSocket ws = fakeSocket();
    java.util.List<java.net.http.WebSocket> connects = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = silenceProvider(feedHealth(), connects, ws);
    eq.subscribeEquity("SPY", t -> {});
    eq.dispatchStockWsMessage("[{\"T\":\"success\",\"msg\":\"authenticated\"}]");
    eq.dispatchStockWsMessage("[{\"T\":\"subscription\",\"trades\":[\"SPY\"]}]");

    eq.checkStockSilence(silentFor(AlpacaMarketData.STOCK_SILENCE_RECONNECT.minusSeconds(5)), RTH);

    org.mockito.Mockito.verify(ws, org.mockito.Mockito.never()).abort();
    assertThat(connects).containsExactly(ws);
  }

  @Test
  void previousSessionsSocket_isReplacedOnce_justBeforeTheOpen() {
    java.net.http.WebSocket old = fakeSocket();
    java.net.http.WebSocket fresh = fakeSocket();
    java.util.List<java.net.http.WebSocket> connects = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = silenceProvider(feedHealth(), connects, old, fresh);
    eq.subscribeEquity("SPY", t -> {});
    long nextMorning = silentFor(java.time.Duration.ofHours(17));
    java.time.ZonedDateTime justBefore = RTH.withHour(9).withMinute(28);

    eq.refreshStockWsBeforeOpen(nextMorning, justBefore.minusMinutes(1));
    eq.refreshStockWsBeforeOpen(nextMorning, justBefore.withMinute(30));
    eq.refreshStockWsBeforeOpen(nextMorning, justBefore.plusDays(4)); // Saturday
    assertThat(connects).containsExactly(old);

    eq.refreshStockWsBeforeOpen(nextMorning, justBefore);
    // The next check, seconds later: the new socket is fresh, so it stays.
    eq.refreshStockWsBeforeOpen(silentFor(java.time.Duration.ofSeconds(5)), justBefore);

    org.mockito.Mockito.verify(old).abort();
    org.mockito.Mockito.verify(fresh, org.mockito.Mockito.never()).abort();
    assertThat(connects).containsExactly(old, fresh);
  }

  @Test
  void beforeTheOpen_withNoSocket_nothingIsOpened() {
    java.util.List<java.net.http.WebSocket> connects = new CopyOnWriteArrayList<>();
    AlpacaMarketData eq = silenceProvider(feedHealth(), connects, fakeSocket());

    eq.refreshStockWsBeforeOpen(
        silentFor(java.time.Duration.ofHours(17)), RTH.withHour(9).withMinute(28));

    assertThat(connects).isEmpty();
  }
}
