package com.ohmytradeagent.orchestrator.activities;

import com.ohmytradeagent.contract.WatchlistMirrorPayload;
import com.ohmytradeagent.contract.activities.WatchlistReferenceActivity.Reference;
import io.temporal.activity.ActivityInterface;
import java.util.List;
import java.util.Map;

/**
 * Builds the replicated watchlist ({@code StrategyConfig.watchlist_list_source = replicated}): the
 * author's stock names and sides plus SPY and QQQ on both sides, with our levels and strikes from
 * {@link WatchlistReplicaFormula}.
 */
@ActivityInterface
public interface WatchlistReplicaActivities {

  /**
   * The day's replicated legs, mapped exactly as {@link WatchlistTriggerActivities} maps the posted
   * ones. If a list is already stored for the payload's ET date, the legs come from it (first
   * writer wins, so every tenant arms the same list); otherwise the list is built from {@code
   * references} (ticker to its figures; a ticker with no entry is left out) and stored.
   */
  List<WatchlistTriggerLeg> buildReplica(
      WatchlistMirrorPayload payload, Map<String, Reference> references);
}
