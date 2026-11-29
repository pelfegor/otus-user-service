package ru.otus.orderservice.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import ru.otus.common.security.AuthenticatedUser;
import ru.otus.orderservice.service.IdempotentOrderService;

@RestController
@RequestMapping("/orders/idempotent")
public class IdempotentOrderController {
    private final IdempotentOrderService orders;

    public IdempotentOrderController(IdempotentOrderService orders) { this.orders = orders; }

    @PostMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> create(@AuthenticationPrincipal AuthenticatedUser user,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Request request) {
        return ResponseEntity.accepted().contentType(MediaType.APPLICATION_JSON)
                .body(orders.create(user.userId(), user.email(), key, request.price()));
    }

    public record Request(@NotNull @DecimalMin(value = "0", inclusive = false)
                          @Digits(integer = 17, fraction = 2) BigDecimal price) {}
}
