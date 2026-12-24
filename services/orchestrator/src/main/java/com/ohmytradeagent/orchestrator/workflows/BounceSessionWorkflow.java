package com.ohmytradeagent.orchestrator.workflows;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * Closing Bell Bounce (PLAN-2026-12-23 Phase 1) daily session for one (tenant, strategy): day
 * filters → read SPY/QQQ price+closes+VIX → evaluate bounce rules → audit one {@code
 * BounceDecision} row per fund → on a signal, pick the target contract and audit {@code
 * BounceQuote} marks at entry, +2m, +4m, and next-open. No order is ever placed. Started by {@code
 * BounceScheduleBootstrapper}'s schedule at {@code bounce_entry_et} − 1 min.
 */
@WorkflowInterface
public interface BounceSessionWorkflow {

  /** Returns a short outcome token for audit/testing, e.g. {@code skip:fomc} or {@code decided}. */
  @WorkflowMethod
  String run(BounceSessionWorkflowInput input);
}
