package com.processing.terminalsimulator.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.processing.common.dto.terminalsimulator.TerminalScenario;
import com.processing.common.dto.terminalsimulator.TransactionType;
import com.processing.terminalsimulator.model.PartofDay;
import com.processing.terminalsimulator.service.ScenarioTaskGenerator.TransactionTask;
import java.util.Collections;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ScenarioTaskGeneratorTest {
    private final ScenarioTaskGenerator generator = new ScenarioTaskGenerator();

    @Test
    void continuousNormalMatchesDaytimeBatch() {
        TransactionTask normal = new TransactionTask(TransactionType.NORMAL, PartofDay.DAY);
        assertEquals(normal, generator.generateSingleTask(TransactionType.NORMAL));
        assertEquals(Collections.nCopies(5, normal), generator.generateTasks(TerminalScenario.normal, 5));
    }

    @Test
    void mixedBatchHasExpectedProportions() {
        var counts = generator.generateTasks(TerminalScenario.mixed, 100).stream()
                .collect(Collectors.groupingBy(TransactionTask::type, Collectors.counting()));
        assertEquals(Map.of(TransactionType.NORMAL, 70L, TransactionType.HIGH_VALUE, 15L,
                TransactionType.ALMOST_DAILY_LIMIT, 10L, TransactionType.BLOCKED, 5L), counts);
    }

    @Test
    void oddNightBatchKeepsAllRequestsAtNight() {
        var tasks = generator.generateTasks(TerminalScenario.night_time, 5);
        assertEquals(5, tasks.size());
        assertEquals(2, Collections.frequency(tasks, new TransactionTask(TransactionType.NORMAL, PartofDay.NIGHT)));
        assertEquals(3, Collections.frequency(tasks, new TransactionTask(TransactionType.HIGH_VALUE, PartofDay.NIGHT)));
    }
}
