package com.ohmytradeagent.orchestrator.workflows;

import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

/**
 * Per-fund paper limit-order child workflow for the Closing Bell Bounce strategy. Started by {@link
 * BounceSessionWorkflowImpl} once per fund-day when {@code bounce_place_orders=true}; runs fully
 * independently of its parent (PARENT_CLOSE_POLICY_ABANDON) so the lot is managed even if the
 * session window closes. The child never throws out of {@code run} except on workflow cancellation.
 *
 * <p>PLAN-2026-12-24 Phase 3 Step 2.
 */
@WorkflowInterface
public interface BounceEntryWorkflow {

  @WorkflowMethod
  void run(BounceEntryWorkflowInput input);
}
