package com.parsernews.service;

import com.parsernews.persistence.AiReviewConfidence;
import com.parsernews.persistence.AiReviewVerdict;
import com.parsernews.persistence.ManualReviewReason;
import com.parsernews.persistence.ManualReviewStatus;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The outage this guards against: OpenAI answered {@code insufficient_quota} to every call, the AI
 * review threw, dispatch skipped every candidate, and Telegram went quiet for 48 days.
 */
class FallbackAnalysisClientTest {
    private static final String QUOTA_ERROR =
            "OpenAI request failed: 429 Too Many Requests: insufficient_quota";

    private final HttpOpenAiAnalysisClient primary = mock(HttpOpenAiAnalysisClient.class);
    private final OllamaAnalysisClient fallback = mock(OllamaAnalysisClient.class);
    private final FallbackAnalysisClient client = new FallbackAnalysisClient(primary, fallback);

    @Test
    void usesLocalModelWhenOpenAiIsOutOfCredits() {
        when(fallback.isEnabled()).thenReturn(true);
        when(fallback.model()).thenReturn("qwen2.5:7b");
        when(primary.reviewDealGroup(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException(QUOTA_ERROR));
        when(fallback.reviewDealGroup(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(localReview());

        OpenAiAnalysisClient.AiReviewResult result =
                client.reviewDealGroup("gpt-4.1-mini", "key", "prompt", "input");

        assertThat(result.verdict()).isEqualTo(AiReviewVerdict.GOOD_SIGNAL);
        assertThat(result.riskFlags()).contains(OllamaAnalysisClient.FALLBACK_FLAG);
        assertThat(client.lastPrimaryFailure()).contains("insufficient_quota");
    }

    @Test
    void keepsOpenAiAsPrimaryAndNeverTouchesTheLocalModelWhenItWorks() {
        when(primary.reviewDealGroup(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(localReview());

        client.reviewDealGroup("gpt-4.1-mini", "key", "prompt", "input");

        verify(fallback, never()).reviewDealGroup(anyString(), anyString(), anyString(), anyString());
        assertThat(client.lastPrimaryFailure()).isNull();
    }

    @Test
    void reportsTheOpenAiErrorWhenTheLocalModelIsAlsoDown() {
        when(fallback.isEnabled()).thenReturn(true);
        when(fallback.model()).thenReturn("qwen2.5:7b");
        when(primary.reviewDealGroup(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException(QUOTA_ERROR));
        when(fallback.reviewDealGroup(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("Ollama request failed: Connection refused"));

        // The OpenAI message is the one that needs acting on; "connection refused" would hide it.
        assertThatThrownBy(() -> client.reviewDealGroup("gpt-4.1-mini", "key", "prompt", "input"))
                .hasMessageContaining("insufficient_quota");
    }

    @Test
    void doesNotFallBackWhenTheLocalModelIsTurnedOff() {
        when(fallback.isEnabled()).thenReturn(false);
        when(primary.reviewDealGroup(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException(QUOTA_ERROR));

        assertThatThrownBy(() -> client.reviewDealGroup("gpt-4.1-mini", "key", "prompt", "input"))
                .hasMessageContaining("insufficient_quota");
        verify(fallback, never()).reviewDealGroup(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void fallsBackForThePriceCheckToo() {
        when(fallback.isEnabled()).thenReturn(true);
        when(fallback.model()).thenReturn("qwen2.5:7b");
        when(primary.verifyOfferPrice(anyString(), anyString(), anyString(), any(), anyString()))
                .thenThrow(new IllegalStateException(QUOTA_ERROR));
        when(fallback.verifyOfferPrice(anyString(), anyString(), anyString(), any(), anyString()))
                .thenReturn(new OpenAiAnalysisClient.PriceVerificationResult(
                        "VERIFIED", new BigDecimal("24.80"), "USD", "PER_SHARE", "quote", "", "{}"));

        OpenAiAnalysisClient.PriceVerificationResult result =
                client.verifyOfferPrice("gpt-4.1-mini", "key", "evidence", new BigDecimal("24.80"), "Genco");

        assertThat(result.status()).isEqualTo("VERIFIED");
        assertThat(result.verifiedPrice()).isEqualByComparingTo("24.80");
    }

    private static OpenAiAnalysisClient.AiReviewResult localReview() {
        return new OpenAiAnalysisClient.AiReviewResult(
                AiReviewVerdict.GOOD_SIGNAL,
                AiReviewConfidence.MEDIUM,
                true,
                ManualReviewStatus.PENDING,
                ManualReviewReason.OTHER,
                "Cash merger agreement at a fixed per-share price.",
                List.of(OllamaAnalysisClient.FALLBACK_FLAG),
                "{}",
                new BigDecimal("24.80"),
                "Genco Shipping",
                "Diana Shipping");
    }
}
