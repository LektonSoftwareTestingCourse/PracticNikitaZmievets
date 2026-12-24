package com.processing.transactionlogger.specification;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class DateRangeValidatorTest {
    @Test
    void allowsOpenAndInclusiveRangesButRejectsReversedDates() {
        DateRangeValidator validator = new DateRangeValidator();
        TransactionFilter filter = new TransactionFilter();
        LocalDate day = LocalDate.of(2026, 12, 31);
        assertTrue(validator.isValid(filter, null));
        filter.setDateFrom(day);
        assertTrue(validator.isValid(filter, null));
        filter.setDateTo(day.plusDays(1));
        assertTrue(validator.isValid(filter, null));
        filter.setDateTo(day);
        assertTrue(validator.isValid(filter, null));
        filter.setDateTo(day.minusDays(1));
        assertFalse(validator.isValid(filter, null));
        filter.setDateFrom(null);
        assertTrue(validator.isValid(filter, null));
    }
}
