package com.ohmytradeagent.orchestrator.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ScaleInMatcherTest {

  @ParameterizedTest
  @ValueSource(strings = {"scaling in", "scale in", "starter", "small size", "half size"})
  void eachCuePhrase_matches(String phrase) {
    assertThat(ScaleInMatcher.match(phrase)).contains(phrase);
  }

  @ParameterizedTest
  @ValueSource(strings = {"yolo", "0 or hero", "risky lotto", "high risk lotto", "lotto lotto"})
  void eachHighRiskCuePhrase_matches(String phrase) {
    assertThat(ScaleInMatcher.match(phrase)).contains(phrase);
  }

  @Test
  void yoloTail_matchesYolo() {
    // 2026-12-17: "BTO NVDA 12/21 145c @ 1.12 yolo" entered full size (75 on prod_real). The
    // operator wants an all-or-nothing entry sized like a scale-in.
    assertThat(ScaleInMatcher.match("YOLO")).contains("yolo");
    assertThat(ScaleInMatcher.match("yolo 0 or hero, will add more")).contains("yolo");
    assertThat(ScaleInMatcher.match("yolo time, 0 or hero")).contains("yolo");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "zero or hero",
        "Zero-or-Hero!",
        "0-or-hero",
        "0  or   hero",
        "0/hero? no: 0 or hero.",
        "high risk lotto, expires tomorrow. 0 or hero"
      })
  void zeroOrHeroSpellings_matchZeroOrHero(String tail) {
    // Spelling is normalised the way the sidecar's de-risk cue is: "zero" reads as "0" and any run
    // of punctuation or spaces as one space.
    assertThat(ScaleInMatcher.match(tail)).contains("0 or hero");
  }

  @ParameterizedTest
  @ValueSource(strings = {"risky lotto", "trying again risky lotto", "Risky, lotto."})
  void riskyLotto_matches(String tail) {
    assertThat(ScaleInMatcher.match(tail)).contains("risky lotto");
  }

  @Test
  void highRiskLotto_andLottoLotto_match() {
    assertThat(ScaleInMatcher.match("high-risk lotto")).contains("high risk lotto");
    assertThat(ScaleInMatcher.match("lotto lotto GOOGL over 100% so trying another"))
        .contains("lotto lotto");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "risky add on top of lotto alert but looking for momentum",
        "lots of swings in lotto alerts paying big",
        "swinging these for a lotto",
        "$10 or hero",
        "risky"
      })
  void passingLottoMention_orLookalike_doesNotMatch(String tail) {
    assertThat(ScaleInMatcher.match(tail)).isEmpty();
  }

  @Test
  void hyphenatedScaleInCue_matches() {
    assertThat(ScaleInMatcher.match("risky - scaling-in")).contains("scaling in");
  }

  @Test
  void caseInsensitive_matchesAndReportsLowerCasedPhrase() {
    assertThat(ScaleInMatcher.match("Scaling In on this")).contains("scaling in");
  }

  @Test
  void incidentTail_riskyScalingIn_matchesScalingIn() {
    // Live incident: "BTO SPY 8/04 725p @ 3.09 risky, scaling in." — the tail after the grammar is
    // "risky, scaling in" and must resolve to the "scaling in" cue (NOT "risky", which is not a
    // cue).
    assertThat(ScaleInMatcher.match("risky, scaling in")).contains("scaling in");
  }

  @ParameterizedTest
  @ValueSource(strings = {"risky", "taking a shot", "adding here", "full send"})
  void nonCueTail_doesNotMatch(String tail) {
    assertThat(ScaleInMatcher.match(tail)).isEmpty();
  }

  @Test
  void nullTail_doesNotMatch() {
    assertThat(ScaleInMatcher.match(null)).isEmpty();
  }

  @Test
  void blankTail_doesNotMatch() {
    assertThat(ScaleInMatcher.match("   ")).isEmpty();
    assertThat(ScaleInMatcher.match("")).isEmpty();
  }

  @Test
  void firstCuePhraseInVocabularyOrderWins() {
    // "scaling in" precedes "starter" in the phrase list; a tail with both reports the first.
    Optional<String> m = ScaleInMatcher.match("starter, scaling in");
    assertThat(m).contains("scaling in");
  }
}
