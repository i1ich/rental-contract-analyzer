package com.leaselens.service;

import com.leaselens.model.AnalysisResult;
import com.leaselens.model.Finding;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Holds the model to the result's contract: {@code severity} is one of the three known values and
 * the text fields are never null. The prompt asks for this, but a model's output is input.
 */
public final class FindingNormalizer {

    private static final Set<String> SEVERITIES = Set.of("red", "yellow", "green");
    /** Shown as "A revisar": neither alarms about nor vouches for a clause nobody rated. */
    private static final String UNKNOWN_SEVERITY = "yellow";

    private FindingNormalizer() {}

    /** Fixes {@code result} in place and returns how many severities had to be replaced. */
    public static int normalize(AnalysisResult result) {
        if (result.getSummary() == null) result.setSummary("");
        if (result.getFindings() == null) result.setFindings(List.of());
        int replaced = 0;
        for (Finding finding : result.getFindings()) {
            String severity = finding.getSeverity() == null
                    ? "" : finding.getSeverity().trim().toLowerCase(Locale.ROOT);
            if (!SEVERITIES.contains(severity)) {
                severity = UNKNOWN_SEVERITY;
                replaced++;
            }
            finding.setSeverity(severity);
            finding.setClauseQuote(orEmpty(finding.getClauseQuote()));
            finding.setLocation(orEmpty(finding.getLocation()));
            finding.setPlainExplanation(orEmpty(finding.getPlainExplanation()));
            finding.setWhyItMatters(orEmpty(finding.getWhyItMatters()));
        }
        return replaced;
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
