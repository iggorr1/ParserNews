package com.parsernews.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The ticker in an alert must be the target's. Real headlines from dispatched alerts that named the
 * buyer instead: the acquirer issues the release and leads it with its own listing.
 */
class RuleBasedNewsAnalyzerTickerTest {

    @Test
    void refusesTheLeadTickerOnActiveVoiceAcquisitions() {
        // Alerted as "Target: CSV Midstream Solutions Corp. ($OVV)" — OVV is Ovintiv, the buyer.
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Ovintiv Announces Agreement to Acquire CSV Midstream Solutions Corp.",
                "Ovintiv Inc. (NYSE: OVV) today announced an agreement to acquire CSV Midstream "
                        + "Solutions Corp. in a $1.2 billion all-cash transaction."))
                .isNull();

        // Alerted as "Target: Longtime Partner Harte Hanks ($SWAG)" — SWAG is Stran, the buyer.
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Stran & Company to Acquire Longtime Partner Harte Hanks",
                "Stran & Company, Inc. (NASDAQ: SWAG), a leading provider, today announced it will "
                        + "acquire Harte Hanks, Inc."))
                .isNull();

        // The buyer-led shape without "to": same reasoning.
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Diana Shipping Acquires All Outstanding Shares of Genco",
                "Diana Shipping Inc. (NYSE: DSX) announced the acquisition."))
                .isNull();
    }

    @Test
    void stillTakesTheLeadTickerWhenTheTargetIsTheSubject() {
        // Passive voice: the target is the subject and the lead ticker is the target's.
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Harte Hanks to be Acquired by Stran & Company",
                "Harte Hanks, Inc. (NASDAQ: HHS) today announced a definitive merger agreement."))
                .isEqualTo("HHS");

        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Option Care Health Enters Definitive Merger Agreement",
                "Option Care Health, Inc. (NASDAQ: OPCH) entered into a merger agreement with "
                        + "Onyx Bidco LLC."))
                .isEqualTo("OPCH");
    }

    @Test
    void handlesMissingText() {
        assertThat(RuleBasedNewsAnalyzer.targetTicker(null, "Acme Corp (NASDAQ: ACME) news")).isEqualTo("ACME");
        assertThat(RuleBasedNewsAnalyzer.targetTicker("Some headline", null)).isNull();
        assertThat(RuleBasedNewsAnalyzer.targetTicker("Some headline", "no ticker here")).isNull();
    }
    // Active voice does not by itself mean the ticker is the buyer's: when the body introduces the
    // TARGET with its listing, that ticker is the right answer. A blanket veto on active-voice
    // headlines dropped this one, which SourceEvaluationPreviewServiceTest caught.
    @Test
    void keepsTheTickerIntroducedByTheTargetEvenInActiveVoice() {
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "AbbVie Announces Definitive Agreement to Acquire Apogee Therapeutics for $3.50 Per Share in Cash",
                "Apogee Therapeutics (NASDAQ: APGE) will be acquired by AbbVie in an all-cash "
                        + "transaction. Shareholders will receive $3.50 per share in cash."))
                .isEqualTo("APGE");
    }

    // Both parties listed: the target's ticker wins, the buyer's is ignored.
    @Test
    void picksTheTargetWhenBothSidesAreListed() {
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Ovintiv to Acquire Kodiak Energy",
                "Ovintiv Inc. (NYSE: OVV) agreed to acquire Kodiak Energy Inc. (NASDAQ: KDKE) "
                        + "in an all-cash deal."))
                .isEqualTo("KDKE");
    }
    // The article-level ticker fallback, not this extraction, produced 101 of 103 stored cases
    // where target and buyer tickers came out identical. Either voice can carry the buyer's symbol.
    @Test
    void treatsAnyAcquisitionHeadlineAsUnsafeForTheArticleTicker() {
        assertThat(RuleBasedNewsAnalyzer.namesAnAcquisition(
                "Ovintiv to Acquire CSV Midstream Solutions Corp.")).isTrue();
        assertThat(RuleBasedNewsAnalyzer.namesAnAcquisition(
                "Worldly Enters Definitive Agreement to Be Acquired by UL Solutions")).isTrue();
        assertThat(RuleBasedNewsAnalyzer.namesAnAcquisition(
                "Kashiv BioSciences Agrees to Be Acquired by Amneal Pharmaceuticals")).isTrue();
        assertThat(RuleBasedNewsAnalyzer.namesAnAcquisition(
                "Chicago Atlantic BDC Announces Merger Agreement")).isTrue();
    }

    @Test
    void leavesNonDealHeadlinesAlone() {
        // Not a deal: the article's own ticker is the subject company's and stays usable.
        assertThat(RuleBasedNewsAnalyzer.namesAnAcquisition("GoPro Announces Third Quarter Results")).isFalse();
        assertThat(RuleBasedNewsAnalyzer.namesAnAcquisition(
                "Zhongchao Inc. Announces Pricing of $3 Million Registered Offering")).isFalse();
        assertThat(RuleBasedNewsAnalyzer.namesAnAcquisition(null)).isFalse();
    }

    // Both were stored correctly and must stay: the ticker in the text IS the target's.
    @Test
    void keepsCorrectTickersThatProductionAlreadyHad() {
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Sanofi to Acquire Insmed in Strategic Step",
                "Sanofi today announced an agreement to acquire Insmed Incorporated "
                        + "(NASDAQ: INSM) for cash."))
                .isEqualTo("INSM");
        assertThat(RuleBasedNewsAnalyzer.targetTicker(
                "Lindblad Expeditions Announces Agreement to be Acquired by Advantage",
                "Lindblad Expeditions Holdings, Inc. (NASDAQ: LIND) today announced a definitive "
                        + "agreement."))
                .isEqualTo("LIND");
    }
}
