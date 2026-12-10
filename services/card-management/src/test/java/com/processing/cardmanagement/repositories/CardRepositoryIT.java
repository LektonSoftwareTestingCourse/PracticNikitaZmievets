package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.springframework.context.annotation.Import;
import java.time.Instant;
import java.time.YearMonth;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
@Import({CardRepositoryPersistenceAdapter.class, CardExpiryDateMapper.class, CardPersistenceMapperImpl.class})
class CardRepositoryIT {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    @Autowired CardRepository cards;

    private final String pan = "400000%010d".formatted(ThreadLocalRandom.current().nextLong(10_000_000_000L));

    @BeforeEach
    void reset() {
        jdbc.execute("TRUNCATE cards RESTART IDENTITY CASCADE");
    }

    @Test
    void readsAllFieldsAfterCommit() {
        Card original = card(CardStatus.ACTIVE);
        tx.executeWithoutResult(s -> cards.create(original));

        Card found = tx.execute(s -> cards.findByPan(pan).orElseThrow());
        assertThat(found).isEqualTo(original);
    }

    @Test
    void rejectsDuplicateActivePanAndKeepsOriginal() {
        Card original = card(CardStatus.ACTIVE);
        tx.executeWithoutResult(s -> cards.create(original));

        assertThatThrownBy(() -> tx.executeWithoutResult(s -> cards.create(card(CardStatus.ACTIVE))))
                .isInstanceOf(PanCollisionException.class);

        Card found = tx.execute(s -> cards.findByPan(pan).orElseThrow());
        assertThat(found).isEqualTo(original);
    }

    @Test
    void reusesDeletedPanWithoutRemovingHistory() {
        tx.executeWithoutResult(s -> cards.create(card(CardStatus.DELETED)));
        Card replacement = card(CardStatus.ACTIVE);

        tx.executeWithoutResult(s -> cards.create(replacement));

        tx.executeWithoutResult(s -> {
            assertThat(cards.findByPan(pan)).contains(replacement);
            assertThat(jdbc.queryForList("SELECT status FROM cards WHERE pan = ?", String.class, pan))
                    .containsExactlyInAnyOrder("ACTIVE", "DELETED");
        });
    }

    private Card card(CardStatus status) {
        return new Card(UUID.randomUUID(), pan, "400000", "IVAN IVANOV", YearMonth.of(2032, 6),
                status, "643", BigDecimal.valueOf(5000), BigDecimal.valueOf(50000),
                BigDecimal.valueOf(12000), "ISS001", Instant.parse("2025-03-01T12:00:00Z"));
    }
}
