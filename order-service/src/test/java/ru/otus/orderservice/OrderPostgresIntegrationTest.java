package ru.otus.orderservice;

import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.response.MockRestResponseCreators;
import org.springframework.test.web.client.match.MockRestRequestMatchers;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ru.otus.orderservice.domain.OrderEntity;
import ru.otus.orderservice.service.OrderService;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.springframework.security.access.AccessDeniedException;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false",
        "outbox.poll-interval-ms=3600000",
        "security.jwt.secret=0123456789abcdef0123456789abcdef0123456789abcdef"
})
@Import(OrderPostgresIntegrationTest.TestRestClientConfiguration.class)
class OrderPostgresIntegrationTest {
    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("orders").withUsername("orders").withPassword("orders");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.kafka.bootstrap-servers", () -> "localhost:19092");
    }

    @Autowired OrderService orders;
    @Autowired ru.otus.orderservice.service.IdempotentOrderService idempotent;
    @Autowired JdbcClient jdbc;
    @Autowired RestClient.Builder restClientBuilder;
    private MockRestServiceServer participants;

    @TestConfiguration
    static class TestRestClientConfiguration {
        @Bean
        @Primary
        RestClient.Builder sagaRestClientBuilder() {
            return RestClient.builder();
        }
    }

    @BeforeEach
    void clean() {
        jdbc.sql("TRUNCATE order_idempotency, outbox_events, payment_events, customer_orders RESTART IDENTITY CASCADE").update();
        participants = MockRestServiceServer.bindTo(restClientBuilder).build();
        expectSuccess("http://localhost:8001/billing/orders/1/charge", HttpMethod.POST);
        expectSuccess("http://localhost:8003/inventory/reservations", HttpMethod.POST);
        expectCourier("http://localhost:8004/delivery/reservations");
    }

    @Test
    void liquibaseCreatesSchemaAndSagaPersistsConfirmedOrderWithoutPublishingLegacyCreateEvent() {
        OrderEntity created = orders.create(7, "buyer@example.com", "test-token", "SKU-1", 1,
                "slot-1", new BigDecimal("50.00"));
        assertThat(created.status()).isEqualTo("CONFIRMED");
        assertThat(created.sku()).isEqualTo("SKU-1");
        assertThat(created.quantity()).isEqualTo(1);
        assertThat(created.courierId()).isEqualTo("courier-001");
        assertThat(jdbc.sql("SELECT count(*) FROM order_saga_steps WHERE order_id=:id AND state='COMPLETED'")
                .param("id", created.id()).query(Long.class).single()).isEqualTo(3L);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE topic='orders.created'")
                .query(Long.class).single()).isZero();
        participants.verify();
    }

    @Test
    void legacyCreateRetainsAcceptedOrderAndOutboxEvent() {
        OrderEntity created = orders.createLegacy(7, "buyer@example.com", new BigDecimal("50.00"));
        assertThat(created.status()).isEqualTo("PENDING");
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events WHERE topic='orders.created'")
                .query(Long.class).single()).isEqualTo(1L);
    }

    @Test
    void foreignOrderAccessIsDenied() {
        OrderEntity created = orders.create(7, "buyer@example.com", "test-token", "SKU-1", 1,
                "slot-1", new BigDecimal("50.00"));
        assertThatThrownBy(() -> orders.getOwned(created.id(), 8)).isInstanceOf(AccessDeniedException.class);
        participants.verify();
    }

    @Test
    void replayKeepsOriginalBodyEvenAfterPaymentAndRejectsChangedPrice() {
        String original = idempotent.create(7, "buyer@example.com", "key-1", new BigDecimal("50.00"));
        orders.applyPayment("payment-1", 1, 7, new BigDecimal("50.00"), "PAID");
        assertThat(idempotent.create(7, "buyer@example.com", "key-1", new BigDecimal("50.0")))
                .isEqualTo(original);
        assertThatThrownBy(() -> idempotent.create(7, "buyer@example.com", "key-1", new BigDecimal("60.00")))
                .isInstanceOf(ru.otus.orderservice.service.IdempotentOrderService.IdempotencyConflictException.class);
        assertThat(jdbc.sql("SELECT count(*) FROM customer_orders").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void concurrentRetriesCreateOneOrderAndOneOutboxEvent() throws Exception {
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var start = new java.util.concurrent.CountDownLatch(1);
            var calls = new java.util.ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 8; i++) calls.add(pool.submit(() -> {
                start.await();
                return idempotent.create(7, "buyer@example.com", "parallel", new BigDecimal("50.00"));
            }));
            start.countDown();
            String first = calls.getFirst().get(20, java.util.concurrent.TimeUnit.SECONDS);
            for (var call : calls) assertThat(call.get(20, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(first);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM customer_orders").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM outbox_events").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void failedTransactionCanBeRetriedAndKeysAreScopedToUser() {
        assertThatThrownBy(() -> idempotent.create(7, "", "retry", new BigDecimal("50.00")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(jdbc.sql("SELECT count(*) FROM order_idempotency").query(Long.class).single()).isZero();
        String first = idempotent.create(7, "buyer@example.com", "retry", new BigDecimal("50.00"));
        String otherUser = idempotent.create(8, "other@example.com", "retry", new BigDecimal("50.00"));
        String otherKey = idempotent.create(7, "buyer@example.com", "new", new BigDecimal("50.00"));
        assertThat(otherUser).isNotEqualTo(first);
        assertThat(otherKey).isNotEqualTo(first);
        assertThat(jdbc.sql("SELECT count(*) FROM customer_orders").query(Long.class).single()).isEqualTo(3);
    }

    private void expectSuccess(String url, HttpMethod method) {
        participants.expect(MockRestRequestMatchers.requestTo(url))
                .andExpect(MockRestRequestMatchers.method(method))
                .andRespond(MockRestResponseCreators.withSuccess());
    }

    private void expectCourier(String url) {
        participants.expect(MockRestRequestMatchers.requestTo(url))
                .andExpect(MockRestRequestMatchers.method(HttpMethod.POST))
                .andRespond(MockRestResponseCreators.withSuccess(
                        "{\"orderId\":1,\"courierId\":\"courier-001\",\"slot\":\"slot-1\"}",
                        org.springframework.http.MediaType.APPLICATION_JSON));
    }
}
