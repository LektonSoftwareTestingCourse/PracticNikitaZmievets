package com.processing.e2e.tests;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.restassured.response.Response;
import org.awaitility.core.ConditionTimeoutException;
import org.testng.annotations.BeforeClass;
import org.testng.annotations.Test;
import org.testng.asserts.SoftAssert;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class PaymentE2eTest {
    private static final String GATEWAY = "http://localhost:8080";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final AtomicInteger NEXT = new AtomicInteger(ThreadLocalRandom.current().nextInt(1000000));

    @BeforeClass
    public void ready() {
        await().atMost(90, SECONDS).ignoreExceptions()
                .until(() -> given().baseUri(GATEWAY).get("/health").statusCode() == 200);
    }

    @Test(description = "SC-001")
    public void purchase() throws Exception {
        new Payment(1500, 50000).verify("00");
    }

    @Test(description = "SC-002")
    public void insufficientFunds() throws Exception {
        new Payment(11000, 50000).verify("51");
    }

    @Test(description = "SC-003")
    public void dailyLimit() throws Exception {
        new Payment(1500, 1000).verify("61");
    }

    @Test(description = "SC-004")
    public void rollbackOnce() throws Exception {
        Payment payment = new Payment(1500, 50000);
        payment.verify("00");
        payment.rollback(200);
        payment.rollback(409);
        payment.check.assertAll();
    }

    @Test(description = "SC-005")
    public void authorizationUnavailable() throws Exception {
        Payment payment = new Payment(1500, 50000);
        try {
            docker("stop");
            payment.verify("05");
        } finally {
            docker("start");
            await().atMost(150, SECONDS).pollInterval(1, SECONDS).ignoreExceptions()
                    .until(() -> given().get("http://localhost:8083/health").statusCode() == 200);
        }
    }

    private static void docker(String action) throws Exception {
        String container = System.getenv().getOrDefault("AUTH_CONTAINER", "smp-authorization");
        Process process = new ProcessBuilder("docker", action, container)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(60, SECONDS), action);
        assertEquals(process.exitValue(), 0, action);
    }

    private static Response post(String path, Object body) {
        Response result = given().baseUri(GATEWAY).contentType("application/json").body(body).post(path);
        System.out.println(Instant.now() + " POST " + path + " " + result.statusCode() + " " + result.asString());
        return result;
    }

    private static class Payment {
        final String stan = "%06d".formatted(NEXT.getAndIncrement() % 1000000);
        final String terminal = UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        final SoftAssert check = new SoftAssert();
        final String pan;
        final int amount;
        String rrn;

        Payment(int amount, int dailyLimit) {
            this.amount = amount;
            Response card = post("/api/cards", Map.of("bin", "400000", "cardholderName", "PAYMENT TEST",
                    "currencyCode", "643", "initialBalance", 10000, "dailyLimit", dailyLimit, "monthlyLimit", 500000));
            assertEquals(card.statusCode(), 201, card.asString());
            pan = card.jsonPath().getString("pan");
        }

        void verify(String code) throws Exception {
            var request = Map.ofEntries(Map.entry("mti", "0100"), Map.entry("processingCode", "000000"),
                    Map.entry("stan", stan), Map.entry("terminalId", terminal), Map.entry("pan", pan),
                    Map.entry("amount", amount), Map.entry("currencyCode", "643"), Map.entry("mcc", "5411"),
                    Map.entry("merchantId", "MERCH0000000001"), Map.entry("acquirerId", "ACQ001"),
                    Map.entry("transmissionDateTime", Instant.now().toString()));
            System.out.println(JSON.writeValueAsString(request));
            Response response = post("/api/transactions", request);
            assertEquals(response.statusCode(), 200, response.asString());
            var body = response.jsonPath();
            boolean approved = code.equals("00");
            String status = approved ? "APPROVED" : "DECLINED";
            check.assertEquals(body.getString("status"), status, "status");
            check.assertEquals(body.getString("responseCode"), code, "responseCode");
            check.assertEquals(body.getString("stan"), stan, "stan");
            if (code.equals("05")) {
                check.assertEquals(body.getString("declineReason"), "Authorization service unavailable");
            }
            rrn = body.getString("rrn");
            String auth = body.getString("authCode");
            if (approved) {
                check.assertTrue(rrn != null && rrn.matches("[0-9]{12}"), "rrn");
                check.assertTrue(auth != null && auth.matches("[A-Za-z0-9]{6}"), "authCode");
            } else {
                check.assertNull(rrn, "rrn");
                check.assertNull(auth, "authCode");
            }
            state(approved ? amount : 0, approved ? "RESERVED" : null);
            try {
                var trace = await().atMost(5, SECONDS);
                if (!approved) {
                    trace = trace.during(2, SECONDS);
                }
                trace.untilAsserted(() -> verifyTrace(status, auth, approved));
            } catch (ConditionTimeoutException timeout) {
                check.fail(timeout.getMessage());
            }
            check.assertAll();
        }

        void verifyTrace(String status, String auth, boolean approved) throws Exception {
            JsonNode row = snapshot();
            assertEquals(row.path("logs").asInt(), 1, row.toString());
            assertEquals(row.path("status").asText(), status);
            assertEquals(row.path("amount").asInt(), amount);
            assertEquals(row.path("rrn").asText(null), rrn);
            assertEquals(row.path("auth").asText(null), auth);
            assertEquals(row.path("notifications").asInt(), approved ? 1 : 0);
        }

        void rollback(int expected) throws Exception {
            Response response = post("/api/cards/" + pan + "/rollback", Map.of("pan", pan, "rrn", rrn, "amount", amount));
            check.assertEquals(response.statusCode(), expected, "rollback");
            state(0, "ROLLED_BACK");
            var events = await().atMost(5, SECONDS);
            if (expected == 409) {
                events = events.during(2, SECONDS);
            }
            events.untilAsserted(() -> {
                JsonNode row = snapshot();
                assertEquals(row.path("refunds").asInt(), 1, row.toString());
                assertEquals(row.path("logs").asInt(), 1);
            });
        }

        void state(int debit, String reservation) throws Exception {
            var card = given().baseUri(GATEWAY).get("/api/cards/" + pan).then().statusCode(200).extract().jsonPath();
            check.assertEquals(card.getInt("availableBalance"), 10000 - debit, "availableBalance");
            JsonNode row = snapshot();
            check.assertEquals(row.path("balance").asInt(), 10000 - debit, "DB balance");
            check.assertEquals(row.path("reservation").asText(null), reservation, "reservation");
            check.assertEquals(row.path("reserved").asInt(), reservation == null ? 0 : amount, "reserved");
            check.assertEquals(row.path("reservation_rrn").asText(null), rrn, "reservation rrn");
            if (!"ROLLED_BACK".equals(reservation)) {
                check.assertEquals(row.path("daily").asInt(), debit, "daily");
                check.assertEquals(row.path("monthly").asInt(), debit, "monthly");
            }
        }

        JsonNode snapshot() throws Exception {
            String sql = """
                    select row_to_json(s) from (
                      select c.available_balance balance, l.daily_amount daily, l.monthly_amount monthly,
                             r.status reservation, r.rrn reservation_rrn, r.reservation_amount reserved,
                             t.status, t.amount, t.rrn, t.auth_code auth,
                             (select count(*) from transactions where pan=c.pan) logs,
                             (select count(*) from card_notifications where payload->>'pan'=c.pan
                               and event_type='CardServiceReserveEvent') notifications,
                             (select count(*) from card_notifications where payload->>'pan'=c.pan
                               and event_type='CardServiceRollbackEvent') refunds
                      from cards c left join limit_usage l using(pan) left join reservations r using(pan)
                      left join transactions t on t.pan=c.pan and t.stan=? and t.terminal_id=?
                      where c.pan=?
                    ) s
                    """;
            var env = System.getenv();
            String url = "jdbc:postgresql://localhost:" + env.getOrDefault("DB_PORT", "5432")
                    + "/" + env.getOrDefault("DB_NAME", "smp_db");
            try (var db = DriverManager.getConnection(url, env.getOrDefault("DB_USER", "smp_user"),
                    env.getOrDefault("DB_PASSWORD", "smp_password"));
                 var statement = db.prepareStatement(sql)) {
                statement.setString(1, stan);
                statement.setString(2, terminal);
                statement.setString(3, pan);
                try (var rows = statement.executeQuery()) {
                    assertTrue(rows.next(), pan);
                    String result = rows.getString(1);
                    System.out.println(Instant.now() + " DB " + stan + " " + result);
                    assertFalse(rows.next(), "Duplicate rows for " + pan);
                    return JSON.readTree(result);
                }
            }
        }
    }
}
