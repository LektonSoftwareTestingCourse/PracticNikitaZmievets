package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import java.time.LocalDate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired LimitUsageRepository limits;

    private final String pan = "400000%010d".formatted(ThreadLocalRandom.current().nextLong(10_000_000_000L));
    private final LocalDate date = LocalDate.of(2026, 3, 12);

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
    }

    @Test
    void insertsFirstUsage() {
        assertThat(upsert(350)).isOne();
        assertUsage(350);
    }

    @Test
    void accumulatesOnSameRowUpToDailyLimit() {
        assertThat(upsert(350)).isOne();
        UUID id = assertUsage(350);

        assertThat(upsert(650)).isOne();
        assertThat(assertUsage(1000)).isEqualTo(id);
    }

    @Test
    void rejectsOneOverDailyLimitWithoutChangingAmounts() {
        assertThat(upsert(350)).isOne();
        UUID id = assertUsage(350);

        assertThat(upsert(651)).isZero();
        assertThat(assertUsage(350)).isEqualTo(id);
    }

    private int upsert(int amount) {
        return tx.execute(s -> limits.upsertLimitUsage(pan, date, BigDecimal.valueOf(amount),
                BigDecimal.valueOf(1000), BigDecimal.valueOf(10000)));
    }

    private UUID assertUsage(int expected) {
        return tx.execute(s -> {
            var rows = limits.findAll();
            assertThat(rows).hasSize(1);
            LimitUsage row = rows.getFirst();
            assertThat(row.getPan()).isEqualTo(pan);
            assertThat(row.getUsageDate()).isEqualTo(date);
            assertThat(row.getDailyAmount()).isEqualByComparingTo(BigDecimal.valueOf(expected));
            assertThat(row.getMonthlyAmount()).isEqualByComparingTo(BigDecimal.valueOf(expected));
            return row.getId();
        });
    }
}
