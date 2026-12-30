package com.ohmytradeagent.tdbff.positions;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.Record;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockDataProvider;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

/** Counts per contract, not per post: every leg of a watchlist shares one entry signal id. */
class PositionLifecycleReaderTest {

  private static final String POST = "chat-messages-1:0";
  private static final String QQQ =
      "t-staging_paper/s-watchlist-trigger-v1/pos/QQQ   261231P00673000/" + POST;
  private static final String SPY =
      "t-staging_paper/s-watchlist-trigger-v1/pos/SPY   261231P00733000/" + POST;

  private static PositionLifecycleReader reader(MockDataProvider provider) {
    return new PositionLifecycleReader(
        DSL.using(new MockConnection(provider), SQLDialect.POSTGRES));
  }

  private static MockResult[] rows(Object[]... rows) {
    DSLContext create = DSL.using(SQLDialect.POSTGRES);
    Field<?>[] fields = {
      DSL.field("correlation_id", String.class),
      DSL.field("occ", String.class),
      DSL.field("entered", Long.class),
      DSL.field("exited", Long.class),
      DSL.field("proceeds", BigDecimal.class),
      DSL.field("entered_at", OffsetDateTime.class)
    };
    Result<Record> result = create.newResult(fields);
    for (Object[] row : rows) {
      Record rec = create.newRecord(fields);
      rec.fromArray(row);
      result.add(rec);
    }
    return new MockResult[] {new MockResult(result.size(), result)};
  }

  @Test
  void eachLegOfOnePostGetsItsOwnCountsAndSales() {
    // 2026-12-30: 25 MSFT (sold at 1.04) + 14 QQQ + 18 SPY were shown as "57" on both open rows.
    AtomicReference<String> sql = new AtomicReference<>();
    AtomicReference<Object[]> binds = new AtomicReference<>();
    Map<String, PositionLifecycleReader.Lifecycle> out =
        reader(
                ctx -> {
                  sql.set(ctx.sql());
                  binds.set(ctx.bindings());
                  return rows(
                      new Object[] {
                        POST, "MSFT261231C00470000", 25L, 25L, new BigDecimal("26.00"), null
                      },
                      new Object[] {POST, "QQQ261231P00673000", 14L, 0L, BigDecimal.ZERO, null},
                      new Object[] {POST, "SPY261231P00733000", 18L, 0L, BigDecimal.ZERO, null});
                })
            .lifecycleByWorkflowId("staging_paper", List.of(QQQ, SPY));

    assertThat(out).containsOnlyKeys(QQQ, SPY);
    assertThat(out.get(QQQ).enteredQty()).isEqualTo(14);
    assertThat(out.get(SPY).enteredQty()).isEqualTo(18);
    assertThat(out.values()).allSatisfy(l -> assertThat(l.exitedQty()).isZero());
    assertThat(sql.get()).contains("tenant_id = ?").contains("GROUP BY 1, 2");
    assertThat(binds.get()[0]).isEqualTo("staging_paper");
  }

  @Test
  void aReadFailureDegradesToEmpty() {
    assertThat(
            reader(
                    ctx -> {
                      throw new SQLException("boom", "42501");
                    })
                .lifecycleByWorkflowId("staging_paper", List.of(QQQ)))
        .isEmpty();
  }
}
