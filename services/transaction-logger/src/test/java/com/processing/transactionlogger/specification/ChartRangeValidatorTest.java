package com.processing.transactionlogger.specification;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class ChartRangeValidatorTest {
    private final ChartRangeValidator validator = new ChartRangeValidator();
    private final ChartsFilter filter = new ChartsFilter();
    private final Instant midnight = Instant.parse("2026-12-01T00:00:00Z");

    @Test
    void acceptsMissingBounds() {
        assertTrue(validator.isValid(filter, null));
        filter.setFrom(midnight);
        assertTrue(validator.isValid(filter, null));
        filter.setFrom(null);
        filter.setTo(midnight);
        assertTrue(validator.isValid(filter, null));
    }

    @Test
    void rejectsOnlyReversedBoundsAroundMidnight() {
        filter.setTo(midnight);
        filter.setFrom(midnight.minusNanos(1));
        assertTrue(validator.isValid(filter, null));
        filter.setFrom(midnight);
        assertTrue(validator.isValid(filter, null));
        filter.setFrom(midnight.plusNanos(1));
        assertFalse(validator.isValid(filter, null));
    }
}
