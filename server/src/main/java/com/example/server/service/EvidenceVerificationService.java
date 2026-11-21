package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import org.springframework.stereotype.Service;

import java.util.Locale;

@Service
public class EvidenceVerificationService {

    public AnalysisResult resolveTimedCitations(VideoContext context, AnalysisResult result) {
        if (context.version() == null || result == null) return result;
        var resolved = result.evidence().stream().flatMap(citation -> context.segments().stream()
                        .filter(segment -> segment.evidenceId() != null && (citation.evidenceId() == null
                                ? containsTimestamp(segment, citation.timestampMs())
                                : segment.evidenceId().equals(citation.evidenceId())))
                        .filter(segment -> (citation.source().equalsIgnoreCase("ASR") && !segment.transcript().isBlank())
                                || (citation.source().equalsIgnoreCase("OCR") && !segment.ocrTexts().isEmpty()))
                        .filter(segment -> textMatches(citation.content(), sourceText(segment, citation.source().toUpperCase(Locale.ROOT))))
                        .limit(1)
                        .map(segment -> new AnalysisResult.Evidence(segment.startMs(), citation.source(), citation.content(),
                                citation.claim(), segment.evidenceId(), segment.transcript().isBlank() ? null : segment.endMs())))
                .distinct().toList();
        return new AnalysisResult(result.title(), result.conclusions(), resolved, result.suggestions(), result.sections());
    }

    public boolean timestampCovered(VideoContext context, AnalysisResult.Evidence evidence) {
        return context != null && evidence != null && context.segments().stream()
                .anyMatch(segment -> containsTimestamp(segment, evidence.timestampMs()));
    }

    public boolean supported(VideoContext context, AnalysisResult.Evidence evidence) {
        if (context == null || evidence == null || evidence.content().isBlank()) return false;
        String source = evidence.source().toUpperCase(Locale.ROOT);
        // Enforce the model-output contract, not a substring of an invented source.
        if (!source.equals("ASR") && !source.equals("OCR") && !source.equals("ASR+OCR")) return false;

        return context.segments().stream()
                .filter(segment -> containsTimestamp(segment, evidence.timestampMs()))
                .filter(segment -> evidence.evidenceId() == null || evidence.evidenceId().equals(segment.evidenceId()))
                .map(segment -> sourceText(segment, source))
                .anyMatch(candidate -> textMatches(evidence.content(), candidate));
    }

    public boolean supportsClaim(VideoContext context,
                                 String claim,
                                 AnalysisResult.Evidence evidence) {
        return evidence != null
                && !normalize(claim).isEmpty()
                && normalize(claim).equals(normalize(evidence.claim()))
                && supported(context, evidence);
    }

    private boolean containsTimestamp(VideoContext.VideoSegment segment, long timestampMs) {
        return timestampMs >= segment.startMs() && timestampMs < segment.endMs();
    }

    private String sourceText(VideoContext.VideoSegment segment, String source) {
        if (source.equals("ASR+OCR")) {
            return segment.transcript() + " " + String.join(" ", segment.ocrTexts());
        }
        if (source.equals("ASR")) return segment.transcript();
        return String.join(" ", segment.ocrTexts());
    }

    private boolean textMatches(String evidence, String candidate) {
        String normalizedEvidence = normalize(evidence);
        String normalizedCandidate = normalize(candidate);
        return !normalizedEvidence.isEmpty()
                && !normalizedCandidate.isEmpty()
                && normalizedCandidate.contains(normalizedEvidence);
    }

    private String normalize(String value) {
        return value == null
                ? ""
                : value.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\p{S}\\s]+", "");
    }
}
