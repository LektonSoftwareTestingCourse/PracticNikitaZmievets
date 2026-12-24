package com.processing.terminalsimulator.util;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class StanGeneratorTest {
    private final StanGenerator generator = new StanGenerator();

    @Test
    void maintainsIndependentSixDigitSequences() {
        assertEquals("000001", generator.getNextStan("TERM0001"));
        assertEquals("000001", generator.getNextStan("TERM0002"));
        assertEquals("000002", generator.getNextStan("TERM0001"));
    }

    @Test
    void concurrentRequestsGetDistinctNumbers() {
        Set<String> numbers = IntStream.range(0, 1500).parallel()
                .mapToObj(index -> generator.getNextStan("TERM0001"))
                .collect(Collectors.toSet());
        assertEquals(1500, numbers.size());
        assertEquals("001501", generator.getNextStan("TERM0001"));
    }
}
