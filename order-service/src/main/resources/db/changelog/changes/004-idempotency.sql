--liquibase formatted sql
--changeset otus:orders-004
CREATE TABLE order_idempotency (
    user_id BIGINT NOT NULL,
    request_key VARCHAR(128) NOT NULL,
    price NUMERIC(19,2) NOT NULL,
    response_body TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (user_id, request_key)
);
--rollback DROP TABLE order_idempotency;
