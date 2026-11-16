package com.parsernews.service;

import com.parsernews.persistence.DealGroupReviewEntity;
import com.parsernews.persistence.DealGroupReviewRepository;
import com.parsernews.persistence.ManualReviewStatus;
import com.parsernews.web.SignalInboxController.UnifiedPriority;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Guards the "silence is an outage" rule — see {@link DispatchHealthMonitor}. */
class DispatchHealthMonitorTest {
    private final DealGroupReviewRepository reviewRepository = mock(DealGroupReviewRepository.class);
    private final DealGroupingService groupingService = mock(DealGroupingService.class);
    private final TelegramRuntimeSettingsService telegramSettings =
            mock(TelegramRuntimeSettingsService.class);
    private final AlertNotifier notifier = mock(AlertNotifier.class);
    private final FallbackAnalysisClient analysisClient = mock(FallbackAnalysisClient.class);

    private final DispatchHealthMonitor monitor = new DispatchHealthMonitor(
            reviewRepository, groupingService, telegramSettings, notifier, analysisClient, 24, 12);

    @Test
    void warnsWhenNothingWasSentWhileCandidatesAreWaiting() {
        telegramReady();
        when(reviewRepository.findByTgDispatchedAtAfter(any())).thenReturn(List.of());
        when(groupingService.groups(any(), any(), anyInt())).thenReturn(List.of(highGroup(), highGroup()));
        when(analysisClient.lastPrimaryFailure())
                .thenReturn("OpenAI request failed: 429 insufficient_quota");
        when(notifier.send(anyString())).thenReturn(AlertNotifier.AlertNotificationResult.sent("OK", ""));

        monitor.checkDispatchHealth();

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(notifier).send(message.capture());
        assertThat(message.getValue())
                .contains("алертов нет 24 ч")
                .contains("insufficient_quota")
                .contains("2");
    }

    @Test
    void staysQuietWhenThereIsSimplyNothingToSend() {
        telegramReady();
        when(reviewRepository.findByTgDispatchedAtAfter(any())).thenReturn(List.of());
        when(groupingService.groups(any(), any(), anyInt())).thenReturn(List.of());

        monitor.checkDispatchHealth();

        // A quiet weekend produces no candidates: that is not an outage.
        verify(notifier, never()).send(anyString());
    }

    @Test
    void staysQuietWhileAlertsAreStillGoingOut() {
        telegramReady();
        when(reviewRepository.findByTgDispatchedAtAfter(any()))
                .thenReturn(List.of(mock(DealGroupReviewEntity.class)));

        monitor.checkDispatchHealth();

        verify(notifier, never()).send(anyString());
    }

    @Test
    void doesNotRepeatTheWarningEveryHour() {
        telegramReady();
        when(reviewRepository.findByTgDispatchedAtAfter(any())).thenReturn(List.of());
        when(groupingService.groups(any(), any(), anyInt())).thenReturn(List.of(highGroup()));
        when(notifier.send(anyString())).thenReturn(AlertNotifier.AlertNotificationResult.sent("OK", ""));

        monitor.checkDispatchHealth();
        monitor.checkDispatchHealth();
        monitor.checkDispatchHealth();

        verify(notifier, times(1)).send(anyString());
    }

    @Test
    void doesNotWarnWhenTelegramIsNotConfigured() {
        TelegramRuntimeSettingsService.EffectiveTelegramSettings off =
                mock(TelegramRuntimeSettingsService.EffectiveTelegramSettings.class);
        when(off.enabled()).thenReturn(false);
        when(telegramSettings.effectiveSettings()).thenReturn(off);

        monitor.checkDispatchHealth();

        verify(notifier, never()).send(anyString());
    }

    private void telegramReady() {
        TelegramRuntimeSettingsService.EffectiveTelegramSettings on =
                mock(TelegramRuntimeSettingsService.EffectiveTelegramSettings.class);
        when(on.enabled()).thenReturn(true);
        when(on.sendAllowed()).thenReturn(true);
        when(telegramSettings.effectiveSettings()).thenReturn(on);
    }

    /** A real record, not a mock: record accessors are final, so Mockito cannot stub them. */
    private static DealGroupingService.DealGroupResponse highGroup() {
        return new DealGroupingService.DealGroupResponse(
                "sec:0000000001", null, 1L, "Target to be acquired", "Buyer Inc", "Target Inc",
                "TGT", "0000000001", null, null,
                UnifiedPriority.HIGH, null, null, null, null,
                ManualReviewStatus.PENDING, null, null, null, false,
                List.of(), List.of(), List.of(), Instant.now(), null, null);
    }

}
