package com.parsernews.service;

import com.parsernews.web.SignalInboxController.UnifiedPriority;
import com.parsernews.persistence.DealGroupReviewRepository;
import com.parsernews.persistence.ManualReviewStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Notices when the alerting pipeline has gone quiet and says so out loud, in Telegram.
 *
 * <p>This exists because of a real 48-day outage: the OpenAI balance ran out, every AI review threw
 * {@code insufficient_quota}, dispatch skipped every candidate, and nothing anywhere said so — the
 * scanner kept running, the site kept answering, and the nightly discard audit (which uses the
 * local model) kept posting, so the channel never looked dead. Silence was indistinguishable from
 * "no deals today".
 *
 * <p>The rule is deliberately narrow: warn only when we are sitting on dispatchable candidates and
 * still have not sent anything for {@code silence-hours}. A genuinely quiet weekend produces no
 * candidates and therefore no warning.
 */
@Service
public class DispatchHealthMonitor {
    private static final Logger log = LoggerFactory.getLogger(DispatchHealthMonitor.class);

    private final DealGroupReviewRepository reviewRepository;
    private final AutoDealGroupDispatchService dispatchService;
    private final TelegramRuntimeSettingsService telegramSettings;
    private final AlertNotifier alertNotifier;
    private final FallbackAnalysisClient analysisClient;
    private final int silenceHours;
    private final int repeatHours;

    private volatile Instant lastWarningAt;

    public DispatchHealthMonitor(
            DealGroupReviewRepository reviewRepository,
            AutoDealGroupDispatchService dispatchService,
            TelegramRuntimeSettingsService telegramSettings,
            AlertNotifier alertNotifier,
            FallbackAnalysisClient analysisClient,
            @Value("${auto.dispatch.health.silence-hours:24}") int silenceHours,
            @Value("${auto.dispatch.health.repeat-hours:12}") int repeatHours
    ) {
        this.reviewRepository = reviewRepository;
        this.dispatchService = dispatchService;
        this.telegramSettings = telegramSettings;
        this.alertNotifier = alertNotifier;
        this.analysisClient = analysisClient;
        this.silenceHours = silenceHours;
        this.repeatHours = repeatHours;
    }

    @Scheduled(
            fixedDelayString = "${auto.dispatch.health.delay-ms:3600000}",
            initialDelayString = "${auto.dispatch.health.initial-delay-ms:600000}")
    public void checkDispatchHealth() {
        try {
            check();
        } catch (RuntimeException exception) {
            log.warn("Dispatch health check failed: {}", exception.getMessage());
        }
    }

    private void check() {
        if (!telegramSettings.effectiveSettings().enabled()
                || !telegramSettings.effectiveSettings().sendAllowed()) {
            return;
        }

        Instant silenceCutoff = Instant.now().minus(Duration.ofHours(silenceHours));
        boolean dispatchedRecently = !reviewRepository.findByTgDispatchedAtAfter(silenceCutoff).isEmpty();
        if (dispatchedRecently) {
            lastWarningAt = null;
            return;
        }

        // Ask the dispatcher what it would actually send, rather than measuring the queue: almost
        // everything that waits there is unsendable by design (follow-up filings, stale news,
        // groups the AI retired), and counting it reported an outage every quiet weekend.
        int sendable = dispatchService.sendableCandidateCount();
        if (sendable == 0) {
            // Nothing to send: quiet, not broken.
            return;
        }

        if (lastWarningAt != null
                && lastWarningAt.isAfter(Instant.now().minus(Duration.ofHours(repeatHours)))) {
            return;
        }

        String aiFailure = analysisClient.lastPrimaryFailure();
        String message = """
                ⚠️ <b>ParserNews: алертов нет %d ч</b>

                Готовы к отправке: <b>%d</b> групп (прошли все фильтры).
                Последняя ошибка AI-ревью: %s

                Сбор новостей работает — не отправляется именно алерт. Проверь баланс OpenAI и локальную модель."""
                .formatted(silenceHours, sendable, aiFailure == null ? "нет" : escape(trim(aiFailure)));

        AlertNotifier.AlertNotificationResult result = alertNotifier.send(message);
        lastWarningAt = Instant.now();
        log.warn("Dispatch silent for {}h with {} sendable candidate(s) — warning sent: {} ({})",
                silenceHours, sendable, result.sent(), result.status());
    }

    private static String trim(String message) {
        return message.length() <= 300 ? message : message.substring(0, 300) + "…";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Exposed for the health endpoint and tests. */
    public List<String> describe() {
        return List.of("silence-hours=" + silenceHours, "repeat-hours=" + repeatHours);
    }
}
