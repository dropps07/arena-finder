package com.arenafinder.ai.controller;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.arenafinder.ai.service.AiRecommendationService;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

/**
 * Thin controller — all logic lives in AiRecommendationService.
 *
 * NOTE on CORS: there is deliberately no @CrossOrigin here. The old
 * controller allowed every origin ("*"), which is wrong for an
 * authenticated API. Browsers reach this service only through the
 * API Gateway, and CORS is configured there (see api-gateway
 * application.yml). Direct calls to :8085 from a browser are not a
 * supported path.
 */
@RestController
@RequestMapping("/ai")
@RequiredArgsConstructor
@Slf4j
public class AiController {

    private final AiRecommendationService aiService;

    @PostMapping("/chat")
    public Mono<ResponseEntity<ChatResponse>> chat(
            @Valid @RequestBody ChatRequest request,
            // Set by the gateway from the verified JWT (it strips any
            // client-supplied X-User-Id first). Null when the request
            // did not come through the gateway with a token — the AI
            // then treats the user as logged out and never books.
            // Same trust model as the Booking Service: these headers
            // are only trustworthy because the gateway is the single
            // entry point; services must not be exposed publicly.
            @RequestHeader(value = "X-User-Id", required = false) Long userId) {
        log.info("Received AI chat request");
        return aiService.answer(request.getMessage(), userId, request.getSessionId())
                .map(answer -> ResponseEntity.ok(new ChatResponse(answer.text(), answer.fallback())));
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChatRequest {
        @NotBlank(message = "Message is required")
        @Size(max = 1000, message = "Message must be at most 1000 characters")
        private String message;
        /** Stable per-browser-session id so slots survive across turns. Optional for old clients. */
        @Size(max = 64, message = "Session id is too long")
        @Pattern(regexp = "[A-Za-z0-9_-]*", message = "Session id has invalid characters")
        private String sessionId;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ChatResponse {
        private String response;
        /** Kept for compatibility; replies are deterministic now, always true. */
        private boolean fallback;
    }
}
