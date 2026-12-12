package hw5;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Single source of truth for cell-value normalisation. It is applied identically
 * at indexing time and at query time, so a value matches iff its normalised forms
 * are equal.
 *
 * Chain: Unicode NFKC -> collapse any whitespace run into one space -> trim -> lower-case.
 * An empty result means "null" (no value).
 *
 * This is the equivalent of a KeywordAnalyzer (the whole cell is ONE term, no
 * tokenisation, no stemming, no stop words) followed by case/Unicode/whitespace folding.
 */
public final class ValueNormalizer {
    private static final Pattern WS = Pattern.compile("[\\s\\p{Z}]+");

    private ValueNormalizer() {}

    /** @return the normalised value, or null if the input is null/blank. */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String s = Normalizer.normalize(raw, Normalizer.Form.NFKC);
        s = WS.matcher(s).replaceAll(" ").trim();
        if (s.isEmpty()) return null;
        return s.toLowerCase(Locale.ROOT);
    }
}
