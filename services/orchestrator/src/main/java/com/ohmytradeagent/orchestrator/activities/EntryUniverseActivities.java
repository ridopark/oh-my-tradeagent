package com.ohmytradeagent.orchestrator.activities;

import io.temporal.activity.ActivityInterface;

/**
 * The hand-kept large-company list behind {@code StrategyConfig.entry_large_cap_only}. Runs
 * in-process on the orchestrator-core queue so the file read stays off the workflow path.
 */
@ActivityInterface
public interface EntryUniverseActivities {

  /** True when {@code ticker} is on the packaged large-cap list. An unlisted ticker is false. */
  boolean isLargeCap(String ticker);
}
