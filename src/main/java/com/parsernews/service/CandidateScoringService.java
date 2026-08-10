package com.parsernews.service;

import com.parsernews.persistence.CandidateStrength;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Service
public class CandidateScoringService {
    private static final List<String> HIGH_SIGNALS = List.of(
            "definitive agreement",
            "merger agreement",
            "to be acquired by",
            "acquired by",
            "take private",
            "all-cash transaction",
            "enterprise value",
            // Active voice. Only the passive form was listed, so "X to Acquire Y" — the most common
            // M&A headline of all — scored NONE and could never be dispatched, while the identical
            // deal reported as "Y to be acquired by X" scored HIGH. These are no broader than
            // "acquired by" above, and HIGH deliberately defers the real filtering to the AI review.
            "to acquire",
            "to buy",
            "cash merger"
    );
    private static final List<String> MEDIUM_SIGNALS = List.of(
            "tender offer",
            "proposal to acquire",
            "acquisition proposal",
            "strategic alternatives",
            "go-private proposal",
            "go private",
            "going private"
    );
    /**
     * Contexts where an acquisition verb does not mean "a public company is being bought now".
     * Broadening the signal lists to the active voice pulled these in: law-firm solicitations that
     * quote the deal, deals that already closed, mineral/asset/stake purchases, and offerings.
     * Vetoing them here matters because this score sets group priority, i.e. what reaches Telegram.
     */
    private static final List<String> VETO_SIGNALS = List.of(
            // Law-firm / shareholder-suit solicitations, which quote the deal terms verbatim
            // Not "urges": a target board urging holders to reject a hostile tender offer is a live
            // merger-arb situation, not noise (Genco/Diana, Destination XL/Zodiac were lost to it).
            "class action", "shareholder alert", "investors to act", "law offices",
            "lawsuit", "investigate",
            // Already done — the move has happened
            "completes acquisition", "completed the acquisition", "closes acquisition",
            "completion of the acquisition", "closing of the acquisition",
            // Not a whole-company buyout
            "option agreement", "option to acquire", "option deal", "mineral", "mining claim",
            "minority stake", "minority interest", "remaining stake", "remaining share",
            "divestiture", "asset purchase", "stake in",
            // Physical assets rather than a company: mining ground, ships, storefronts. Safe to veto
            // on the headline — "intellectual property" lives in bodies, not in deal headlines.
            "property", "hectare", "vessel", "dispensary", "auction", "restructuring",
            // Capital-markets noise. Not "private placement": a real merger agreement can be
            // announced alongside concurrent financing (Boundless Bio/Serapha was lost to it).
            "initial public offering", "stock option"
    );

    private static final List<String> LOW_SIGNALS = List.of(
            "rumor",
            "exploring sale",
            "considering sale",
            "interest from"
    );

    public CandidateScore score(String headline, String body) {
        String text = ((headline == null ? "" : headline) + " " + (body == null ? "" : body))
                .toLowerCase(Locale.ROOT);
        if (NewsTextPatterns.isRoundupAggregator(headline, body)) {
            return new CandidateScore(0, CandidateStrength.NONE, "Roundup/aggregator article, not primary source.");
        }
        // Veto on the headline only: a genuine deal release can mention "intellectual property" or a
        // class-action risk factor in its body, but a headline that announces a law-firm alert, a
        // completed deal or a mineral-option purchase is not a live takeover signal.
        String headlineText = (headline == null ? "" : headline).toLowerCase(Locale.ROOT);
        String veto = VETO_SIGNALS.stream().filter(headlineText::contains).findFirst().orElse(null);
        if (veto != null) {
            return new CandidateScore(0, CandidateStrength.NONE, "Not a live takeover signal: \"" + veto + "\".");
        }
        List<String> matchedHigh   = dedup(HIGH_SIGNALS.stream().filter(text::contains).toList());
        List<String> matchedMedium = dedup(MEDIUM_SIGNALS.stream().filter(text::contains).toList());
        List<String> matchedLow    = dedup(LOW_SIGNALS.stream().filter(text::contains).toList());

        if (matchedHigh.isEmpty() && matchedMedium.isEmpty() && matchedLow.isEmpty()) {
            return new CandidateScore(0, CandidateStrength.NONE, "No deterministic M&A candidate scoring signals matched.");
        }

        // Accumulate: primary tier at full weight, lower tiers at reduced weight
        int rawScore = matchedHigh.size() * 90
                + matchedMedium.size() * (matchedHigh.isEmpty() ? 60 : 20)
                + matchedLow.size()    * (matchedHigh.isEmpty() && matchedMedium.isEmpty() ? 30 : 10);
        int score = Math.min(rawScore, 200);

        CandidateStrength strength = !matchedHigh.isEmpty() ? CandidateStrength.HIGH
                : !matchedMedium.isEmpty()                  ? CandidateStrength.MEDIUM
                :                                             CandidateStrength.LOW;

        List<String> all = new ArrayList<>(matchedHigh);
        all.addAll(matchedMedium);
        all.addAll(matchedLow);
        return new CandidateScore(score, strength, "Matched " + strength + " signals: " + all + ".");
    }

    /** Remove signals that are substrings of another matched signal (avoid double-counting). */
    private static List<String> dedup(List<String> signals) {
        return signals.stream()
                .filter(s -> signals.stream().noneMatch(other -> other != s && other.contains(s)))
                .toList();
    }

    public record CandidateScore(
            int score,
            CandidateStrength strength,
            String reason
    ) {
    }
}
