package com.landvoigtit.ai.knowledge;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure, deterministic lexical scorer for Markdown sections with German-friendly normalization.
 */
public final class MarkdownSectionScorer {

    private static final double HEADING_WEIGHT = 3.0;
    private static final double BODY_WEIGHT = 1.0;
    private static final double PARTIAL_MATCH_FACTOR = 0.6;
    private static final int MIN_PARTIAL_TOKEN_LENGTH = 4;
    private static final int LENGTH_NORM_BASELINE_TOKENS = 150;

    private static final Set<String> STOP_WORDS = Set.of(
            // German stop words (umlauts normalized)
            "der", "die", "das", "den", "dem", "des", "ein", "eine", "einem", "einen", "einer", "eines",
            "und", "oder", "aber", "auch", "noch", "nur", "schon", "sehr", "mehr", "viel",
            "ich", "du", "er", "sie", "es", "wir", "ihr", "ihnen", "euch", "uns", "mich", "mir", "dich", "dir",
            "mein", "meine", "dein", "deine", "sein", "seine", "unser", "unsere", "euer", "ihre",
            "ist", "sind", "war", "waren", "bin", "bist", "seid", "wird", "werden", "wurde", "wurden",
            "hat", "haben", "hatte", "hatten", "kann", "koennen", "konnte", "muss", "muessen", "soll", "sollen",
            "will", "wollen", "moechte", "moechten", "darf", "duerfen", "bitte", "danke", "hallo", "guten", "tag",
            "nicht", "kein", "keine", "keinen", "keinem", "mit", "von", "vom", "zu", "zum", "zur", "fuer", "auf",
            "aus", "bei", "beim", "nach", "ueber", "unter", "vor", "hinter", "zwischen", "durch", "ohne", "gegen",
            "in", "im", "an", "am", "um", "als", "wie", "was", "wer", "wo", "wann", "warum", "welche", "welcher",
            "welches", "hier", "dort", "da", "so", "dann", "wenn", "weil", "dass", "ob", "ja", "nein", "mal",
            "sich", "man", "alle", "alles", "dies", "diese", "dieser", "dieses", "etwas", "nochmal", "gerne",
            // English stop words (excluding words already listed above, e.g. "was")
            "the", "and", "for", "that", "this", "with", "from", "are", "were", "have", "has", "had",
            "not", "but", "you", "your", "can", "could", "would", "should", "what", "where", "when", "why",
            "how", "who", "which", "there", "here", "hello", "thanks", "thank", "please", "yes"
    );

    private MarkdownSectionScorer() {}

    /**
     * Normalizes and tokenizes a caller transcript into distinct searchable terms.
     */
    public static Set<String> tokenizeQuery(final String query) {
        if (query == null || query.isBlank()) {
            return Set.of();
        }
        final Set<String> tokens = new LinkedHashSet<>();
        extractTokens(query, token -> {
            if (!STOP_WORDS.contains(token)) {
                tokens.add(token);
            }
        });
        return Set.copyOf(tokens);
    }

    /**
     * Scores a Markdown section against pre-tokenized query terms.
     */
    public static double scoreSection(
            final Set<String> queryTokens,
            final String sourceFile,
            final String headingPath,
            final String content) {
        if (queryTokens == null || queryTokens.isEmpty()) {
            return 0.0;
        }

        final Map<String, Integer> headingCounts = countTokens(sourceFile + " " + headingPath);
        final Map<String, Integer> bodyCounts = countTokens(content);
        final int totalBodyTokens = bodyCounts.values().stream().mapToInt(Integer::intValue).sum();

        double rawScore = 0.0;
        int matchedTerms = 0;

        for (final String queryTerm : queryTokens) {
            final double headingSignal = matchSignal(queryTerm, headingCounts) * HEADING_WEIGHT;
            final double bodySignal = matchSignal(queryTerm, bodyCounts) * BODY_WEIGHT;
            final double termScore = headingSignal + bodySignal;
            if (termScore > 0.0) {
                rawScore += termScore;
                matchedTerms++;
            }
        }

        if (matchedTerms == 0) {
            return 0.0;
        }

        final double coverageBoost = 1.0 + 0.25 * (matchedTerms - 1);
        final double excessTokens = Math.max(0, totalBodyTokens - LENGTH_NORM_BASELINE_TOKENS);
        final double lengthNorm = 1.0 / (1.0 + Math.log1p(excessTokens / (double) LENGTH_NORM_BASELINE_TOKENS));
        return rawScore * coverageBoost * lengthNorm;
    }

    private static double matchSignal(final String queryTerm, final Map<String, Integer> tokenCounts) {
        final Integer exactCount = tokenCounts.get(queryTerm);
        if (exactCount != null && exactCount > 0) {
            return saturate(exactCount);
        }
        if (queryTerm.length() < MIN_PARTIAL_TOKEN_LENGTH) {
            return 0.0;
        }
        int partialHits = 0;
        for (final Map.Entry<String, Integer> entry : tokenCounts.entrySet()) {
            final String candidate = entry.getKey();
            if (candidate.length() >= MIN_PARTIAL_TOKEN_LENGTH
                    && (candidate.contains(queryTerm) || queryTerm.contains(candidate))) {
                partialHits += entry.getValue();
            }
        }
        return partialHits > 0 ? saturate(partialHits) * PARTIAL_MATCH_FACTOR : 0.0;
    }

    private static double saturate(final int frequency) {
        return (2.0 * frequency) / (frequency + 1.0);
    }

    private static Map<String, Integer> countTokens(final String text) {
        final Map<String, Integer> counts = new HashMap<>();
        if (text == null || text.isBlank()) {
            return counts;
        }
        extractTokens(text, token -> {
            if (!STOP_WORDS.contains(token)) {
                counts.merge(token, 1, Integer::sum);
            }
        });
        return counts;
    }

    static String normalizeGermanText(final String input) {
        final String lower = input.toLowerCase(Locale.ROOT);
        final StringBuilder out = new StringBuilder(lower.length() + 8);
        for (int i = 0; i < lower.length(); i++) {
            final char c = lower.charAt(i);
            switch (c) {
                case 'ä' -> out.append("ae");
                case 'ö' -> out.append("oe");
                case 'ü' -> out.append("ue");
                case 'ß' -> out.append("ss");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static void extractTokens(final String rawText, final java.util.function.Consumer<String> consumer) {
        final String normalized = normalizeGermanText(rawText);
        final StringBuilder current = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            final char c = normalized.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                current.append(c);
            } else if (current.length() >= 2) {
                consumer.accept(current.toString());
                current.setLength(0);
            } else {
                current.setLength(0);
            }
        }
        if (current.length() >= 2) {
            consumer.accept(current.toString());
        }
    }
}
