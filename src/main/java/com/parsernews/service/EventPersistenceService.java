package com.parsernews.service;

import com.parsernews.model.AnalysisResult;
import com.parsernews.model.EventStatus;
import com.parsernews.model.EventType;
import com.parsernews.model.NewsEvent;
import com.parsernews.persistence.DetectedEventEntity;
import com.parsernews.persistence.DetectedEventRepository;
import com.parsernews.persistence.DetectedEventType;
import com.parsernews.persistence.NewsArticleEntity;
import com.parsernews.persistence.NewsArticleRepository;
import com.parsernews.persistence.NewsSourceEntity;
import com.parsernews.persistence.NewsSourceRepository;
import com.parsernews.persistence.NewsSourceType;
import com.parsernews.persistence.ReviewStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

@Service
public class EventPersistenceService {
    public static final int MAX_ARTICLE_TEXT_LENGTH = 10000;

    private final NewsSourceRepository sourceRepository;
    private final NewsArticleRepository articleRepository;
    private final DetectedEventRepository eventRepository;
    private final FalsePositiveFilter falsePositiveFilter;
    private final CandidateScoringService candidateScoringService;
    private final AlertEligibilityService alertEligibilityService;
    private final RssCompanyEnrichmentService rssCompanyEnrichmentService;
    private final SourceTierClassifier sourceTierClassifier;

    public EventPersistenceService(
            NewsSourceRepository sourceRepository,
            NewsArticleRepository articleRepository,
            DetectedEventRepository eventRepository,
            FalsePositiveFilter falsePositiveFilter,
            CandidateScoringService candidateScoringService,
            AlertEligibilityService alertEligibilityService,
            RssCompanyEnrichmentService rssCompanyEnrichmentService,
            SourceTierClassifier sourceTierClassifier
    ) {
        this.sourceRepository = sourceRepository;
        this.articleRepository = articleRepository;
        this.eventRepository = eventRepository;
        this.falsePositiveFilter = falsePositiveFilter;
        this.candidateScoringService = candidateScoringService;
        this.alertEligibilityService = alertEligibilityService;
        this.rssCompanyEnrichmentService = rssCompanyEnrichmentService;
        this.sourceTierClassifier = sourceTierClassifier;
    }

    @Transactional
    public void save(NewsEvent newsEvent, AnalysisResult analysisResult) {
        NewsSourceEntity source = sourceRepository.findByName(newsEvent.source())
                .orElseGet(() -> {
                    NewsSourceEntity created = new NewsSourceEntity(
                            newsEvent.source(),
                            sourceType(newsEvent),
                            newsEvent.sourceUrl()
                    );
                    created.setTier(sourceTierClassifier.classify(newsEvent.sourceUrl()));
                    return sourceRepository.save(created);
                });

        String urlHash = urlHash(newsEvent.sourceUrl());
        NewsArticleEntity article = articleRepository.findByUrlHash(urlHash)
                .orElseGet(() -> articleRepository.save(new NewsArticleEntity(
                        source,
                        urlHash,
                        newsEvent.ticker(),
                        newsEvent.companyName(),
                        newsEvent.headline(),
                        truncateArticleText(newsEvent.body()),
                        newsEvent.sourceUrl(),
                        newsEvent.publishedAt()
                )));

        eventRepository.findByArticle(article).ifPresent(existingEvent -> {
            eventRepository.delete(existingEvent);
            eventRepository.flush();
        });

        if (!shouldPersistDetectedEvent(analysisResult)) {
            return;
        }

        CandidateScoringService.CandidateScore candidateScore = applyTierCap(
                candidateScoringService.score(newsEvent.headline(), newsEvent.body()),
                source.getTier()
        );
        DetectedEventEntity event = new DetectedEventEntity(
                article,
                mapEventType(analysisResult.eventType()),
                mapReviewStatus(analysisResult.status()),
                analysisResult.score(),
                newsEvent.companyName(),
                targetTickerOf(analysisResult, newsEvent),
                analysisResult.acquirer(),
                analysisResult.offerPrice(),
                analysisResult.cashOrStock(),
                analysisResult.premiumPercent(),
                candidateScore.score(),
                candidateScore.strength(),
                candidateScore.reason(),
                false,
                "Alert eligibility has not been evaluated yet.",
                join(analysisResult.matchedPositiveKeywords()),
                join(analysisResult.matchedNegativeKeywords()),
                join(falsePositiveFilter.reasons(newsEvent.fullText())),
                analysisResult.reason()
        );
        RssCompanyEnrichmentService.CompanyEnrichment enrichment = rssCompanyEnrichmentService.enrich(article, event);
        applyEnrichment(event, enrichment);
        AlertEligibilityService.AlertEligibility alertEligibility = alertEligibilityService.evaluate(event);
        event.updateAlertEligibility(alertEligibility.eligible(), alertEligibility.reason());
        eventRepository.save(event);
    }

    private void applyEnrichment(DetectedEventEntity event, RssCompanyEnrichmentService.CompanyEnrichment enrichment) {
        event.updateCompanyEnrichment(
                enrichment.target().ticker(),
                enrichment.target().cik(),
                enrichment.target().publicCompany(),
                enrichment.target().matchConfidence(),
                enrichment.buyer().ticker(),
                enrichment.buyer().cik(),
                enrichment.buyer().publicCompany(),
                enrichment.buyer().matchConfidence(),
                join(enrichment.warnings())
        );
    }

    private boolean shouldPersistDetectedEvent(AnalysisResult result) {
        return result.eventType() != EventType.UNKNOWN || result.score() != 0;
    }

    private NewsSourceType sourceType(NewsEvent event) {
        String source = event.source().toLowerCase(Locale.ROOT);
        String url = event.sourceUrl().toLowerCase(Locale.ROOT);
        if (url.contains("sec.gov") || source.contains("sec")) {
            return NewsSourceType.SEC;
        }
        if (source.contains("mock")) {
            return NewsSourceType.MOCK;
        }
        if (source.contains("historical") || source.contains("archive")) {
            return NewsSourceType.HISTORICAL;
        }
        if (url.startsWith("https://")) {
            return NewsSourceType.RSS;
        }
        return NewsSourceType.OTHER;
    }

    static DetectedEventType mapEventType(EventType eventType) {
        return switch (eventType) {
            case TAKE_PRIVATE_CONFIRMED -> DetectedEventType.GOING_PRIVATE;
            case TAKE_PRIVATE_RUMOR, ACQUISITION_RUMOR -> DetectedEventType.PROPOSAL;
            case CONFIRMED_DEAL -> DetectedEventType.DEFINITIVE_AGREEMENT;
            case MERGER_CONFIRMED -> DetectedEventType.MERGER;
            case ACQUISITION_CONFIRMED -> DetectedEventType.ACQUISITION;
            case TENDER_OFFER -> DetectedEventType.TENDER_OFFER;
            case DEBT_TENDER_OFFER -> DetectedEventType.DEBT_TENDER_OFFER;
            case STRATEGIC_ALTERNATIVES -> DetectedEventType.STRATEGIC_ALTERNATIVES;
            case OFFERING_OR_DILUTION -> DetectedEventType.OFFERING_OR_DILUTION;
            case BANKRUPTCY_RISK -> DetectedEventType.BANKRUPTCY_RISK;
            case NOISE, UNKNOWN -> DetectedEventType.OTHER;
        };
    }

    static ReviewStatus mapReviewStatus(EventStatus status) {
        return ReviewStatus.valueOf(status.name());
    }

    private String join(List<String> values) {
        return String.join("|", values);
    }

    /**
     * The target's ticker, or null.
     *
     * <p>The article's own ticker is the symbol of the company the piece is about, which for a deal
     * release is the party that issued it. In an active-voice announcement — "<buyer> to Acquire
     * <target>" — that is the buyer, so using it as the target's ticker labelled alerts with the
     * acquirer and charted the acquirer's stock: MSFT for a deal whose target was Activision, JNJ
     * for Ollin Biosciences, SWAG for Harte Hanks. Measured over 30 days of stored events, this
     * fallback, not the analyzer's own extraction, produced 101 of the 103 cases where the target
     * and buyer tickers came out identical.
     *
     * <p>The analyzer's extraction is still trusted, because it ties a ticker to the target's name
     * in the text. Where it finds none and the headline announces an acquisition, the honest answer
     * is nothing -- the article-level symbol is as often the buyer's, in either voice:
     * the AI review resolves the target name against SEC's company list downstream. The buyer's
     * symbol is not lost — enrichment keeps it, and alerts show it on the Buyer line.
     */
    private String targetTickerOf(AnalysisResult analysisResult, NewsEvent newsEvent) {
        if (analysisResult.targetTicker() != null && !analysisResult.targetTicker().isBlank()) {
            return analysisResult.targetTicker();
        }
        return RuleBasedNewsAnalyzer.namesAnAcquisition(newsEvent.headline()) ? null : newsEvent.ticker();
    }

    private String bestValue(String extractedValue, String fallback) {
        if (extractedValue != null && !extractedValue.isBlank()) {
            return extractedValue;
        }
        return fallback;
    }

    private String truncateArticleText(String value) {
        if (value == null || value.length() <= MAX_ARTICLE_TEXT_LENGTH) {
            return value;
        }
        return value.substring(0, MAX_ARTICLE_TEXT_LENGTH);
    }

    private CandidateScoringService.CandidateScore applyTierCap(
            CandidateScoringService.CandidateScore score,
            com.parsernews.persistence.SourceTier tier
    ) {
        if (tier != com.parsernews.persistence.SourceTier.NOISY) {
            return score;
        }
        if (score.strength() != com.parsernews.persistence.CandidateStrength.HIGH) {
            return score;
        }
        return new CandidateScoringService.CandidateScore(
                60,
                com.parsernews.persistence.CandidateStrength.MEDIUM,
                score.reason() + " [capped to MEDIUM: NOISY source tier]"
        );
    }

    public static String urlHash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is not available", exception);
        }
    }
}
