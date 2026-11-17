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
    // The churn bug this guards against: a provisional verdict can neither dispatch nor retire a
    // group, so without these conditions every dispatch run re-derived the same answer — 3259
    // reviews across 36 groups in one day, saturating the local GPU.
    @Test
    void doesNotReReviewAProvisionalVerdictWhileNothingHasChanged() {
        java.time.Instant reviewedAt = java.time.Instant.now().minus(java.time.Duration.ofMinutes(30));
        java.time.Instant olderEvidence = reviewedAt.minus(java.time.Duration.ofHours(2));

        assertThat(AutoDealGroupDispatchService.rereviewWorthwhile(
                true, false, olderEvidence, reviewedAt, 6)).isFalse();
    }

    @Test
    void reReviewsAProvisionalVerdictOnceTheAnswerCouldChange() {
        java.time.Instant reviewedAt = java.time.Instant.now().minus(java.time.Duration.ofMinutes(30));
        java.time.Instant newerEvidence = reviewedAt.plus(java.time.Duration.ofMinutes(5));
        java.time.Instant stale = java.time.Instant.now().minus(java.time.Duration.ofHours(7));

        // OpenAI answering again upgrades the verdict immediately, cooldown or not.
        assertThat(AutoDealGroupDispatchService.rereviewWorthwhile(
                true, true, null, reviewedAt, 6)).isTrue();
        // New evidence joined the group after the review was written.
        assertThat(AutoDealGroupDispatchService.rereviewWorthwhile(
                true, false, newerEvidence, reviewedAt, 6)).isTrue();
        // Cooldown elapsed, so a periodic retry is due and a transient failure is not latched.
        assertThat(AutoDealGroupDispatchService.rereviewWorthwhile(
                true, false, null, stale, 6)).isTrue();
    }

    @Test
    void alwaysReviewsAGroupThatHasNoReusableVerdict() {
        // Not provisional (no review, or a real OpenAI one being refreshed), and no review instant.
        assertThat(AutoDealGroupDispatchService.rereviewWorthwhile(
                false, false, null, java.time.Instant.now(), 6)).isTrue();
        assertThat(AutoDealGroupDispatchService.rereviewWorthwhile(
                true, false, null, null, 6)).isTrue();
    }

    // The local 7B model may retire a group only on the structural "no listed target" verdicts.
    // Letting it act on judgement calls once closed a live same-day all-cash deal for good.
    @Test
    void localModelMayRetireOnlyNonTradableTargets() {
        assertThat(AutoDealGroupDispatchService.localMayBury(
                com.parsernews.persistence.AiReviewVerdict.NOT_TRADABLE, false)).isTrue();
        assertThat(AutoDealGroupDispatchService.localMayBury(
                com.parsernews.persistence.AiReviewVerdict.PRIVATE_COMPANY, false)).isTrue();
    }

    @Test
    void localModelMayNotRetireJudgementCallsOrSelfContradictions() {
        // Judgement calls stay with a human even when the model is sure.
        assertThat(AutoDealGroupDispatchService.localMayBury(
                com.parsernews.persistence.AiReviewVerdict.LATE_STAGE_UPDATE, false)).isFalse();
        assertThat(AutoDealGroupDispatchService.localMayBury(
                com.parsernews.persistence.AiReviewVerdict.FALSE_POSITIVE, false)).isFalse();
        assertThat(AutoDealGroupDispatchService.localMayBury(
                com.parsernews.persistence.AiReviewVerdict.DUPLICATE_OR_UPDATE, false)).isFalse();
        // "Not tradable" while reporting a tradable target contradicts itself — Pool Corp hit this.
        assertThat(AutoDealGroupDispatchService.localMayBury(
                com.parsernews.persistence.AiReviewVerdict.NOT_TRADABLE, true)).isFalse();
        // A dispatchable verdict is never buriable.
        assertThat(AutoDealGroupDispatchService.localMayBury(
                com.parsernews.persistence.AiReviewVerdict.GOOD_SIGNAL, false)).isFalse();
        assertThat(AutoDealGroupDispatchService.localMayBury(null, false)).isFalse();
    }
}
