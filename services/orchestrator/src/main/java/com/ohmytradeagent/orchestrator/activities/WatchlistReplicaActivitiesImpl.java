package com.ohmytradeagent.orchestrator.activities;

import com.ohmytradeagent.contract.WatchlistMirrorPayload;
import com.ohmytradeagent.contract.activities.WatchlistReferenceActivity.Reference;
import com.ohmytradeagent.orchestrator.activities.WatchlistDailyRepository.Idea;
import com.ohmytradeagent.orchestrator.activities.WatchlistParser.Leg;
import com.ohmytradeagent.orchestrator.activities.WatchlistParser.ParseResult;
import com.ohmytradeagent.orchestrator.activities.WatchlistParser.TickerWatch;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** See {@link WatchlistReplicaActivities}. */
@Component
public class WatchlistReplicaActivitiesImpl implements WatchlistReplicaActivities {

  private static final Logger log = LoggerFactory.getLogger(WatchlistReplicaActivitiesImpl.class);

  private final WatchlistDailyRepository repository;

  public WatchlistReplicaActivitiesImpl(WatchlistDailyRepository repository) {
    this.repository = repository;
  }

  @Override
  public List<WatchlistTriggerLeg> buildReplica(
      WatchlistMirrorPayload payload, Map<String, Reference> references) {
    List<Idea> ideas = stored(payload).orElse(null);
    if (ideas == null) {
      ParseResult parsed = WatchlistParser.parse(payload.getRawText());
      List<Idea> built = ideas(parsed, references);
      if (!complete(parsed, references)) {
        // The stored list is final for the day and every tenant arms it, so a list built while
        // some prices could not be read is never stored: this session arms what it has, and the
        // next session to run builds again.
        log.warn(
            "replicated watchlist for {} is incomplete ({} ideas); not stored",
            payload.getEtDate(),
            built.size());
        return WatchlistTriggerRowMapper.map(payload, new ParseResult(rows(built), true));
      }
      try {
        repository.recordReplica(payload.getEtDate(), payload.getSourceMessageId(), built);
      } catch (RuntimeException e) {
        // Storing is for the other tenants and the dashboard; it must not stop this one arming.
        log.warn("could not store the replicated watchlist for {}", payload.getEtDate(), e);
      }
      // Read back: another tenant's session may have stored its list first, and that one wins.
      ideas = stored(payload).orElse(built);
    }
    return WatchlistTriggerRowMapper.map(payload, new ParseResult(rows(ideas), true));
  }

  private Optional<List<Idea>> stored(WatchlistMirrorPayload payload) {
    try {
      return repository.findReplica(payload.getEtDate());
    } catch (RuntimeException e) {
      log.warn("could not read the stored replicated watchlist for {}", payload.getEtDate(), e);
      return Optional.empty();
    }
  }

  /** True when SPY, QQQ and every stock of the parse has a reference. */
  static boolean complete(ParseResult parsed, Map<String, Reference> references) {
    if (!references.containsKey("SPY") || !references.containsKey("QQQ")) {
      return false;
    }
    return !parsed.clean()
        || parsed.rows().stream().allMatch(w -> references.containsKey(w.ticker()));
  }

  /**
   * SPY and QQQ on both sides, then each stock and side of a clean parse in posted order, once
   * each. A ticker missing from {@code references} is left out.
   */
  static List<Idea> ideas(ParseResult parsed, Map<String, Reference> references) {
    // Ticker -> {call wanted, put wanted}, insertion-ordered so the list keeps its order.
    Map<String, boolean[]> sides = new LinkedHashMap<>();
    sides.put("SPY", new boolean[] {true, true});
    sides.put("QQQ", new boolean[] {true, true});
    if (parsed.clean()) {
      for (TickerWatch w : parsed.rows()) {
        if (WatchlistReplicaFormula.isIndex(w.ticker())) {
          continue;
        }
        boolean[] wanted = sides.computeIfAbsent(w.ticker(), k -> new boolean[2]);
        wanted[0] |= w.call() != null;
        wanted[1] |= w.put() != null;
      }
    }
    List<Idea> out = new ArrayList<>();
    sides.forEach(
        (ticker, wanted) -> {
          Reference ref = references.get(ticker);
          if (ref == null) {
            return;
          }
          if (wanted[0]) {
            out.add(idea(ticker, true, ref));
          }
          if (wanted[1]) {
            out.add(idea(ticker, false, ref));
          }
        });
    return out;
  }

  private static Idea idea(String ticker, boolean up, Reference ref) {
    double level = WatchlistReplicaFormula.level(ticker, up, ref.price(), ref.avgRangePct());
    double strike = WatchlistReplicaFormula.strike(ticker, up, ref.price(), level);
    return new Idea(
        ticker,
        up ? "C" : "P",
        WatchlistReplicaFormula.format(strike),
        up ? "ABOVE" : "BELOW",
        new BigDecimal(WatchlistReplicaFormula.format(level)));
  }

  /** Ideas back to parser rows (one per ticker, in first-seen order) for the row mapper. */
  private static List<TickerWatch> rows(List<Idea> ideas) {
    Map<String, Leg[]> byTicker = new LinkedHashMap<>();
    for (Idea idea : ideas) {
      boolean call = "C".equals(idea.right());
      byTicker.computeIfAbsent(idea.ticker(), k -> new Leg[2])[call ? 0 : 1] =
          new Leg(idea.strike(), call ? 'c' : 'p', idea.level());
    }
    List<TickerWatch> rows = new ArrayList<>();
    byTicker.forEach((ticker, legs) -> rows.add(new TickerWatch(ticker, legs[0], legs[1])));
    return rows;
  }
}
