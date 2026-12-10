package com.processing.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.util.SerializationUtils;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
class TransactionFlowIT {
    private static final Network NET = Network.newNetwork();
    private static final String MAIN = "transaction-log";
    private static final String DLQ = "transaction-log-dlq";
    private static final int AMOUNT = 1200;

    @Container
    static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NET).withNetworkAliases("db")
            .withCopyFileToContainer(MountableFile.forClasspathResource("databases.sql"),
                    "/docker-entrypoint-initdb.d/databases.sql");

    @Container
    static final GenericContainer<?> BROKER = new GenericContainer<>("rabbitmq:3.13-management")
            .withNetwork(NET).withNetworkAliases("broker").withExposedPorts(5672)
            .withEnv("RABBITMQ_DEFAULT_USER", "smp").withEnv("RABBITMQ_DEFAULT_PASS", "smp")
            .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1));

    @Container
    static final GenericContainer<?> STUBS = new GenericContainer<>("wiremock/wiremock:3.10.0")
            .withNetwork(NET).withNetworkAliases("stubs").withExposedPorts(8080)
            .withCopyFileToContainer(MountableFile.forClasspathResource("stubs.json"),
                    "/home/wiremock/mappings/stubs.json")
            .waitingFor(Wait.forHttp("/__admin/mappings"));

    @Container
    static final GenericContainer<?> CARDS = service("card-management", "cards");

    @Container
    static final GenericContainer<?> AUTH = service("authorization", "auth")
            .dependsOn(CARDS, STUBS)
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://stubs:8080");

    @Container
    static final GenericContainer<?> LOGGER = service("transaction-logger", "journal")
            // Same Java serialization as Switch and the project's isolated Compose stack.
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true");

    @Container
    static final GenericContainer<?> SWITCH = service("switch", "test")
            .dependsOn(AUTH, LOGGER, STUBS)
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080")
            .withEnv("MERCHANT_URL", "http://stubs:8080");

    private static GenericContainer<?> service(String name, String database) {
        String jar = "../%s/target/%s-%s.jar".formatted(name, name, System.getProperty("service.version"));
        return new GenericContainer<>("eclipse-temurin:21-jre")
                .dependsOn(DB, BROKER).withNetwork(NET).withNetworkAliases(name)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app.jar")
                .withCommand("java", "-Xmx256m", "-jar", "/app.jar")
                .withEnv("SERVER_PORT", "8080").withExposedPorts(8080)
                .withEnv("SPRING_RABBITMQ_HOST", "broker")
                .withEnv("POSTGRES_HOST", "db").withEnv("POSTGRES_DB", database)
                .withEnv("POSTGRES_USER", DB.getUsername()).withEnv("POSTGRES_PASSWORD", DB.getPassword())
                .waitingFor(Wait.forHttp("/actuator/health"));
    }

    private static JdbcTemplate database(String name) {
        String url = "jdbc:postgresql://%s:%d/%s".formatted(DB.getHost(), DB.getMappedPort(5432), name);
        return new JdbcTemplate(new DriverManagerDataSource(url, DB.getUsername(), DB.getPassword()));
    }

    private final JdbcTemplate cards = database("cards");
    private final JdbcTemplate auth = database("auth");
    private final JdbcTemplate journal = database("journal");
    private final String pan = "400000%010d".formatted(ThreadLocalRandom.current().nextLong(10_000_000_000L));
    private final String stan = "%06d".formatted(ThreadLocalRandom.current().nextInt(1_000_000));
    private Connection connection;
    private Channel channel;

    @BeforeEach
    void reset() throws Exception {
        cards.execute("TRUNCATE cards, reservations, outbox_event RESTART IDENTITY CASCADE");
        auth.execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
        journal.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(BROKER.getHost());
        factory.setPort(BROKER.getMappedPort(5672));
        factory.setUsername("smp");
        factory.setPassword("smp");
        connection = factory.newConnection();
        channel = connection.createChannel();
        channel.queuePurge(MAIN);
        channel.queuePurge(DLQ);
    }

    @AfterEach
    void disconnect() throws Exception {
        if (connection != null) {
            connection.close();
        }
    }

    @Test
    void approvalCommitsUsageReservationAndJournalEntry() {
        cards.update("""
                INSERT INTO cards (id, pan, bin, cardholder_name, expiry_date, status, currency_code,
                                   daily_limit, monthly_limit, available_balance, issuer_id)
                VALUES (?, ?, '400000', 'IVAN IVANOV', ?, 'ACTIVE', '643', 5000, 50000, 12000, 'ISS001')
                """, UUID.randomUUID(), pan, YearMonth.now().plusYears(3).format(DateTimeFormatter.ofPattern("MMyy")));
        auth.queryForObject("SELECT setval('rrn_seq', ?, false)", Long.class,
                ThreadLocalRandom.current().nextInt(1, 99999));

        JsonNode response = client(SWITCH).post().uri("/api/internal/route")
                .contentType(MediaType.APPLICATION_JSON)
                .body("""
                        {"mti":"0100","stan":"%s","pan":"%s","processingCode":"000000",
                         "amount":%d,"currencyCode":"643","transmissionDateTime":"%s",
                         "terminalId":"TERM0001","terminalType":"POS","merchantId":"MERCH1234567890",
                         "mcc":"5411","acquirerId":"ACQ001"}
                        """.formatted(stan, pan, AMOUNT, Instant.now()))
                .retrieve().body(JsonNode.class);

        assertThat(response.path("status").asText()).as(response.toString()).isEqualTo("APPROVED");
        assertThat(response.path("stan").asText()).isEqualTo(stan);
        String rrn = response.path("rrn").asText();
        assertThat(rrn).matches("[0-9]{12}");
        assertThat(auth.queryForObject("""
                SELECT count(*) FROM limit_usage WHERE pan = ? AND daily_amount = ? AND monthly_amount = ?
                """, Integer.class, pan, AMOUNT, AMOUNT)).isOne();
        assertThat(cards.queryForObject("""
                SELECT count(*) FROM reservations WHERE pan = ? AND rrn = ?
                AND reservation_amount = ? AND status = 'RESERVED'
                """, Integer.class, pan, rrn, AMOUNT)).isOne();
        assertLogged(rrn);
        JsonNode binCalls = client(STUBS).post().uri("/__admin/requests/count")
                .body(Map.of("method", "GET", "url", "/api/bin/400000")).retrieve().body(JsonNode.class);
        assertThat(binCalls.path("count").asInt()).isOne();
    }

    private static RestClient client(GenericContainer<?> server) {
        // Avoid HTTP/2 cleartext upgrade on WireMock's admin endpoint.
        return RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                .baseUrl("http://" + server.getHost() + ":" + server.getMappedPort(8080)).build();
    }

    @Test
    void rejectsMalformedJsonThenProcessesNextDelivery() throws Exception {
        byte[] malformed = ("{\"stan\":\"" + stan + "\",").getBytes(StandardCharsets.UTF_8);
        publish("application/json", malformed);

        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(channel.messageCount(DLQ)).isOne());
        GetResponse rejected = channel.basicGet(DLQ, true);
        assertThat(rejected.getBody()).isEqualTo(malformed);
        var deaths = (List<?>) rejected.getProps().getHeaders().get("x-death");
        assertThat(deaths).hasSize(1);
        var death = (Map<?, ?>) deaths.getFirst();
        assertThat(death.get("reason").toString()).isEqualTo("rejected");
        assertThat(death.get("queue").toString()).isEqualTo(MAIN);
        assertThat(death.get("count")).isEqualTo(1L);
        assertThat(channel.messageCount(MAIN)).isZero();

        String rrn = "%012d".formatted(ThreadLocalRandom.current().nextLong(1_000_000_000_000L));
        Instant now = Instant.now();
        var valid = new TransactionRequest(UUID.randomUUID(), "0100", stan, rrn, pan, "000000",
                BigDecimal.valueOf(AMOUNT), "643", "TERM0001", "POS", "MERCH1234567890", "5411",
                "ACQ001", "ISS001", BigDecimal.valueOf(12), TransactionStatus.APPROVED, null,
                "ABC123", 10, now, now);
        publish("application/x-java-serialized-object", SerializationUtils.serialize(valid));
        assertLogged(rrn);
        assertThat(channel.messageCount(DLQ)).isZero();
    }

    private void publish(String type, byte[] body) throws Exception {
        channel.basicPublish("smp.transactions", "transaction.log",
                new AMQP.BasicProperties.Builder().contentType(type).build(), body);
    }

    private void assertLogged(String rrn) {
        await().atMost(5, SECONDS).pollInterval(100, MILLISECONDS).untilAsserted(() ->
                assertThat(journal.queryForObject("""
                        SELECT count(*) FROM transactions WHERE rrn = ? AND stan = ? AND pan = ?
                        AND status = 'APPROVED' AND amount = ? AND acquiring_fee = 12
                        """, Integer.class, rrn, stan, pan, AMOUNT)).isOne());
    }
}
