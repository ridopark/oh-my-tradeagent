package com.ohmytradeagent.marketdata.activities;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.activities.BounceMarketActivity.ContractPick;
import com.ohmytradeagent.contract.activities.BounceMarketActivity.DailyClose;
import com.ohmytradeagent.contract.activities.BounceMarketActivity.UnderlyingSnapshot;
import com.ohmytradeagent.contract.activities.BounceMarketActivity.VixClose;
import com.ohmytradeagent.marketdata.provider.MarketDataProvider;
import com.ohmytradeagent.marketdata.provider.Quote;
import com.ohmytradeagent.marketdata.provider.Tick;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link BounceMarketActivityImpl}. The MarketDataProvider and HttpClient are
 * injected; no internal collaborators are mocked (plan step 2 failure checklist).
 */
class BounceMarketActivityImplTest {

  private static final Instant NOW = Instant.parse("2026-12-23T20:55:00Z");
  private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

  private MarketDataProvider provider;
  private MockWebServer vixServer;
  private BounceMarketActivityImpl activity;

  @BeforeEach
  void setUp() throws IOException {
    provider = mock(MarketDataProvider.class);
    vixServer = new MockWebServer();
    vixServer.start();
    HttpClient httpClient = HttpClient.newHttpClient();
    String vixUrl = vixServer.url("/VIX_History.csv").toString();
    activity = new BounceMarketActivityImpl(provider, httpClient, CLOCK, vixUrl);
  }

  @AfterEach
  void tearDown() throws IOException {
    vixServer.shutdown();
  }

  // --- underlying ---

  @Test
  void underlying_noTrade_returnsNoPrice() {
    when(provider.snapshotEquityTrade("SPY")).thenReturn(Optional.empty());

    UnderlyingSnapshot result = activity.underlying("SPY", 120);

    assertThat(result.reason()).isEqualTo("no_price");
    assertThat(result.price()).isNull();
    assertThat(result.priceAt()).isNull();
    assertThat(result.closes()).isNull();
  }

  @Test
  void underlying_staleTrade_returnsStalePrice() {
    // Trade is 90 seconds old — past the 60s threshold.
    OffsetDateTime staleAt = NOW.minusSeconds(90).atOffset(ZoneOffset.UTC);
    when(provider.snapshotEquityTrade("SPY"))
        .thenReturn(Optional.of(new Tick("SPY", new BigDecimal("580.00"), staleAt)));

    UnderlyingSnapshot result = activity.underlying("SPY", 120);

    assertThat(result.reason()).isEqualTo("stale_price");
    assertThat(result.price()).isNull();
    assertThat(result.priceAt()).isEqualTo(staleAt);
    assertThat(result.closes()).isNull();
  }

  @Test
  void underlying_noCloses_returnsNoCloses() {
    OffsetDateTime freshAt = NOW.minusSeconds(10).atOffset(ZoneOffset.UTC);
    when(provider.snapshotEquityTrade("SPY"))
        .thenReturn(Optional.of(new Tick("SPY", new BigDecimal("580.00"), freshAt)));
    when(provider.dailyCloses("SPY", 120)).thenReturn(List.of());

    UnderlyingSnapshot result = activity.underlying("SPY", 120);

    assertThat(result.reason()).isEqualTo("no_closes");
    assertThat(result.price()).isEqualByComparingTo("580.00");
    assertThat(result.priceAt()).isEqualTo(freshAt);
    assertThat(result.closes()).isEmpty();
  }

  @Test
  void underlying_success_returnsPriceAndCloses() {
    OffsetDateTime freshAt = NOW.minusSeconds(5).atOffset(ZoneOffset.UTC);
    when(provider.snapshotEquityTrade("SPY"))
        .thenReturn(Optional.of(new Tick("SPY", new BigDecimal("580.50"), freshAt)));
    List<DailyClose> closes =
        List.of(
            new DailyClose(LocalDate.of(2026, 12, 20), 578.0),
            new DailyClose(LocalDate.of(2026, 12, 21), 581.0));
    when(provider.dailyCloses("SPY", 120)).thenReturn(closes);

    UnderlyingSnapshot result = activity.underlying("SPY", 120);

    assertThat(result.reason()).isNull();
    assertThat(result.price()).isEqualByComparingTo("580.50");
    assertThat(result.priceAt()).isEqualTo(freshAt);
    assertThat(result.closes()).hasSize(2);
    assertThat(result.closes().get(0).date()).isEqualTo(LocalDate.of(2026, 12, 20));
    assertThat(result.closes().get(1).date()).isEqualTo(LocalDate.of(2026, 12, 21));
  }

  @Test
  void underlying_tradeExactly60sOld_notStale() {
    // 60s is exactly the threshold: NOT stale (> 60, not >=).
    OffsetDateTime at60 = NOW.minusSeconds(60).atOffset(ZoneOffset.UTC);
    when(provider.snapshotEquityTrade("SPY"))
        .thenReturn(Optional.of(new Tick("SPY", new BigDecimal("580.00"), at60)));
    when(provider.dailyCloses("SPY", 10))
        .thenReturn(List.of(new DailyClose(LocalDate.of(2026, 12, 20), 579.0)));

    UnderlyingSnapshot result = activity.underlying("SPY", 10);

    assertThat(result.reason()).isNull();
  }

  // --- pickContract ---

  @Test
  void pickContract_emptyChain_returnsNoChain() {
    when(provider.optionChainQuotes("SPY", LocalDate.of(2026, 12, 26))).thenReturn(Map.of());

    ContractPick result =
        activity.pickContract("SPY", "C", LocalDate.of(2026, 12, 26), new BigDecimal("1.16"));

    assertThat(result.reason()).isEqualTo("no_chain");
    assertThat(result.occ()).isNull();
    assertThat(result.strike()).isEqualTo(0);
  }

  @Test
  void pickContract_oneSidedQuotesOnly_returnsNoChain() {
    // bid=0 means one-sided (no buyer) → excluded.
    OffsetDateTime qt = NOW.minusSeconds(1).atOffset(ZoneOffset.UTC);
    Map<String, Quote> chain =
        Map.of(
            "SPY261226C00580000",
            new Quote(
                "SPY261226C00580000",
                BigDecimal.ZERO,
                new BigDecimal("0.50"),
                new BigDecimal("1.00"),
                qt),
            "SPY261226C00582000",
            new Quote(
                "SPY261226C00582000",
                new BigDecimal("0.80"),
                new BigDecimal("0.90"),
                BigDecimal.ZERO,
                qt));
    when(provider.optionChainQuotes("SPY", LocalDate.of(2026, 12, 26))).thenReturn(chain);

    ContractPick result =
        activity.pickContract("SPY", "C", LocalDate.of(2026, 12, 26), new BigDecimal("1.00"));

    assertThat(result.reason()).isEqualTo("no_chain");
  }

  @Test
  void pickContract_picksClosestMid() {
    // Three calls, mids 1.00, 1.20, 1.50 — target 1.10; closest is 1.00 (dist 0.10 < 0.10 of 1.20).
    // Actually 1.00 and 1.20 are equidistant from 1.10 → tie → lower strike wins (580 < 582).
    OffsetDateTime qt = NOW.minusSeconds(1).atOffset(ZoneOffset.UTC);
    Map<String, Quote> chain =
        Map.of(
            "SPY261226C00580000",
            new Quote(
                "SPY261226C00580000",
                new BigDecimal("0.90"),
                new BigDecimal("1.00"),
                new BigDecimal("1.10"),
                qt),
            "SPY261226C00582000",
            new Quote(
                "SPY261226C00582000",
                new BigDecimal("1.10"),
                new BigDecimal("1.20"),
                new BigDecimal("1.30"),
                qt),
            "SPY261226C00584000",
            new Quote(
                "SPY261226C00584000",
                new BigDecimal("1.40"),
                new BigDecimal("1.50"),
                new BigDecimal("1.60"),
                qt));
    when(provider.optionChainQuotes("SPY", LocalDate.of(2026, 12, 26))).thenReturn(chain);

    // Target 1.10: dist(1.00)=0.10, dist(1.20)=0.10, dist(1.50)=0.40 → tie at 0.10 → lower strike
    // 580.
    ContractPick result =
        activity.pickContract("SPY", "C", LocalDate.of(2026, 12, 26), new BigDecimal("1.10"));

    assertThat(result.reason()).isNull();
    assertThat(result.occ()).isEqualTo("SPY261226C00580000");
    assertThat(result.strike()).isEqualTo(580);
    assertThat(result.mid()).isEqualByComparingTo("1.00");
  }

  @Test
  void pickContract_filtersToRequestedRight() {
    // Chain has both calls and puts; only calls should be considered for right=C.
    OffsetDateTime qt = NOW.minusSeconds(1).atOffset(ZoneOffset.UTC);
    Map<String, Quote> chain =
        Map.of(
            // A put — should be excluded.
            "SPY261226P00580000",
            new Quote(
                "SPY261226P00580000",
                new BigDecimal("0.01"),
                new BigDecimal("0.50"),
                new BigDecimal("0.99"),
                qt),
            // A call — should be selected.
            "SPY261226C00580000",
            new Quote(
                "SPY261226C00580000",
                new BigDecimal("1.00"),
                new BigDecimal("1.10"),
                new BigDecimal("1.20"),
                qt));
    when(provider.optionChainQuotes("SPY", LocalDate.of(2026, 12, 26))).thenReturn(chain);

    ContractPick result =
        activity.pickContract("SPY", "C", LocalDate.of(2026, 12, 26), new BigDecimal("1.10"));

    assertThat(result.reason()).isNull();
    assertThat(result.occ()).isEqualTo("SPY261226C00580000");
  }

  @Test
  void pickContract_staleQuote_returnsStaleQuote() {
    // Quote is 90s old — past the 60s threshold.
    OffsetDateTime staleQt = NOW.minusSeconds(90).atOffset(ZoneOffset.UTC);
    Map<String, Quote> chain =
        Map.of(
            "SPY261226C00580000",
            new Quote(
                "SPY261226C00580000",
                new BigDecimal("1.00"),
                new BigDecimal("1.10"),
                new BigDecimal("1.20"),
                staleQt));
    when(provider.optionChainQuotes("SPY", LocalDate.of(2026, 12, 26))).thenReturn(chain);

    ContractPick result =
        activity.pickContract("SPY", "C", LocalDate.of(2026, 12, 26), new BigDecimal("1.10"));

    assertThat(result.reason()).isEqualTo("stale_quote");
    // Values still populated so callers can observe the actual quote data.
    assertThat(result.occ()).isEqualTo("SPY261226C00580000");
    assertThat(result.mid()).isEqualByComparingTo("1.10");
    assertThat(result.quoteAt()).isEqualTo(staleQt);
  }

  // --- pickBest (pure static) ---

  @Test
  void pickBest_tieGoesToLowerStrike() {
    // Two calls equidistant from target → lower strike wins.
    OffsetDateTime qt = NOW.atOffset(ZoneOffset.UTC);
    // mid=1.00, target=1.10 → dist=0.10
    Quote q580 =
        new Quote(
            "SPY261226C00580000",
            new BigDecimal("0.80"),
            new BigDecimal("1.00"),
            new BigDecimal("1.20"),
            qt);
    // mid=1.20, target=1.10 → dist=0.10
    Quote q582 =
        new Quote(
            "SPY261226C00582000",
            new BigDecimal("1.00"),
            new BigDecimal("1.20"),
            new BigDecimal("1.40"),
            qt);
    Map<String, Quote> chain = Map.of("SPY261226C00580000", q580, "SPY261226C00582000", q582);

    ContractPick pick = BounceMarketActivityImpl.pickBest(chain, 'C', new BigDecimal("1.10"));

    assertThat(pick).isNotNull();
    assertThat(pick.occ()).isEqualTo("SPY261226C00580000");
    assertThat(pick.strike()).isEqualTo(580);
  }

  @Test
  void pickBest_dropsOneSidedQuotes() {
    OffsetDateTime qt = NOW.atOffset(ZoneOffset.UTC);
    // bid=0 → excluded.
    Quote noAsk =
        new Quote(
            "SPY261226C00580000",
            BigDecimal.ZERO,
            new BigDecimal("0.50"),
            new BigDecimal("1.00"),
            qt);
    // Both positive → included.
    Quote good =
        new Quote(
            "SPY261226C00582000",
            new BigDecimal("1.80"),
            new BigDecimal("2.00"),
            new BigDecimal("2.20"),
            qt);
    Map<String, Quote> chain = Map.of("SPY261226C00580000", noAsk, "SPY261226C00582000", good);

    ContractPick pick = BounceMarketActivityImpl.pickBest(chain, 'C', new BigDecimal("2.00"));

    assertThat(pick).isNotNull();
    assertThat(pick.occ()).isEqualTo("SPY261226C00582000");
  }

  @Test
  void pickBest_emptyChain_returnsNull() {
    assertThat(BounceMarketActivityImpl.pickBest(Map.of(), 'C', new BigDecimal("1.00"))).isNull();
  }

  // --- vixPrevClose ---

  @Test
  void vixPrevClose_parsesCsv_returnsLastRow() {
    String csv =
        "DATE,OPEN,HIGH,LOW,CLOSE\n"
            + "12/20/2026,15.50,16.00,15.20,15.80\n"
            + "12/21/2026,15.90,16.10,15.70,15.95\n";
    vixServer.enqueue(
        new MockResponse().setResponseCode(200).setHeader("Content-Type", "text/csv").setBody(csv));

    VixClose result = activity.vixPrevClose();

    assertThat(result.reason()).isNull();
    assertThat(result.date()).isEqualTo(LocalDate.of(2026, 12, 21));
    assertThat(result.close()).isEqualTo(15.95);
  }

  @Test
  void vixPrevClose_httpError_returnsVixUnavailable() {
    vixServer.enqueue(new MockResponse().setResponseCode(503));

    VixClose result = activity.vixPrevClose();

    assertThat(result.reason()).isEqualTo("vix_unavailable");
    assertThat(result.date()).isNull();
    assertThat(result.close()).isEqualTo(0.0);
  }

  @Test
  void vixPrevClose_malformedCsv_returnsVixUnavailable() {
    vixServer.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setBody("DATE,OPEN,HIGH,LOW,CLOSE\nnot-a-date,x\n"));

    VixClose result = activity.vixPrevClose();

    assertThat(result.reason()).isEqualTo("vix_unavailable");
  }

  @Test
  void vixPrevClose_onlyHeader_returnsVixUnavailable() {
    vixServer.enqueue(
        new MockResponse().setResponseCode(200).setBody("DATE,OPEN,HIGH,LOW,CLOSE\n"));

    VixClose result = activity.vixPrevClose();

    assertThat(result.reason()).isEqualTo("vix_unavailable");
  }

  // --- parseVixCsv (pure static) ---

  @Test
  void parseVixCsv_literalInput_success() {
    String csv =
        "DATE,OPEN,HIGH,LOW,CLOSE\r\n"
            + "01/02/1990,21.9,21.9,21.9,17.08\r\n"
            + "12/22/2026,13.40,14.20,13.10,13.75\r\n";

    VixClose result = BounceMarketActivityImpl.parseVixCsv(csv);

    assertThat(result.reason()).isNull();
    assertThat(result.date()).isEqualTo(LocalDate.of(2026, 12, 22));
    assertThat(result.close()).isEqualTo(13.75);
  }

  @Test
  void parseVixCsv_trailingBlankLine_picksLastDataRow() {
    String csv = "DATE,OPEN,HIGH,LOW,CLOSE\n12/22/2026,13.0,14.0,12.0,13.5\n\n";

    VixClose result = BounceMarketActivityImpl.parseVixCsv(csv);

    assertThat(result.reason()).isNull();
    assertThat(result.date()).isEqualTo(LocalDate.of(2026, 12, 22));
    assertThat(result.close()).isEqualTo(13.5);
  }

  @Test
  void parseVixCsv_emptyInput_returnsVixUnavailable() {
    assertThat(BounceMarketActivityImpl.parseVixCsv("").reason()).isEqualTo("vix_unavailable");
    assertThat(BounceMarketActivityImpl.parseVixCsv("DATE,OPEN,HIGH,LOW,CLOSE\n").reason())
        .isEqualTo("vix_unavailable");
  }

  // --- no custom headers on VIX request ---

  @Test
  void vixPrevClose_sendsNoCustomHeaders() throws InterruptedException {
    vixServer.enqueue(
        new MockResponse()
            .setResponseCode(200)
            .setBody("DATE,OPEN,HIGH,LOW,CLOSE\n12/22/2026,13.0,14.0,12.0,13.5\n"));

    activity.vixPrevClose();

    RecordedRequest req = vixServer.takeRequest();
    // Only Host and standard JDK headers (content-length, user-agent) must be present.
    // No auth headers, no Accept or APCA-API-* headers.
    assertThat(req.getHeader("APCA-API-KEY-ID")).isNull();
    assertThat(req.getHeader("APCA-API-SECRET-KEY")).isNull();
    assertThat(req.getHeader("Authorization")).isNull();
    assertThat(req.getMethod()).isEqualTo("GET");
  }

  // --- OCC helpers ---

  @Test
  void rightOf_andStrikeOf_parseCompactOcc() {
    assertThat(BounceMarketActivityImpl.rightOf("SPY261226C00580000")).isEqualTo('C');
    assertThat(BounceMarketActivityImpl.rightOf("SPY261226P00580000")).isEqualTo('P');
    assertThat(BounceMarketActivityImpl.strikeOf("SPY261226C00580000")).isEqualTo(580);
    assertThat(BounceMarketActivityImpl.strikeOf("QQQ261226P00500000")).isEqualTo(500);
    // Sub-dollar strike: 494500 / 1000 = 494 (integer division for a $0.50 fractional strike).
    assertThat(BounceMarketActivityImpl.strikeOf("SPY261226C00494500")).isEqualTo(494);
  }
}
