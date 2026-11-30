package com.landvoigtit.ai.knowledge;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarkdownSectionScorerTest {

    @Test
    void testGermanUmlautNormalizationMatchesAsciiTransliteration() {
        final Set<String> queryTokens = MarkdownSectionScorer.tokenizeQuery("Wie sind Ihre Öffnungszeiten in der Straße?");
        final double score = MarkdownSectionScorer.scoreSection(
                queryTokens,
                "kontakt.md",
                "Oeffnungszeiten",
                "Unsere Oeffnungszeiten sind Montag bis Freitag in der Hauptstrasse 12."
        );

        assertTrue(score > 3.0, "Expected umlaut-normalized heading and body match, got " + score);
    }

    @Test
    void testStopWordOnlyGreetingReturnsZeroScore() {
        final Set<String> queryTokens = MarkdownSectionScorer.tokenizeQuery("Guten Tag, hallo, bitte danke!");
        assertTrue(queryTokens.isEmpty());

        final double score = MarkdownSectionScorer.scoreSection(
                queryTokens,
                "faq.md",
                "Preise",
                "Unsere Preise starten bei 99 Euro."
        );
        assertEquals(0.0, score);
    }

    @Test
    void testHeadingMatchOutranksBodyOnlyMatch() {
        final Set<String> queryTokens = MarkdownSectionScorer.tokenizeQuery("Supportzeiten");
        final double headingScore = MarkdownSectionScorer.scoreSection(
                queryTokens,
                "service.md",
                "Supportzeiten",
                "Erreichbar von 8 bis 18 Uhr."
        );
        final double bodyScore = MarkdownSectionScorer.scoreSection(
                queryTokens,
                "service.md",
                "Allgemeines",
                "Unsere Supportzeiten sind von 8 bis 18 Uhr."
        );

        assertTrue(headingScore > bodyScore, "Heading match should score higher than body-only match");
    }

    @Test
    void testGermanCompoundPartialMatchScoresPositively() {
        final Set<String> queryTokens = MarkdownSectionScorer.tokenizeQuery("Wo ist Ihr Standort?");
        final double score = MarkdownSectionScorer.scoreSection(
                queryTokens,
                "firma.md",
                "Firmenstandorte",
                "Unser Hauptbuero befindet sich in Wien."
        );

        assertTrue(score >= 1.0, "Expected compound heading match to pass threshold, got " + score);
    }
}
