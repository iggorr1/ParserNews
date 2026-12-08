package com.parsernews.service;

import com.parsernews.config.SecDiscoverySettings;
import com.parsernews.persistence.SecDiscoveryRunRepository;
import com.parsernews.persistence.SecFilingRepository;
import com.parsernews.persistence.SecSignalPriority;
import com.parsernews.persistence.SecSignalType;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * An issuer tender offer (SC TO-I) is a company buying back its own shares. It shared a branch with
 * SC TO-T, the third-party offer, and so reached Telegram as an "M&A Signal": 119 SC TO-I filings
 * in 30 days against 15 SC TO-T, and 99 of the former were funds running routine repurchases.
 */
class SecFormPriorityTest {
    private final SecDiscoveryScanner scanner = new SecDiscoveryScanner(
            mock(SecDiscoverySettings.class),
            mock(SecCurrentFilingsClient.class),
            mock(SecFilingRepository.class),
            mock(SecDiscoveryRunRepository.class),
            mock(SecFilingDocumentFetcher.class)
    );

    @Test
    void issuerSelfTenderIsNotAnAcquisitionSignal() {
        SecDiscoveryScanner.SecMetadataSignal signal = classify(
                "SC TO-I", "Corient Registered Alternatives Fund", "SC TO-I - Corient Registered Alternatives Fund");

        assertThat(signal.priority()).isEqualTo(SecSignalPriority.LOW);
        assertThat(signal.type()).isEqualTo(SecSignalType.ROUTINE_FILING);
    }

    @Test
    void issuerSelfTenderStaysLowEvenWhenItsOwnDocumentSaysOfferToPurchase() {
        // A self-tender's document is literally titled "Offer to Purchase", which the generic
        // tender-offer branch would otherwise use to promote it straight back to HIGH.
        SecDiscoveryScanner.SecMetadataSignal signal = classify(
                "SC TO-I", "New Mountain Private Credit Fund", "Offer to Purchase up to 2.5% of outstanding shares");

        assertThat(signal.priority()).isEqualTo(SecSignalPriority.LOW);
    }

    @Test
    void amendmentsToASelfTenderAreAlsoLow() {
        assertThat(classify("SC TO-I/A", "Hyperscale Data, Inc.", "SC TO-I/A - Hyperscale Data, Inc.")
                .priority()).isEqualTo(SecSignalPriority.LOW);
    }

    @Test
    void thirdPartyTenderOfferStaysHigh() {
        SecDiscoveryScanner.SecMetadataSignal signal = classify(
                "SC TO-T", "DoubleU Games Co., Ltd", "SC TO-T - DoubleU Games Co., Ltd");

        assertThat(signal.priority()).isEqualTo(SecSignalPriority.HIGH);
        assertThat(signal.type()).isEqualTo(SecSignalType.TENDER_OFFER);
    }

    // A self-tender that squeezes out minority holders is real: it must keep HIGH through the
    // going-private branch, which is why that branch is now checked first.
    @Test
    void selfTenderThatGoesPrivateKeepsHighPriority() {
        assertThat(classify("SC TO-I", "Smallcap Industries", "Offer to Purchase in connection with going private transaction")
                .priority()).isEqualTo(SecSignalPriority.HIGH);
        assertThat(classify("SC TO-I", "Smallcap Industries", "Offer to Purchase in connection with going private transaction")
                .type()).isEqualTo(SecSignalType.GOING_PRIVATE);
    }

    @Test
    void selfTenderCarryingAMergerAgreementKeepsHighPriority() {
        assertThat(classify("SC TO-I", "Target Co", "SC TO-I - Target Co agreement and plan of merger")
                .priority()).isEqualTo(SecSignalPriority.HIGH);
    }

    @Test
    void scheduleThirteenEThreeIsStillGoingPrivate() {
        assertThat(classify("SC 13E3", "Target Co", "SC 13E3 - Target Co").type())
                .isEqualTo(SecSignalType.GOING_PRIVATE);
    }

    private SecDiscoveryScanner.SecMetadataSignal classify(String form, String company, String title) {
        return scanner.detectMetadataSignal(new SecDiscoveryScanner.DiscoveredSecFiling(
                "0001234567", company, form, LocalDate.now(), "0001234567-26-000001",
                "primary.htm", "https://www.sec.gov/example", title));
    }
}
