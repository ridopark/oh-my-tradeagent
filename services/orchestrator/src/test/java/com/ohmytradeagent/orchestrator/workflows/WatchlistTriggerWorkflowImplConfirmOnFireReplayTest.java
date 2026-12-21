package com.ohmytradeagent.orchestrator.workflows;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.temporal.testing.WorkflowReplayer;
import org.junit.jupiter.api.Test;

/**
 * PLAN-2026-12-21 Phase 2: the confirm-on-fire quote read is a new activity command on the fire
 * path, so a leg that fired before the change must replay without it.
 *
 * <p>The fixture was recorded from the pre-change impl (origin/main 390d14ee) in a {@code
 * TestWorkflowEnvironment} with mocked activities, re-enacting the 2026-12-21 incident: SPY put
 * below 728, ticks 730.37 then 726.8977, FIRE, every entry filter on (event day, large cap, stock
 * and option volume, safety veto, EOD cutoff), PlaceOrder, the fill, and the PositionWorkflow
 * child. It carries no {@code watchlist-confirm-on-fire-v1} marker, so the gate must resolve to
 * DEFAULT_VERSION and skip the quote read. Verified when the gate landed: with the gate removed
 * (the confirm unconditional for BREAKOUT) this test fails with TMPRL1100, the recorded event 51
 * TIMER_STARTED against the new GetEquityQuote SCHEDULE_ACTIVITY_TASK.
 */
class WatchlistTriggerWorkflowImplConfirmOnFireReplayTest {

  @Test
  void preConfirmFireHistory_replaysWithoutNonDeterminism() {
    assertThatCode(
            () ->
                WorkflowReplayer.replayWorkflowExecutionFromResource(
                    "temporal/replay/watchlist-trigger-pre-confirm-on-fire-history.json",
                    WatchlistTriggerWorkflowImpl.class))
        .doesNotThrowAnyException();
  }

  /** Renaming the change id would re-version every in-flight leg; pin the literal. */
  @Test
  void confirmOnFireVersionIdIsStable() {
    assertThat(WatchlistTriggerWorkflowImpl.VERSION_CONFIRM_ON_FIRE)
        .isEqualTo("watchlist-confirm-on-fire-v1");
  }
}
