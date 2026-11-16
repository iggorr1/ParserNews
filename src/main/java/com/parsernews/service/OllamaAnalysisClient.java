package com.parsernews.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.parsernews.persistence.AiReviewConfidence;
import com.parsernews.persistence.AiReviewVerdict;
import com.parsernews.persistence.ManualReviewReason;
import com.parsernews.persistence.ManualReviewStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Deal review against a locally hosted Ollama model, used when OpenAI cannot answer.
 *
 * <p>It asks for the same JSON structure as the OpenAI client ({@link AiReviewSchemas}) through
 * Ollama's {@code format} field, which constrains generation to the schema. The model it uses is
 * its own ({@code ollama.model}); the {@code model} and {@code apiKey} arguments belong to the
 * OpenAI call and are ignored here.
 *
 * <p>Every review it produces carries the {@code AI_ENGINE_LOCAL_FALLBACK} risk flag, so an alert
 * judged by the weaker local model is never mistaken for an OpenAI verdict.
 */
@Service
public class OllamaAnalysisClient implements OpenAiAnalysisClient {
    static final String FALLBACK_FLAG = "AI_ENGINE_LOCAL_FALLBACK";

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String model;
    private final boolean enabled;

    public OllamaAnalysisClient(
            RestClient.Builder restClientBuilder,
            ObjectMapper objectMapper,
            @Value("${ollama.base-url:http://localhost:11434}") String baseUrl,
            @Value("${ollama.model:qwen2.5:7b}") String model,
            @Value("${ollama.fallback-enabled:true}") boolean enabled,
            @Value("${ollama.connect-timeout-seconds:5}") long connectTimeoutSeconds,
            @Value("${ollama.read-timeout-seconds:180}") long readTimeoutSeconds
    ) {
        // A local 7B model on a consumer GPU needs far longer than OpenAI for a constrained JSON
        // answer (the nightly audit measures ~25s per article), so the read timeout is generous —
        // but still bounded, because the dispatch loop holds a run guard while it waits.
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(Duration.ofSeconds(connectTimeoutSeconds))
                .withReadTimeout(Duration.ofSeconds(readTimeoutSeconds));
        this.restClient = restClientBuilder
                .baseUrl(baseUrl)
                .requestFactory(ClientHttpRequestFactoryBuilder.detect().build(settings))
                .build();
        this.objectMapper = objectMapper;
        this.model = model;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String model() {
        return model;
    }

    @Override
    public AiReviewResult reviewDealGroup(String openAiModel, String apiKey, String prompt, String input) {
        String json = chat(prompt, input, AiReviewSchemas.reviewSchema());
        try {
            StructuredReview r = objectMapper.readValue(json, StructuredReview.class);
            List<String> flags = new ArrayList<>(r.riskFlags() == null ? List.of() : r.riskFlags());
            flags.add(FALLBACK_FLAG);
            return new AiReviewResult(
                    r.verdict(),
                    r.confidence(),
                    r.tradablePublicTarget(),
                    r.suggestedReviewStatus(),
                    r.suggestedReviewReason(),
                    r.reason(),
                    flags,
                    json,
                    r.offerPricePerShare(),
                    r.targetCompany(),
                    r.acquirerCompany()
            );
        } catch (Exception exception) {
            throw new IllegalStateException(
                    "Ollama review response could not be parsed: " + safeMessage(exception), exception);
        }
    }

    @Override
    public PriceVerificationResult verifyOfferPrice(
            String openAiModel,
            String apiKey,
            String evidence,
            java.math.BigDecimal candidatePrice,
            String targetCompany
    ) {
        String input = AiReviewSchemas.priceVerifierInput(targetCompany, candidatePrice, evidence);
        String json = chat(AiReviewSchemas.priceVerifierPrompt(), input, AiReviewSchemas.priceVerifierSchema());
        try {
            PriceVerification v = objectMapper.readValue(json, PriceVerification.class);
            return new PriceVerificationResult(
                    v.status(), v.verifiedPrice(), v.currency(), v.basis(), v.quote(), v.note(), json);
        } catch (Exception exception) {
            throw new IllegalStateException(
                    "Ollama price-verify response could not be parsed: " + safeMessage(exception), exception);
        }
    }

    private String chat(String systemPrompt, String input, Map<String, Object> schema) {
        if (!enabled) {
            throw new IllegalStateException("Ollama fallback is disabled (ollama.fallback-enabled=false).");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("stream", false);
        body.put("format", schema);
        body.put("options", Map.of("temperature", 0));
        body.put("messages", List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", input)
        ));
        JsonNode response;
        try {
            response = restClient.post()
                    .uri("/api/chat")
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientException exception) {
            throw new IllegalStateException("Ollama request failed: " + safeMessage(exception), exception);
        }
        JsonNode content = response == null ? null : response.path("message").path("content");
        if (content == null || !content.isTextual() || content.asText().isBlank()) {
            throw new IllegalStateException("Ollama response did not contain message content.");
        }
        return content.asText();
    }

    private String safeMessage(Exception exception) {
        return exception.getMessage() == null || exception.getMessage().isBlank()
                ? exception.getClass().getSimpleName()
                : exception.getMessage();
    }

    private record StructuredReview(
            AiReviewVerdict verdict,
            AiReviewConfidence confidence,
            boolean tradablePublicTarget,
            ManualReviewStatus suggestedReviewStatus,
            ManualReviewReason suggestedReviewReason,
            String reason,
            java.math.BigDecimal offerPricePerShare,
            String targetCompany,
            String acquirerCompany,
            List<String> riskFlags
    ) {
    }

    private record PriceVerification(
            String status,
            java.math.BigDecimal verifiedPrice,
            String currency,
            String basis,
            String quote,
            String note
    ) {
    }
}
