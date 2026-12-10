package com.ohmytradeagent.tdbff.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ohmytradeagent.contract.SetTargetRequest;
import com.ohmytradeagent.contract.SetTargetResult;
import com.ohmytradeagent.contract.identity.WorkflowIds;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowStub;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Web-layer guards for the per-position operator profit target, {@code POST
 * /api/positions/set-target} ("Target" on /live), including its OFF switch.
 */
class PositionsSetTargetControllerWebMvcTest {

  private static String ownWorkflowId() {
    return WorkflowIds.position("acme", "copytrade-v1", "AAPL260727C00330000", "sig1");
  }

  private static SetTargetResult result(SetTargetResult.Status status) {
    SetTargetResult r = new SetTargetResult();
    r.setSchemaVersion(1L);
    r.setStatus(status);
    return r;
  }

  @Nested
  @WebMvcTest(PositionsController.class)
  @AutoConfigureMockMvc(addFilters = false)
  @Import(TenantContext.class)
  class Enabled {

    @Autowired private MockMvc mvc;
    @MockitoBean private WorkflowClient client;
    @MockitoBean private com.ohmytradeagent.tdbff.portfolio.PortfolioCache portfolioCache;
    @MockitoBean private com.ohmytradeagent.tdbff.live.OpenOccCache openOccCache;
    @MockitoBean private com.ohmytradeagent.tdbff.positions.PositionsReader reader;

    private WorkflowStub stub;

    @BeforeEach
    void setUp() {
      stub = mock(WorkflowStub.class);
      when(client.newUntypedWorkflowStub(anyString())).thenReturn(stub);
    }

    private org.springframework.test.web.servlet.ResultActions post(String json) throws Exception {
      return mvc.perform(
          org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                  "/api/positions/set-target")
              .header("X-Tenant-Id", "acme")
              .contentType(MediaType.APPLICATION_JSON)
              .content(json));
    }

    @Test
    void set_returns202_echoesTheWorkflowsNumbers_andInvalidatesTheRowCache() throws Exception {
      SetTargetResult set = result(SetTargetResult.Status.SET);
      set.setTargetPct(new BigDecimal("0.5"));
      set.setTargetPrice(new BigDecimal("3.45"));
      set.setEntryPremium(new BigDecimal("2.30"));
      when(stub.update(eq("set_target"), eq(SetTargetResult.class), any())).thenReturn(set);

      post("{\"workflow_id\":\"" + ownWorkflowId() + "\",\"target_pct\":0.5}")
          .andExpect(status().isAccepted())
          .andExpect(jsonPath("$.status").value("SET"))
          .andExpect(jsonPath("$.target_price").value(3.45))
          .andExpect(jsonPath("$.entry_premium").value(2.30));

      ArgumentCaptor<SetTargetRequest> sent = ArgumentCaptor.forClass(SetTargetRequest.class);
      verify(stub).update(eq("set_target"), eq(SetTargetResult.class), sent.capture());
      org.assertj.core.api.Assertions.assertThat(sent.getValue().getTargetPct())
          .isEqualByComparingTo(new BigDecimal("0.5"));
      org.assertj.core.api.Assertions.assertThat(sent.getValue().getOperatorId()).isNotBlank();
      verify(portfolioCache).invalidate("acme");
    }

    @Test
    void omittedPct_sendsARemove_andClearedIs202() throws Exception {
      when(stub.update(eq("set_target"), eq(SetTargetResult.class), any()))
          .thenReturn(result(SetTargetResult.Status.CLEARED));

      post("{\"workflow_id\":\"" + ownWorkflowId() + "\"}")
          .andExpect(status().isAccepted())
          .andExpect(jsonPath("$.status").value("CLEARED"));

      ArgumentCaptor<SetTargetRequest> sent = ArgumentCaptor.forClass(SetTargetRequest.class);
      verify(stub).update(eq("set_target"), eq(SetTargetResult.class), sent.capture());
      org.assertj.core.api.Assertions.assertThat(sent.getValue().getTargetPct()).isNull();
    }

    @Test
    void rejected_is422_withTheWorkflowsReason_andNoCacheInvalidation() throws Exception {
      SetTargetResult rejected = result(SetTargetResult.Status.REJECTED);
      rejected.setReason("already_above_target");
      when(stub.update(eq("set_target"), eq(SetTargetResult.class), any())).thenReturn(rejected);

      post("{\"workflow_id\":\"" + ownWorkflowId() + "\",\"target_pct\":0.05}")
          .andExpect(status().isUnprocessableEntity())
          .andExpect(jsonPath("$.reason").value("already_above_target"));
      verify(portfolioCache, never()).invalidate(anyString());
    }

    @Test
    void outOfRangePct_is400_beforeTemporal() throws Exception {
      post("{\"workflow_id\":\"" + ownWorkflowId() + "\",\"target_pct\":0}")
          .andExpect(status().isBadRequest());
      post("{\"workflow_id\":\"" + ownWorkflowId() + "\",\"target_pct\":10.5}")
          .andExpect(status().isBadRequest());
      verify(stub, never()).update(anyString(), any(), any());
    }

    @Test
    void anotherTenantsWorkflow_isRefused_beforeTemporal() throws Exception {
      String foreign = WorkflowIds.position("other", "copytrade-v1", "AAPL260727C00330000", "s");
      post("{\"workflow_id\":\"" + foreign + "\",\"target_pct\":0.5}")
          .andExpect(status().is4xxClientError());
      verify(stub, never()).update(anyString(), any(), any());
    }
  }

  @Nested
  @WebMvcTest(PositionsController.class)
  @AutoConfigureMockMvc(addFilters = false)
  @Import(TenantContext.class)
  @TestPropertySource(properties = "positions.set-target.write-enabled=false")
  class Disabled {

    @Autowired private MockMvc mvc;
    @MockitoBean private WorkflowClient client;
    @MockitoBean private com.ohmytradeagent.tdbff.portfolio.PortfolioCache portfolioCache;
    @MockitoBean private com.ohmytradeagent.tdbff.live.OpenOccCache openOccCache;
    @MockitoBean private com.ohmytradeagent.tdbff.positions.PositionsReader reader;

    @Test
    void returns404_andNeverAddressesAWorkflow() throws Exception {
      mvc.perform(
              org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(
                      "/api/positions/set-target")
                  .header("X-Tenant-Id", "acme")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"workflow_id\":\"" + ownWorkflowId() + "\",\"target_pct\":0.5}"))
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.error").value("set_target_disabled"));
      verify(client, never()).newUntypedWorkflowStub(anyString());
    }
  }
}
