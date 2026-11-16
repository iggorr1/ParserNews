package com.parsernews.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AutoDealGroupDispatchServiceTest {

    // The re-alert de-dupe keys on this CIK. A regex slip would silently disable suppression, so
    // pin the exact shapes: two filings for the same target must yield the same CIK.
    @Test
    void targetCikOfExtractsTheCikSharedByFollowUpFilings() {
        assertThat(AutoDealGroupDispatchService.targetCikOf("sec:733269:0001104659-26-093092"))
                .isEqualTo("733269");
        assertThat(AutoDealGroupDispatchService.targetCikOf("sec:733269:0000733269-26-000045"))
                .isEqualTo("733269");
        assertThat(AutoDealGroupDispatchService.targetCikOf("target-cik:1108426")).isEqualTo("1108426");
    }

    @Test
    void targetCikOfReturnsNullWhenTheKeyCarriesNoCik() {
        assertThat(AutoDealGroupDispatchService.targetCikOf("title:some headline about a deal")).isNull();
        assertThat(AutoDealGroupDispatchService.targetCikOf("names:acme:widgets")).isNull();
        assertThat(AutoDealGroupDispatchService.targetCikOf(null)).isNull();
    }

    @Test
    void treatsAFallbackReviewAsProvisionalSoOpenAiCanOverrideIt() {
        assertThat(AutoDealGroupDispatchService.isLocalFallback(
                java.util.List.of("CVR_TERMS", OllamaAnalysisClient.FALLBACK_FLAG))).isTrue();
    }

    @Test
    void treatsAnOpenAiReviewAsFinal() {
        assertThat(AutoDealGroupDispatchService.isLocalFallback(java.util.List.of("CVR_TERMS"))).isFalse();
        assertThat(AutoDealGroupDispatchService.isLocalFallback(null)).isFalse();
    }
}
