package com.processing.apitests.transactions;

import com.processing.apitests.support.ApiTestBase;
import com.processing.apitests.support.Decline;
import com.processing.apitests.support.Endpoints;
import com.processing.apitests.support.Specs;
import com.processing.apitests.support.TestIds;
import com.processing.apitests.support.Waits;
import com.processing.apitests.support.data.AuthorizationRequestBuilder;
import com.processing.apitests.support.steps.CardSteps;
import com.processing.apitests.support.steps.TransactionSteps;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static io.restassured.module.jsv.JsonSchemaValidator.matchesJsonSchemaInClasspath;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@DisplayName("Журнал транзакций: появление и отсутствие асинхронного эффекта")
class TransactionJournalApiTest extends ApiTestBase {

    @Test
    @DisplayName("Сквозная цепочка: Gateway → Switch → Authorization → RabbitMQ → Logger → поиск через Gateway")
    void approvedTransactionReachesJournalAndIsSearchable() {
        // given
        String pan = CardSteps.activeCard(1_000_000);
        AuthorizationRequestBuilder request = AuthorizationRequestBuilder.purchase(pan, 150_000);

        // when
        JsonPath decision = TransactionSteps.authorize(request);

        // then
        Waits.untilDelivered().untilAsserted(() ->
                TransactionSteps.searchByPan(pan).body("total", equalTo(1)));

        given()
                .spec(Specs.gateway())
                .queryParam("pan", pan)
        .when()
                .get(Endpoints.TRANSACTIONS_SEARCH)
        .then()
                .statusCode(200)
                .body(matchesJsonSchemaInClasspath("schemas/transaction-search.json"))
                .body("transactions", hasSize(1))
                .body("transactions.find { it.stan == '" + request.stan() + "' }.rrn", equalTo(decision.getString("rrn")))
                .body("transactions.find { it.stan == '" + request.stan() + "' }.authCode",
                        equalTo(decision.getString("authCode")))
                .body("transactions[0].status", equalTo("APPROVED"))
                .body("transactions[0].amount", equalTo(150_000))
                .body("transactions[0].merchantId", equalTo(request.merchantId()))
                .body("transactions[0].issuerId", equalTo("ISS001"))
                .body("transactions[0].declineReason", nullValue());
    }

    @Test
    @DisplayName("Отказ тоже журналируется: DECLINED, причина, rrn = null")
    void declinedTransactionIsJournaled() {
        String pan = CardSteps.activeCard(1_000);
        AuthorizationRequestBuilder request = AuthorizationRequestBuilder.purchase(pan, 1_001);
        TransactionSteps.authorize(request);

        Waits.untilDelivered().untilAsserted(() ->
                TransactionSteps.searchByPan(pan)
                        .body("total", equalTo(1))
                        .body("transactions[0].status", equalTo("DECLINED"))
                        .body("transactions[0].declineReason", equalTo(Decline.INSUFFICIENT_FUNDS.reason()))
                        .body("transactions[0].rrn", nullValue())
                        .body("transactions[0].stan", equalTo(request.stan())));
    }

    @Test
    @DisplayName("Отсутствие эффекта: запрос, отклонённый валидацией Gateway, не попадает в журнал и не списывает средства")
    void rejectedRequestNeverReachesJournal() {
        // given
        String pan = CardSteps.activeCard(1_000_000);

        // when
        given()
                .spec(Specs.gateway())
                .body(AuthorizationRequestBuilder.purchase(pan, 100_000).with("mcc", "541").build())
        .when()
                .post(Endpoints.TRANSACTIONS)
        .then()
                .statusCode(400);

        // then
        Waits.duringAbsenceWindow().until(() -> TransactionSteps.countByPan(pan) == 0);
        assertEquals(1_000_000, CardSteps.balance(pan));
    }

    @Test
    @DisplayName("Отсутствие эффекта после отката: authorize + rollback → баланс восстановлен, повторного списания нет")
    void rolledBackReservationDoesNotChargeCard() {
        // given
        String pan = CardSteps.activeCard(1_000_000);
        String rrn = given()
                .spec(Specs.authorization())
                .body(AuthorizationRequestBuilder.purchase(pan, 300_000).issuerId("ISS001").build())
        .when()
                .post(Endpoints.INTERNAL_AUTHORIZE)
        .then()
                .statusCode(200)
                .extract().path("rrn");

        // when
        given()
                .spec(Specs.authorization())
                .body(Map.of("rrn", rrn, "pan", pan, "amount", 300_000))
        .when()
                .post(Endpoints.INTERNAL_ROLLBACK)
        .then()
                .statusCode(200)
                .body("status", equalTo("APPROVED"));

        // then
        Waits.duringAbsenceWindow().until(() -> CardSteps.balance(pan) == 1_000_000);
    }

    @Test
    @Tag(KNOWN_DEFECT)
    @DisplayName("[DISC-01] APPROVED с acquirerId из 11 символов должна попасть в журнал; факт: средства списаны, записи нет")
    void approvedTransactionWithLongAcquirerIdIsJournaled() {
        String pan = CardSteps.activeCard(1_000_000);
        AuthorizationRequestBuilder request = AuthorizationRequestBuilder.purchase(pan, 100_000)
                .with("acquirerId", "ACQ" + TestIds.digits(8));
        TransactionSteps.authorize(request);

        Waits.untilDelivered().untilAsserted(() ->
                TransactionSteps.searchByPan(pan).body("total", equalTo(1)));
    }
}
