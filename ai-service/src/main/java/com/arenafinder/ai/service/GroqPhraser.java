package com.arenafinder.ai.service;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.client.WebClient;

import com.fasterxml.jackson.databind.JsonNode;

import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Optional Groq phrasing for SEARCH replies only. Booking, policy,
 * confirmation and slot state are always deterministic — an LLM
 * never decides what gets booked or what the refund policy says.
 *
 * The deterministic reply is the source of truth: Groq may only
 * rephrase it, and the result is accepted only if every number in
 * the original (prices, ratings, counts) survives verbatim, the
 * text is plain (no markdown/emoji after cleanReply), and it is
 * not wildly longer. Any failure, timeout or missing key falls
 * back to the deterministic reply unchanged.
 */
@Slf4j
class GroqPhraser {

    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    private final WebClient client;
    private final String apiKey;
    private final String model;

    GroqPhraser(WebClient.Builder builder, String apiKey, String model) {
        this.client = builder.baseUrl("https://api.groq.com/openai/v1").build();
        this.apiKey = apiKey;
        this.model = model == null || model.isBlank() ? "openai/gpt-oss-20b" : model;
    }

    /** Test constructor with a stubbed client. */
    GroqPhraser(WebClient client, String apiKey, String model) {
        this.client = client;
        this.apiKey = apiKey;
        this.model = model;
    }

    boolean enabled() {
        return apiKey != null && !apiKey.isBlank();
    }

    Mono<Optional<String>> phrase(String userMessage, String deterministicReply) {
        if (!enabled() || deterministicReply == null || deterministicReply.isBlank()) {
            return Mono.just(Optional.empty());
        }
        Map<String, Object> body = Map.of(
                "model", model,
                "temperature", 0.2,
                "messages", List.of(
                        Map.of("role", "system", "content",
                                "Rephrase the assistant reply in a friendly, natural tone. "
                                + "Plain text only: no markdown, no emoji, no tables. "
                                + "Keep every arena name, price, rating and number exactly "
                                + "as written. Do not add facts, venues or promises. "
                                + "Keep the numbered list structure."),
                        Map.of("role", "user", "content",
                                "User asked: " + userMessage
                                + "\n\nReply to rephrase:\n" + deterministicReply)));
        return client.post()
                .uri("/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + apiKey)
                .bodyValue(body)
                .retrieve()
                .bodyToMono(JsonNode.class)
                .timeout(TIMEOUT)
                .map(json -> json.path("choices").path(0).path("message")
                        .path("content").asText(""))
                .map(text -> validate(deterministicReply, text))
                .onErrorResume(e -> {
                    log.warn("Groq phrasing failed, deterministic reply used: {}",
                            e.getMessage());
                    return Mono.just(Optional.empty());
                });
    }

    /** Accept only if all original numbers survive and length is sane. */
    static Optional<String> validate(String original, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return Optional.empty();
        }
        String cleaned = ReplyFormatter.cleanReply(candidate.trim());
        if (cleaned.length() > original.length() * 2 + 200) {
            return Optional.empty();
        }
        Matcher numbers = NUMBER.matcher(original);
        while (numbers.find()) {
            if (!cleaned.contains(numbers.group())) {
                return Optional.empty();
            }
        }
        return Optional.of(cleaned);
    }
}
