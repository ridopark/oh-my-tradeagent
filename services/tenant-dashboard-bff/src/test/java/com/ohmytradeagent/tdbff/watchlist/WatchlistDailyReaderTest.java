package com.ohmytradeagent.tdbff.watchlist;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.DatedIdeas;
import com.ohmytradeagent.tdbff.watchlist.WatchlistDailyReader.Idea;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicReference;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.JSONB;
import org.jooq.Record2;
import org.jooq.Result;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.tools.jdbc.MockConnection;
import org.jooq.tools.jdbc.MockResult;
import org.junit.jupiter.api.Test;

class WatchlistDailyReaderTest {

  private final WatchlistDailyReader reader =
      new WatchlistDailyReader(mock(DSLContext.class), new ObjectMapper());

  /**
   * The WIRE CONTRACT with the orchestrator's WatchlistDailyRepository.Idea, which serializes the
   * strike as the parsed STRING and the level as a number. The two records must be edited together;
   * WatchlistDailyRepositoryTest pins the producing side's mapping.
   */
  @Test
  void parse_readsTheExactShapeTheOrchestratorRecords() {
    assertThat(
            reader.parse(
                "[{\"ticker\":\"NVDA\",\"right\":\"C\",\"strike\":\"185\","
                    + "\"direction\":\"ABOVE\",\"level\":181.00}]"))
        .containsExactly(
            new Idea("NVDA", "C", new BigDecimal("185"), "ABOVE", new BigDecimal("181.00")));
  }

  @Test
  void parse_unrecognisedShape_throws_soTheRouteAnswersUnavailable() {
    assertThatThrownBy(() -> reader.parse("{\"not\":\"a list\"}"))
        .isInstanceOf(IllegalStateException.class);
  }

  private static final String NVDA_JSON =
      "[{\"ticker\":\"NVDA\",\"right\":\"C\",\"strike\":\"185\","
          + "\"direction\":\"ABOVE\",\"level\":181.00}]";

  /**
   * A reader over jOOQ's mock JDBC answering one (etDate, ideas) row, or none when etDate is null.
   */
  private static WatchlistDailyReader readerAnswering(
      LocalDate etDate,
      String ideas,
      AtomicReference<String> sql,
      AtomicReference<Object[]> binds) {
    return new WatchlistDailyReader(
        DSL.using(
            new MockConnection(
                ctx -> {
                  sql.set(ctx.sql());
                  binds.set(ctx.bindings());
                  DSLContext create = DSL.using(SQLDialect.POSTGRES);
                  Field<LocalDate> d = DSL.field("et_date", LocalDate.class);
                  Field<JSONB> i = DSL.field("ideas", JSONB.class);
                  Result<Record2<LocalDate, JSONB>> r = create.newResult(d, i);
                  if (etDate != null) {
                    Record2<LocalDate, JSONB> rec = create.newRecord(d, i);
                    rec.value1(etDate);
                    rec.value2(JSONB.valueOf(ideas));
                    r.add(rec);
                  }
                  return new MockResult[] {new MockResult(r.size(), r)};
                }),
            SQLDialect.POSTGRES),
        new ObjectMapper());
  }

  @Test
  void replicaOnOrBefore_readsTodaysRowOrTheLatestEarlierOne() {
    AtomicReference<String> sql = new AtomicReference<>();
    AtomicReference<Object[]> binds = new AtomicReference<>();
    LocalDate day = LocalDate.of(2026, 10, 15);

    DatedIdeas out = readerAnswering(day, NVDA_JSON, sql, binds).replicaOnOrBefore(day);

    assertThat(out.etDate()).isEqualTo(day);
    // The mock JDBC round-trip re-renders the JSON, so the level is compared by value.
    assertThat(out.ideas()).singleElement().extracting(Idea::ticker).isEqualTo("NVDA");
    assertThat(out.ideas().get(0).level()).isEqualByComparingTo("181.00");
    // On or before the day, newest first, one row: today's list, else the last earlier one.
    assertThat(sql.get())
        .contains("watchlist_replica_daily")
        .contains("et_date <= cast(? as date)")
        .contains("order by et_date desc")
        .contains("fetch next ? rows only");
    assertThat(binds.get()[0]).isEqualTo(java.sql.Date.valueOf(day));
  }

  @Test
  void replicaOnOrBefore_earlierRow_keepsItsDate() {
    LocalDate day = LocalDate.of(2026, 10, 17);

    DatedIdeas out =
        readerAnswering(
                day.minusDays(2), NVDA_JSON, new AtomicReference<>(), new AtomicReference<>())
            .replicaOnOrBefore(day);

    assertThat(out.etDate()).isEqualTo(day.minusDays(2));
  }

  @Test
  void replicaOnOrBefore_noRow_isNull() {
    assertThat(
            readerAnswering(null, null, new AtomicReference<>(), new AtomicReference<>())
                .replicaOnOrBefore(LocalDate.of(2026, 10, 15)))
        .isNull();
  }

  @Test
  void replicaOnOrBefore_databaseError_throws_forTheCallerToDegrade() {
    WatchlistDailyReader failing =
        new WatchlistDailyReader(
            DSL.using(
                new MockConnection(
                    ctx -> {
                      throw new SQLException("relation \"watchlist_replica_daily\" does not exist");
                    }),
                SQLDialect.POSTGRES),
            new ObjectMapper());

    assertThatThrownBy(() -> failing.replicaOnOrBefore(LocalDate.of(2026, 10, 15)))
        .isInstanceOf(RuntimeException.class);
  }
}
