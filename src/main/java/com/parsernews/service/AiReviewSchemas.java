package com.parsernews.service;

import com.parsernews.persistence.AiReviewConfidence;
import com.parsernews.persistence.AiReviewVerdict;
import com.parsernews.persistence.ManualReviewReason;
import com.parsernews.persistence.ManualReviewStatus;

import java.util.List;
import java.util.Map;

/**
 * The JSON schemas and the price-verifier prompt shared by every analysis client.
 *
 * <p>They live here rather than inside one client because the review runs against more than one
 * engine: OpenAI when it is reachable and paid for, and the local Ollama model as a fallback. Both
 * must ask for the exact same structure, or a fallback review would not be comparable with — or
 * parseable by — the same code path.
 */
final class AiReviewSchemas {
    private AiReviewSchemas() {
    }

    static Map<String, Object> reviewSchema() {
        return Map.of(
                "type", "object",
                "additionalProperties", false,
                "properties", Map.of(
                        "verdict", Map.of("type", "string", "enum", enumNames(AiReviewVerdict.values())),
                        "confidence", Map.of("type", "string", "enum", enumNames(AiReviewConfidence.values())),
                        "tradablePublicTarget", Map.of("type", "boolean"),
                        "suggestedReviewStatus", Map.of("type", "string", "enum", enumNames(ManualReviewStatus.values())),
                        "suggestedReviewReason", Map.of("type", "string", "enum", enumNames(ManualReviewReason.values())),
                        "reason", Map.of("type", "string"),
                        "targetCompany", Map.of("type", List.of("string", "null")),
                        "acquirerCompany", Map.of("type", List.of("string", "null")),
                        "offerPricePerShare", Map.of("type", List.of("number", "null")),
                        "riskFlags", Map.of(
                                "type", "array",
                                "items", Map.of("type", "string")
                        )
                ),
                "required", List.of(
                        "verdict",
                        "confidence",
                        "tradablePublicTarget",
                        "suggestedReviewStatus",
                        "suggestedReviewReason",
                        "reason",
                        "targetCompany",
                        "acquirerCompany",
                        "offerPricePerShare",
                        "riskFlags"
                )
        );
    }

    static Map<String, Object> priceVerifierSchema() {
        return Map.of(
                "type", "object",
                "additionalProperties", false,
                "properties", Map.of(
                        "status", Map.of("type", "string",
                                "enum", List.of("VERIFIED", "CORRECTED", "NOT_A_CASH_PRICE", "NO_EVIDENCE")),
                        "verifiedPrice", Map.of("type", List.of("number", "null")),
                        "currency", Map.of("type", List.of("string", "null")),
                        "basis", Map.of("type", "string",
                                "enum", List.of("PER_SHARE", "PER_ADS", "PER_UNIT", "UNKNOWN")),
                        "quote", Map.of("type", "string"),
                        "note", Map.of("type", "string")
                ),
                "required", List.of("status", "verifiedPrice", "currency", "basis", "quote", "note")
        );
    }

    static String priceVerifierPrompt() {
        return """
                You are a meticulous fact-checker verifying ONE number: the per-share cash offer price
                that the TARGET's shareholders will receive in this M&A deal. You are given a candidate
                price extracted by an earlier pass; independently confirm or correct it from the evidence.

                Rules:
                - Find the exact per-share cash consideration for the company being ACQUIRED (the target),
                  not the acquirer, not a dividend, not EPS/earnings, not a 52-week or historical price.
                - "quote" MUST be the exact sentence (verbatim) from the evidence stating the price. If no
                  such sentence exists, quote must be empty.
                - status: VERIFIED if the candidate equals the price the evidence supports; CORRECTED if a
                  different value is correct (put it in verifiedPrice); NOT_A_CASH_PRICE if the deal is
                  all-stock / undisclosed / not a fixed cash-per-share amount; NO_EVIDENCE if the evidence
                  does not state any offer price.
                - basis: PER_SHARE, PER_ADS, PER_UNIT, or UNKNOWN. Watch for per-ADS vs per-share on
                  foreign targets — that is a common error.
                - verifiedPrice: the correct numeric per-share cash price, or null if none applies.
                - Never guess. If unsure, prefer NO_EVIDENCE with null verifiedPrice.
                Return only the requested structured JSON.
                """;
    }

    static String priceVerifierInput(
            String targetCompany, java.math.BigDecimal candidatePrice, String evidence) {
        return "TARGET (company being acquired): " + (targetCompany == null ? "unknown" : targetCompany)
                + "\nCANDIDATE per-share offer price to verify: "
                + (candidatePrice == null ? "none extracted yet" : candidatePrice.toPlainString())
                + "\n\nEVIDENCE:\n" + evidence;
    }

    static List<String> enumNames(Enum<?>[] values) {
        return java.util.Arrays.stream(values).map(Enum::name).toList();
    }
}
