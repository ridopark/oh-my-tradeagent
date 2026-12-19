package com.ohmytradeagent.orchestrator.activities;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class EntryUniverseActivitiesImplTest {

  @Test
  void packagedList_knowsFundsAndLargeCompanies_andRejectsUnlistedTickers() {
    EntryUniverseActivitiesImpl impl = new EntryUniverseActivitiesImpl();
    assertThat(impl.isLargeCap("SPY")).isTrue();
    assertThat(impl.isLargeCap("nvda ")).isTrue();
    assertThat(impl.isLargeCap("RDDT")).isFalse();
    assertThat(impl.isLargeCap("NOT_A_TICKER")).isFalse();
    assertThat(impl.isLargeCap(null)).isFalse();
  }

  @Test
  void missingFile_isAnEmptyList_notAnError() {
    assertThat(EntryUniverseActivitiesImpl.load("/no-such-list.txt")).isEmpty();
  }

  @Test
  void commentsAndBlankLines_areNotTickers() {
    assertThat(EntryUniverseActivitiesImpl.load(EntryUniverseActivitiesImpl.RESOURCE))
        .noneMatch(t -> t.startsWith("#") || t.isBlank() || t.contains(" "));
  }
}
