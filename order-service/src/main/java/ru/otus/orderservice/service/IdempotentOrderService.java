package ru.otus.orderservice.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.otus.orderservice.api.OrderResponse;

@Service
public class IdempotentOrderService {
    private final JdbcClient jdbc;
    private final OrderService orders;
    private final ObjectMapper mapper;

    public IdempotentOrderService(JdbcClient jdbc, OrderService orders, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.orders = orders;
        this.mapper = mapper;
    }

    @Transactional
    public String create(long userId, String email, String key, BigDecimal price) {
        if (key == null || !key.matches("[A-Za-z0-9._:-]{1,128}")) {
            throw new IllegalArgumentException("Idempotency-Key must contain 1-128 ASCII letters, digits, . _ : or -");
        }
        // PostgreSQL waits for a concurrent transaction with the same unique key.
        int inserted = jdbc.sql("INSERT INTO order_idempotency(user_id, request_key, price) VALUES (:user, :key, :price) " +
                        "ON CONFLICT (user_id, request_key) DO NOTHING")
                .param("user", userId).param("key", key).param("price", price).update();
        if (inserted == 0) {
            StoredResponse stored = jdbc.sql("SELECT price, response_body AS body FROM order_idempotency " +
                            "WHERE user_id=:user AND request_key=:key")
                    .param("user", userId).param("key", key).query(StoredResponse.class).single();
            if (stored.price().compareTo(price) != 0) {
                throw new IdempotencyConflictException();
            }
            return stored.body();
        }
        try {
            String body = mapper.writeValueAsString(OrderResponse.from(orders.createLegacy(userId, email, price)));
            jdbc.sql("UPDATE order_idempotency SET response_body=:body WHERE user_id=:user AND request_key=:key")
                    .param("body", body).param("user", userId).param("key", key).update();
            return body;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Could not serialize order response", e);
        }
    }

    public record StoredResponse(BigDecimal price, String body) {}

    public static class IdempotencyConflictException extends RuntimeException {
        public IdempotencyConflictException() { super("Idempotency-Key was already used with another price"); }
    }
}
