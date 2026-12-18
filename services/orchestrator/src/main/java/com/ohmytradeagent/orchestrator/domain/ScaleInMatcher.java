package com.ohmytradeagent.orchestrator.domain;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Detects a reduced-entry cue in the free-form tail of a copytrade BTO signal (the text after the
 * parsed BTO grammar plus the message's follow-on lines — e.g. "risky, scaling in"). When the
 * author signals they are entering small and will add later ("scaling in" / "scale in" / "starter"
 * / "small size" / "half size"), or flags an all-or-nothing trade ("yolo" / "0 or hero" / "risky
 * lotto" / "high risk lotto" / "lotto lotto"), the copytrade sizing path reduces the initial entry
 * by a configured fraction (see {@link
 * Sizing#computeContracts(com.ohmytradeagent.contract.CopytradeSignalPayload,
 * com.ohmytradeagent.contract.StrategyConfig, java.math.BigDecimal, java.math.BigDecimal)}).
 *
 * <p>Pure and deterministic — no I/O, no clock, no randomness — so it is safe to call from workflow
 * code. Mirrors the style of {@link Sizing} and {@link KeywordPartialMatcher}. The tail is
 * normalised the way the sidecar's de-risk cue is (lower-cased, the word "zero" read as "0", every
 * run of punctuation or whitespace read as one space), so "Zero-or-Hero!" and "0 or hero" compare
 * equal. A cue must start on a word boundary ("$10 or hero" is not "0 or hero"). The FIRST cue
 * phrase (in vocabulary order) present in the tail is returned. Null / blank tail → empty.
 */
public final class ScaleInMatcher {

  /**
   * The reduced-entry cue vocabulary, in normalised form: five scale-in phrases, then the
   * all-or-nothing phrases the operator wants sized down the same way. "zero or hero" normalises to
   * "0 or hero". "risky" and a bare "lotto" are intentionally NOT cues: "risky" is on about half of
   * all entries, and "lotto" also appears in passing mentions of the lotto channel. Order is the
   * match precedence.
   */
  private static final List<String> PHRASES =
      List.of(
          "scaling in",
          "scale in",
          "starter",
          "small size",
          "half size",
          "yolo",
          "0 or hero",
          "risky lotto",
          "high risk lotto",
          "lotto lotto");

  private static final Pattern ZERO_WORD = Pattern.compile("\\bzero\\b");
  private static final Pattern NON_ALPHANUMERIC_RUN = Pattern.compile("[^a-z0-9]+");

  private ScaleInMatcher() {}

  /**
   * @param tail free-form trailing text of a BTO signal
   * @return the first matched cue phrase (normalised) contained in {@code tail}, or empty when the
   *     tail is null/blank or contains no cue.
   */
  public static Optional<String> match(String tail) {
    if (tail == null || tail.isBlank()) {
      return Optional.empty();
    }
    // Leading space on both sides makes contains() a word-boundary match at the cue's start.
    String normalized = " " + normalize(tail);
    for (String phrase : PHRASES) {
      if (normalized.contains(" " + phrase)) {
        return Optional.of(phrase);
      }
    }
    return Optional.empty();
  }

  private static String normalize(String tail) {
    String zeroAsDigit = ZERO_WORD.matcher(tail.toLowerCase(Locale.ROOT)).replaceAll("0");
    return NON_ALPHANUMERIC_RUN.matcher(zeroAsDigit).replaceAll(" ").strip();
  }
}
