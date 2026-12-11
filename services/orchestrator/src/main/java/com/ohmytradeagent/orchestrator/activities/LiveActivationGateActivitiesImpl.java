package com.ohmytradeagent.orchestrator.activities;

import com.ohmytradeagent.contract.KillSwitchState;
import com.ohmytradeagent.contract.ResetKillSwitchRequest;
import com.ohmytradeagent.contract.TripKillSwitchRequest;
import com.ohmytradeagent.contract.identity.WorkflowIds;
import com.ohmytradeagent.orchestrator.bootstrap.KillSwitchBootstrapper;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowStub;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Phase F (operator-account-onboarding) impl of the client-side kill-switch operations the {@code
 * LiveActivationWorkflow} needs. Reads/mutates the per-{@code (tenant, strategy)} {@code
 * KillSwitchWorkflow} via the injected {@link WorkflowClient} (an Activity context, not the
 * deterministic workflow body), mirroring {@code RiskActivitiesImpl}'s kill-switch read and {@code
 * KillSwitchController}'s trip Update.
 */
@Component
public class LiveActivationGateActivitiesImpl implements LiveActivationGateActivities {

  private static final Logger log = LoggerFactory.getLogger(LiveActivationGateActivitiesImpl.class);

  private final WorkflowClient workflowClient;
  private final ObjectProvider<KillSwitchBootstrapper> killSwitchBootstrapper;

  public LiveActivationGateActivitiesImpl(
      WorkflowClient workflowClient,
      ObjectProvider<KillSwitchBootstrapper> killSwitchBootstrapper) {
    this.workflowClient = workflowClient;
    this.killSwitchBootstrapper = killSwitchBootstrapper;
  }

  @Override
  public boolean killSwitchArmable(String tenantId, String strategyId) {
    if (workflowClient == null) {
      // Defensive: production always wires the client. Fail CLOSED — not armable.
      return false;
    }
    try {
      // A just-enabled strategy's kill switch is created by the tenant reconcile loop on its next
      // tick. An activation clicked before that tick found no workflow and was refused (a new
      // tenant on 2026-12-10, by under a second). Ensure it here — the same idempotent ensure the
      // loop runs, a no-op when the switch is already RUNNING. The query below still decides, so
      // a switch that could not be started fails CLOSED exactly as before.
      KillSwitchBootstrapper bootstrapper = killSwitchBootstrapper.getIfAvailable();
      if (bootstrapper != null) {
        bootstrapper.ensureStrategyKillSwitch(tenantId, strategyId);
      }
      String wfId = WorkflowIds.killswitch(tenantId, strategyId);
      WorkflowStub stub = workflowClient.newUntypedWorkflowStub(wfId);
      KillSwitchState state = stub.query("killswitch_state", KillSwitchState.class);
      return state != null;
    } catch (Exception e) {
      // Unreachable / not running / query rejected → not armable. Fail CLOSED.
      log.warn(
          "killSwitchArmable query failed tenant={} strategy={}; treating as NOT armable",
          tenantId,
          strategyId,
          e);
      return false;
    }
  }

  @Override
  public void tripKillSwitch(String tenantId, String strategyId, String operatorId, String reason) {
    String wfId = WorkflowIds.killswitch(tenantId, strategyId);

    TripKillSwitchRequest tk = new TripKillSwitchRequest();
    tk.setSchemaVersion(1L);
    tk.setReason(reason);
    tk.setActor("operator:" + operatorId);

    try {
      WorkflowStub stub = workflowClient.newUntypedWorkflowStub(wfId);
      stub.update("trip_killswitch", Void.class, tk);
    } catch (Exception e) {
      // An already-tripped switch is the DESIRED end-state of a deactivation — the trip Update's
      // validator rejects with "already_tripped" (surfaced as a WorkflowUpdateException wrapping
      // IllegalStateException). Swallow that idempotent case; rethrow anything else so the
      // deactivation workflow's retry policy sees a genuine failure.
      if (isAlreadyTripped(e)) {
        log.info(
            "tripKillSwitch tenant={} strategy={} already tripped — deactivation idempotent",
            tenantId,
            strategyId);
        return;
      }
      throw e;
    }
  }

  @Override
  public void resetKillSwitch(String tenantId, String strategyId, String operatorId) {
    String wfId = WorkflowIds.killswitch(tenantId, strategyId);

    ResetKillSwitchRequest req = new ResetKillSwitchRequest();
    req.setSchemaVersion(1L);
    req.setApproverId1("operator:" + operatorId);
    req.setNote("live_activation:one_click");

    try {
      WorkflowStub stub = workflowClient.newUntypedWorkflowStub(wfId);
      stub.update("reset_on_activation", Void.class, req);
    } catch (Exception e) {
      // A not-tripped switch is the DESIRED end-state of an activation (the strategy is already
      // resumed) — the reset_on_activation validator rejects with "not_tripped". Swallow that
      // idempotent case; rethrow anything else so the activation workflow's retry policy sees a
      // genuine failure. Mirrors tripKillSwitch swallowing "already_tripped".
      if (isNotTripped(e)) {
        log.info(
            "resetKillSwitch tenant={} strategy={} not tripped — activation idempotent",
            tenantId,
            strategyId);
        return;
      }
      throw e;
    }
  }

  private static boolean isAlreadyTripped(Throwable e) {
    return hasMessageContaining(e, "already_tripped");
  }

  private static boolean isNotTripped(Throwable e) {
    return hasMessageContaining(e, "not_tripped");
  }

  private static boolean hasMessageContaining(Throwable e, String needle) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      String m = t.getMessage();
      if (m != null && m.contains(needle)) {
        return true;
      }
    }
    return false;
  }
}
