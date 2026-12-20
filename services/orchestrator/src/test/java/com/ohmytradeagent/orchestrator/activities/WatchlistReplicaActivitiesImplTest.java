package com.ohmytradeagent.orchestrator.activities;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ohmytradeagent.contract.WatchlistMirrorPayload;
import com.ohmytradeagent.contract.WatchlistTriggerPayload;
import com.ohmytradeagent.contract.activities.WatchlistReferenceActivity.Reference;
import com.ohmytradeagent.orchestrator.activities.WatchlistDailyRepository.Idea;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Which ideas the replicated list holds, in what order, and that the first stored list of the day
 * is the one every session arms.
 */
class WatchlistReplicaActivitiesImplTest {

  private static final LocalDate DAY = LocalDate.of(2026, 12, 21);

  // The author lists SPY (both sides, his own levels), NVDA call only, AMD both sides.
  private static final String POSTED =
      "SPY   756c  >  755.30\n745p  <  748.00\nNVDA 185c > 181\nAMD 140c > 138\n130p < 132";

  // Formula results for these figures (see WatchlistReplicaFormulaTest for the bands):
  // SPY 755.30 / 1% -> 757.5 / 759 and 753 / 752; QQQ 600 / 1% -> 601.5 / 603 and 598.5 / 597;
  // NVDA 180 / 2% -> 181 / 185; AMD 80 / 2% -> 81 / 83 and 79 / 77.
  private static final Map<String, Reference> REFS =
      Map.of(
          "SPY", new Reference(750, 0.01, 755.30),
          "QQQ", new Reference(599, 0.01, 600),
          "NVDA", new Reference(179, 0.02, 180),
          "AMD", new Reference(81, 0.02, 80));

  private final WatchlistDailyRepository repo = mock(WatchlistDailyRepository.class);
  private final WatchlistReplicaActivitiesImpl activity = new WatchlistReplicaActivitiesImpl(repo);

  @Test
  void ideas_areSpyAndQqqBothSides_thenTheAuthorsStocksAndSides_inPostedOrder() {
    assertThat(WatchlistReplicaActivitiesImpl.ideas(WatchlistParser.parse(POSTED), REFS))
        .containsExactly(
            new Idea("SPY", "C", "759", "ABOVE", new BigDecimal("757.5")),
            new Idea("SPY", "P", "752", "BELOW", new BigDecimal("753")),
            new Idea("QQQ", "C", "603", "ABOVE", new BigDecimal("601.5")),
            new Idea("QQQ", "P", "597", "BELOW", new BigDecimal("598.5")),
            new Idea("NVDA", "C", "185", "ABOVE", new BigDecimal("181")),
            new Idea("AMD", "C", "83", "ABOVE", new BigDecimal("81")),
            new Idea("AMD", "P", "77", "BELOW", new BigDecimal("79")));
  }

  @Test
  void ideas_theAuthorsOwnSpyAndQqqRows_addNothing() {
    // He lists only a QQQ call: QQQ still gets both sides, once, in the fixed leading position.
    List<Idea> ideas =
        WatchlistReplicaActivitiesImpl.ideas(
            WatchlistParser.parse("NVDA 185c > 181\nQQQ 610c > 605"), REFS);

    assertThat(ideas)
        .extracting(i -> i.ticker() + i.right())
        .containsExactly("SPYC", "SPYP", "QQQC", "QQQP", "NVDAC");
  }

  @Test
  void ideas_aTickerWithNoReference_isLeftOut() {
    Map<String, Reference> noQqqNoNvda = Map.of("SPY", REFS.get("SPY"), "AMD", REFS.get("AMD"));

    assertThat(WatchlistReplicaActivitiesImpl.ideas(WatchlistParser.parse(POSTED), noQqqNoNvda))
        .extracting(i -> i.ticker() + i.right())
        .containsExactly("SPYC", "SPYP", "AMDC", "AMDP");
  }

  @Test
  void buildReplica_nothingStored_buildsStoresAndMapsLikeThePostedList() {
    when(repo.findReplica(DAY)).thenReturn(Optional.empty());

    List<WatchlistTriggerLeg> legs = activity.buildReplica(payload(POSTED), REFS);

    verify(repo)
        .recordReplica(
            DAY,
            "msg-1",
            WatchlistReplicaActivitiesImpl.ideas(WatchlistParser.parse(POSTED), REFS));
    assertThat(legs).hasSize(7).allMatch(WatchlistTriggerLeg::armable);
    WatchlistTriggerPayload spyCall = legs.get(0).getPayload();
    assertThat(spyCall.getTicker()).isEqualTo("SPY");
    assertThat(spyCall.getDirection()).isEqualTo(WatchlistTriggerPayload.Direction.ABOVE);
    assertThat(spyCall.getRight()).isEqualTo(WatchlistTriggerPayload.Right.C);
    // OUR level and strike, not his 755.30 / 756.
    assertThat(spyCall.getTrigger()).isEqualByComparingTo("757.5");
    assertThat(spyCall.getStrike()).isEqualByComparingTo("759");
    assertThat(spyCall.getTenantId()).isEqualTo("staging_paper");
    assertThat(spyCall.getEtDate()).isEqualTo(DAY);
    assertThat(spyCall.getSourceMessageId()).isEqualTo("msg-1");
    WatchlistTriggerPayload amdPut = legs.get(6).getPayload();
    assertThat(amdPut.getTicker()).isEqualTo("AMD");
    assertThat(amdPut.getDirection()).isEqualTo(WatchlistTriggerPayload.Direction.BELOW);
    assertThat(amdPut.getTrigger()).isEqualByComparingTo("79");
    assertThat(amdPut.getStrike()).isEqualByComparingTo("77");
  }

  // The stored list is final for the day and every tenant arms it, so one built while some prices
  // could not be read must not be stored.
  @Test
  void buildReplica_aReferenceMissing_armsWhatItHasButStoresNothing() {
    when(repo.findReplica(DAY)).thenReturn(java.util.Optional.empty());
    Map<String, Reference> noNvda =
        Map.of("SPY", REFS.get("SPY"), "QQQ", REFS.get("QQQ"), "AMD", REFS.get("AMD"));

    List<WatchlistTriggerLeg> legs = activity.buildReplica(payload(POSTED), noNvda);

    assertThat(legs)
        .extracting(WatchlistTriggerLeg::getTicker)
        .doesNotContain("NVDA")
        .contains("SPY");
    org.mockito.Mockito.verify(repo, org.mockito.Mockito.never())
        .recordReplica(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
  }

  @Test
  void buildReplica_spyOrQqqMissing_storesNothing() {
    when(repo.findReplica(DAY)).thenReturn(java.util.Optional.empty());

    activity.buildReplica(
        payload(POSTED),
        Map.of("SPY", REFS.get("SPY"), "NVDA", REFS.get("NVDA"), "AMD", REFS.get("AMD")));

    org.mockito.Mockito.verify(repo, org.mockito.Mockito.never())
        .recordReplica(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any());
  }

  @Test
  void buildReplica_aStoredList_winsOverAFreshBuild() {
    when(repo.findReplica(DAY))
        .thenReturn(
            Optional.of(
                List.of(
                    new Idea("SPY", "C", "760", "ABOVE", new BigDecimal("758.5")),
                    new Idea("TSLA", "P", "395", "BELOW", new BigDecimal("399")))));

    List<WatchlistTriggerLeg> legs = activity.buildReplica(payload(POSTED), REFS);

    verify(repo, never()).recordReplica(any(), any(), any());
    assertThat(legs).hasSize(2);
    assertThat(legs.get(0).getPayload().getTrigger()).isEqualByComparingTo("758.5");
    assertThat(legs.get(0).getPayload().getStrike()).isEqualByComparingTo("760");
    assertThat(legs.get(1).getPayload().getTicker()).isEqualTo("TSLA");
    assertThat(legs.get(1).getPayload().getRight()).isEqualTo(WatchlistTriggerPayload.Right.P);
    // The stored list is armed for THIS tenant.
    assertThat(legs.get(1).getPayload().getTenantId()).isEqualTo("staging_paper");
  }

  @Test
  void buildReplica_anotherSessionStoredFirst_itsListIsArmed() {
    // Nothing stored when we look, but our insert loses the race: the read-back returns theirs.
    List<Idea> theirs = List.of(new Idea("SPY", "C", "760", "ABOVE", new BigDecimal("758.5")));
    when(repo.findReplica(DAY)).thenReturn(Optional.empty()).thenReturn(Optional.of(theirs));

    List<WatchlistTriggerLeg> legs = activity.buildReplica(payload(POSTED), REFS);

    assertThat(legs).hasSize(1);
    assertThat(legs.get(0).getPayload().getStrike()).isEqualByComparingTo("760");
  }

  @Test
  void buildReplica_aDatabaseProblem_stillArmsTheFreshList() {
    when(repo.findReplica(DAY)).thenThrow(new RuntimeException("db down"));
    doThrow(new RuntimeException("db down")).when(repo).recordReplica(any(), any(), any());

    assertThat(activity.buildReplica(payload(POSTED), REFS)).hasSize(7);
  }

  private static WatchlistMirrorPayload payload(String raw) {
    WatchlistMirrorPayload p = new WatchlistMirrorPayload();
    p.setSchemaVersion(1L);
    p.setTenantId("staging_paper");
    p.setStrategyId("watchlist-trigger-v1");
    p.setEtDate(DAY);
    p.setAuthor("TradingTheTrend");
    p.setRawText(raw);
    p.setSourceMessageId("msg-1");
    return p;
  }
}
