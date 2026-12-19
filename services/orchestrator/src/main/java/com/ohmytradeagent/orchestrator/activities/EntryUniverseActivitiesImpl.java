package com.ohmytradeagent.orchestrator.activities;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Reads {@code large-cap-tickers.txt} (one ticker per line, {@code #} comments) once. */
@Component
public class EntryUniverseActivitiesImpl implements EntryUniverseActivities {

  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(EntryUniverseActivitiesImpl.class);

  static final String RESOURCE = "/large-cap-tickers.txt";

  private volatile Set<String> largeCaps;

  @Override
  public boolean isLargeCap(String ticker) {
    Set<String> set = largeCaps;
    if (set == null) {
      set = load(RESOURCE);
      largeCaps = set;
    }
    return ticker != null && set.contains(ticker.trim().toUpperCase(Locale.ROOT));
  }

  static Set<String> load(String resource) {
    try (InputStream in = EntryUniverseActivitiesImpl.class.getResourceAsStream(resource)) {
      if (in == null) {
        // An image built without the file must not hold every trigger in activity retry: with no
        // list nothing is large, so each entry is skipped and audited as not_large_cap.
        log.error(
            "classpath resource {} is missing: every ticker will be treated as not large",
            resource);
        return Set.of();
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8)
          .lines()
          .map(String::trim)
          .filter(l -> !l.isEmpty() && !l.startsWith("#"))
          .map(l -> l.toUpperCase(Locale.ROOT))
          .collect(Collectors.toUnmodifiableSet());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
