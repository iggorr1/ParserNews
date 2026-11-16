package com.parsernews.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs the deal review against OpenAI and falls back to the local Ollama model when OpenAI fails.
 *
 * <p>Why this exists: dispatch calls the AI review for every candidate and skips the candidate when
 * the review throws. When the OpenAI balance ran out, every call returned
 * {@code insufficient_quota}, so the system kept collecting news and sent nothing to Telegram for
 * 48 days without a single visible symptom. A reviewer that cannot answer must not be able to
 * silence the alerts: a weaker local verdict, clearly flagged as such, beats no alert at all.
 *
 * <p>OpenAI stays primary — when its balance is topped up, the next call simply succeeds and the
 * fallback stops being used, with no configuration change.
 */
@Service
@Primary
public class FallbackAnalysisClient implements OpenAiAnalysisClient {
    private static final Logger log = LoggerFactory.getLogger(FallbackAnalysisClient.class);

    private final HttpOpenAiAnalysisClient primary;
    private final OllamaAnalysisClient fallback;
    private final AtomicReference<String> lastPrimaryFailure = new AtomicReference<>();

    public FallbackAnalysisClient(HttpOpenAiAnalysisClient primary, OllamaAnalysisClient fallback) {
        this.primary = primary;
        this.fallback = fallback;
    }

    /** The most recent OpenAI failure message, or {@code null} if the last OpenAI call worked. */
    public String lastPrimaryFailure() {
        return lastPrimaryFailure.get();
    }

    @Override
    public AiReviewResult reviewDealGroup(String model, String apiKey, String prompt, String input) {
        try {
            AiReviewResult result = primary.reviewDealGroup(model, apiKey, prompt, input);
            lastPrimaryFailure.set(null);
            return result;
        } catch (RuntimeException primaryFailure) {
            return fallbackOrRethrow(primaryFailure,
                    () -> fallback.reviewDealGroup(model, apiKey, prompt, input), "review");
        }
    }

    @Override
    public PriceVerificationResult verifyOfferPrice(
            String model,
            String apiKey,
            String evidence,
            java.math.BigDecimal candidatePrice,
            String targetCompany
    ) {
        try {
            PriceVerificationResult result =
                    primary.verifyOfferPrice(model, apiKey, evidence, candidatePrice, targetCompany);
            lastPrimaryFailure.set(null);
            return result;
        } catch (RuntimeException primaryFailure) {
            return fallbackOrRethrow(primaryFailure,
                    () -> fallback.verifyOfferPrice(model, apiKey, evidence, candidatePrice, targetCompany),
                    "price verification");
        }
    }

    private <T> T fallbackOrRethrow(
            RuntimeException primaryFailure, java.util.function.Supplier<T> fallbackCall, String what) {
        String message = primaryFailure.getMessage();
        lastPrimaryFailure.set(message);
        if (!fallback.isEnabled()) {
            throw primaryFailure;
        }
        log.warn("OpenAI {} failed ({}) — falling back to local model {}", what, message, fallback.model());
        try {
            T result = fallbackCall.get();
            log.info("Local model {} answered the {} after the OpenAI failure", fallback.model(), what);
            return result;
        } catch (RuntimeException fallbackFailure) {
            // Report the OpenAI failure as the cause: it is the one that needs fixing, and the
            // fallback message ("connection refused") would otherwise hide a dead API key.
            log.warn("Local fallback {} also failed: {}", what, fallbackFailure.getMessage());
            primaryFailure.addSuppressed(fallbackFailure);
            throw primaryFailure;
        }
    }
}
