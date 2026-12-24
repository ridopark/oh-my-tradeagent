package com.ohmytradeagent.tdbff.bounce;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.tdbff.bounce.BounceReader.BounceRow;
import com.ohmytradeagent.tdbff.positions.PositionsReader;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link BounceService}: guards the per-tenant bounce-strategy selection and the
 * open-positions call contract.
 *
 * <p>Uses an anonymous subclass to override the package-private {@link
 * BounceService#findBouncingStrategyIds} and {@link BounceService#queryRows} methods, avoiding the
 * need to mock the jOOQ DSLContext fluent chain.
 */
class BounceServiceTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 24);

  private final PositionsReader positionsReader = mock(PositionsReader.class);

  /**
   * Creates a BounceService that returns the given bouncing strategy IDs without hitting the DB.
   */
  private BounceService service(
      List<String> bouncingIds, Map<String, List<BounceRow>> rowsByStrategy) {
    return new BounceService(/* orchestratorDsl= */ null, JSON, positionsReader) {
      @Override
      List<String> findBouncingStrategyIds(String tenantId) {
        return bouncingIds;
      }

      @Override
      List<BounceRow> queryRows(String tenantId, String strategyId) {
        return rowsByStrategy.getOrDefault(strategyId, List.of());
      }
    };
  }

  private static BounceRow decisionRow(String strategyId) {
    try {
      JsonNode s =
          JSON.readTree(
              "{\"et_date\":\"2026-12-23\",\"symbol\":\"SPY\",\"price\":579.0,"
                  + "\"decision\":\"C\",\"reason\":null,\"expiry\":\"2026-12-31\","
                  + "\"max_contracts\":100}");
      String wfId = "t-staging_paper/s-" + strategyId + "/bounce-session/2026-12-23";
      return new BounceRow(Instant.parse("2026-12-23T20:55:00Z"), "BounceDecision", wfId, s);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  // -----------------------------------------------------------------------
  // Fix 1: openPositions must NOT be called when no bounce strategies exist.
  // -----------------------------------------------------------------------

  @Test
  void noBouncingStrategies_openPositionsNeverCalled() {
    // Before fix 1: openPositions is called at the top of bounce() regardless.
    // After fix 1: openPositions is skipped when findBouncingStrategyIds returns empty.
    BounceService svc = service(List.of(), Map.of());

    svc.bounce("staging_paper", TODAY);

    verify(positionsReader, never()).openPositions(any());
  }

  @Test
  void noBouncingStrategies_emptyStrategiesList() {
    BounceService svc = service(List.of(), Map.of());

    BounceReader.StrategyResult result = svc.bounce("staging_paper", TODAY);

    assertThat(result.strategies()).isEmpty();
  }

  @Test
  void bouncingStrategiesExist_openPositionsCalledExactlyOnce() {
    // openPositions should be called once regardless of the number of bounce strategies.
    when(positionsReader.openPositions("staging_paper")).thenReturn(List.of());
    BounceService svc =
        service(
            List.of("bounce-v1", "bounce-v2"),
            Map.of(
                "bounce-v1", List.of(decisionRow("bounce-v1")),
                "bounce-v2", List.of(decisionRow("bounce-v2"))));

    svc.bounce("staging_paper", TODAY);

    verify(positionsReader).openPositions("staging_paper");
  }

  // -----------------------------------------------------------------------
  // Fix 2: openPositions failure → open_status "unknown" on the strategy entry.
  // -----------------------------------------------------------------------

  @Test
  void openPositionsFails_openStatusIsUnknown() {
    // Before fix 2: failure is swallowed and open_status field does not exist.
    // After fix 2: open_status is "unknown" on each strategy entry when openPositions throws.
    when(positionsReader.openPositions(any()))
        .thenThrow(new RuntimeException("Temporal query timeout"));
    BounceService svc =
        service(List.of("bounce-v1"), Map.of("bounce-v1", List.of(decisionRow("bounce-v1"))));

    BounceReader.StrategyResult result = svc.bounce("staging_paper", TODAY);

    assertThat(result.strategies()).hasSize(1);
    assertThat(result.strategies().get(0).openStatus()).isEqualTo("unknown");
  }

  @Test
  void openPositionsSucceeds_openStatusIsOk() {
    when(positionsReader.openPositions("staging_paper")).thenReturn(List.of());
    BounceService svc =
        service(List.of("bounce-v1"), Map.of("bounce-v1", List.of(decisionRow("bounce-v1"))));

    BounceReader.StrategyResult result = svc.bounce("staging_paper", TODAY);

    assertThat(result.strategies()).hasSize(1);
    assertThat(result.strategies().get(0).openStatus()).isEqualTo("ok");
  }
}
