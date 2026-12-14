package com.arenafinder.ai.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

@DisplayName("GroqPhraser validation")
class GroqPhraserTest {

    private static final String ORIGINAL =
            "Here is what I found:\n\n1. NXT Gen Arena - ₹700/hr, rated 4.5 (120 reviews)";

    @Test
    void validate_numbersPreserved_accepted() {
        assertThat(GroqPhraser.validate(ORIGINAL,
                "Good news!\n\n1. NXT Gen Arena - ₹700/hr, rated 4.5 (120 reviews)"))
                .isPresent();
    }

    @Test
    void validate_priceChanged_rejected() {
        assertThat(GroqPhraser.validate(ORIGINAL,
                "1. NXT Gen Arena - ₹650/hr, rated 4.5 (120 reviews)"))
                .isEmpty();
    }

    @Test
    void validate_markdownStripped() {
        var result = GroqPhraser.validate(ORIGINAL,
                "**1. NXT Gen Arena** - ₹700/hr, rated 4.5 (120 reviews)");
        assertThat(result).isPresent();
        assertThat(result.get()).doesNotContain("**");
    }

    @Test
    void disabledWithoutKey_returnsEmpty() {
        GroqPhraser phraser = new GroqPhraser(WebClient.builder(), "", "openai/gpt-oss-20b");
        assertThat(phraser.enabled()).isFalse();
        assertThat(phraser.phrase("hi", ORIGINAL).block()).isEmpty();
    }
}
