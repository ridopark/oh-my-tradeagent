package com.ohmytradeagent.tdbff.watchlist;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.Day;
import com.ohmytradeagent.tdbff.watchlist.WatchlistLegOutcomes.LegOutcome;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * {@link WatchlistLegOutcomes#read} against a real Postgres: the WHERE keeps another tenant's and
 * another strategy's rows out (even under this tenant's workflow ids), the window is the ET day
 * rather than the UTC one, and the jsonb subject parses. Gated on {@code RUN_DB_ITS=true} like the
 * other DB-backed ITs; the {@code audit_log} DDL is inlined with only the columns the read touches.
 */
@Testcontainers
@EnabledIfEnvironmentVariable(named = "RUN_DB_ITS", matches = "true")
class WatchlistLegOutcomesIT {

  @Container
  static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

  private static final String WL = "t-staging_paper/s-watchlist-trigger-v1/wl/2026-12-21/";
  private static final String POS =
      "t-staging_paper/s-watchlist-trigger-v1/pos/AAPL  261224C00345000/sig";

  private static Connection conn;
  private static DSLContext dsl;

  @BeforeAll
  static void initDb() throws Exception {
    conn =
        DriverManager.getConnection(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    dsl = DSL.using(conn, SQLDialect.POSTGRES);
    dsl.execute(
        "CREATE TABLE audit_log ("
            + "  id BIGSERIAL PRIMARY KEY,"
            + "  tenant_id VARCHAR(64) NOT NULL,"
            + "  strategy_id VARCHAR(64) NOT NULL,"
            + "  event_id UUID NOT NULL UNIQUE,"
            + "  occurred_at TIMESTAMPTZ NOT NULL,"
            + "  kind VARCHAR(64) NOT NULL,"
            + "  workflow_id VARCHAR(256),"
            + "  subject JSONB NOT NULL)");
  }

  @AfterAll
  static void closeDb() throws Exception {
    if (conn != null) {
      conn.close();
    }
  }

  @Test
  void readsOnlyThisTenantsWatchlistRows_forTheEtDay() {
    String strategy = "watchlist-trigger-v1";
    insert(
        "staging_paper",
        strategy,
        "2026-12-21T14:42:33Z",
        "OrderSubmitted",
        WL + "AAPL/C",
        "{\"qty\":37,\"limit_price\":1.6,\"option_symbol\":\"AAPL  261224C00345000\"}");
    insert(
        "staging_paper",
        strategy,
        "2026-12-21T14:43:41Z",
        "PositionEntered",
        POS,
        "{\"qty\":37,\"entry_premium\":1.59}");
    insert(
        "staging_paper",
        strategy,
        "2026-12-21T14:53:03Z",
        "PartialExitFilled",
        POS,
        "{\"signal_id\":\"flatten-stop_loss\",\"qty_filled\":37,\"avg_fill_price\":1.1}");
    insert("staging_paper", strategy, "2026-12-21T14:53:03Z", "PositionClosed", POS, "{}");
    // Two rejections on one leg, the later one inserted first: the outcome is the later one, so
    // the read must order by time (not insertion) and hand the rows over oldest first.
    insert(
        "staging_paper",
        strategy,
        "2026-12-21T16:00:00Z",
        "TriggerFireRejected",
        WL + "NVDA/C",
        "{\"reason\":\"entry_filter\",\"detail\":\"option_volume_below_min\"}");
    insert(
        "staging_paper",
        strategy,
        "2026-12-21T15:00:00Z",
        "TriggerFireRejected",
        WL + "NVDA/C",
        "{\"reason\":\"confirm_failed\",\"tick\":187.6,\"bid\":187.1,\"ask\":187.2}");
    // Under this tenant's workflow ids, but another tenant's or another strategy's rows.
    insert(
        "other",
        strategy,
        "2026-12-21T15:00:00Z",
        "TriggerFireRejected",
        WL + "MSFT/C",
        "{\"reason\":\"no_option_quote\"}");
    insert(
        "staging_paper",
        "copytrade-v1",
        "2026-12-21T15:00:00Z",
        "TriggerFireRejected",
        WL + "QQQ/P",
        "{\"reason\":\"no_option_quote\"}");
    // 23:59 ET the evening before (already 12-21 in UTC): not this ET day.
    insert(
        "staging_paper",
        strategy,
        "2026-12-21T04:59:00Z",
        "TriggerFireRejected",
        WL + "BE/C",
        "{\"reason\":\"no_option_quote\"}");
    // 23:30 ET (already 12-22 in UTC): still this ET day.
    insert(
        "staging_paper",
        strategy,
        "2026-12-22T04:30:00Z",
        "TriggerCancelled",
        WL + "DELL/C",
        "{\"reason\":\"eod\"}");

    Day day =
        new WatchlistLegOutcomes(dsl, new ObjectMapper())
            .read("staging_paper", LocalDate.of(2026, 12, 21));

    assertThat(day.legs().keySet()).containsExactlyInAnyOrder("AAPL/C", "NVDA/C", "DELL/C");
    assertThat(day.legs().get("NVDA/C").reason()).isEqualTo("entry_filter");
    assertThat(day.legs().get("DELL/C").state()).isEqualTo("cancelled");
    LegOutcome aapl = day.legs().get("AAPL/C");
    assertThat(aapl.state()).isEqualTo("closed");
    assertThat(aapl.qty()).isEqualTo(37L);
    assertThat(aapl.exits()).singleElement().extracting(e -> e.rule()).isEqualTo("stop_loss");
    assertThat(aapl.resultPct()).isEqualByComparingTo("-30.82");
  }

  private static void insert(
      String tenant,
      String strategy,
      String occurredAtIso,
      String kind,
      String workflowId,
      String subject) {
    dsl.execute(
        "INSERT INTO audit_log (tenant_id, strategy_id, event_id, occurred_at, kind, workflow_id,"
            + " subject) VALUES (?, ?, ?, ?::timestamptz, ?, ?, ?::jsonb)",
        tenant,
        strategy,
        UUID.randomUUID(),
        occurredAtIso,
        kind,
        workflowId,
        subject);
  }
}
