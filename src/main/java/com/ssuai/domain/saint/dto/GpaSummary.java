package com.ssuai.domain.saint.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Cumulative GPA summary block from ZCMB3W0017. The page renders two
 * such blocks: 학적부 (graduation-requirement basis) and 증명용
 * (external-certificate basis, which differs when courses were retaken
 * or P/F-converted). Both share the same six fields.
 *
 * <p>{@link GradesResponse} carries one of each; the dashboard/frontend
 * decides which to display where. The LLM-side compaction step takes the
 * 학적부 figures only (per task spec §6 #6) — never the per-row detail.
 */
public record GpaSummary(
        double requestedCredits,
        double earnedCredits,
        double gpaSum,
        double gpa,
        double arithmeticAverage,
        double passFailCredits
) {

    public GpaSummary {
        gpa = round2(gpa);
        arithmeticAverage = round2(arithmeticAverage);
        gpaSum = round2(gpaSum);
    }

    /**
     * Credits included in GPA calculation. P/F credits do not belong in the
     * GPA denominator, but an F does, although it earns no credits. A failed
     * P/F course stays in {@code requestedCredits} without showing up in
     * {@code passFailCredits}, so the denominator is then read back from
     * u-SAINT's own sum and average, in half-credit steps.
     */
    @JsonProperty("gpaCredits")
    public double gpaCredits() {
        return gpaCredits(requestedCredits, earnedCredits, passFailCredits, gpaSum, gpa);
    }

    static double gpaCredits(
            double requestedCredits, double earnedCredits, double passFailCredits, double gpaSum, double gpa) {
        if (gpa <= 0.0d || gpaSum <= 0.0d) {
            // No graded course yet: requested credits may be courses still in progress.
            return Math.max(0.0d, earnedCredits - passFailCredits);
        }
        double attempted = Math.max(0.0d, requestedCredits - passFailCredits);
        // The average has two decimals, so the read-back value can be 0.5 off when it is low and
        // credits are many. Attempted credits are exact: keep them when they give the same average.
        if (round2(gpaSum / attempted) == gpa) {
            return attempted;
        }
        return Math.round(gpaSum / gpa * 2.0d) / 2.0d;
    }

    private static double round2(double value) {
        return Math.round(value * 100.0d) / 100.0d;
    }
}
