package ru.otus.orderservice.api;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.bind.support.WebDataBinderFactory;
import ru.otus.common.security.AuthenticatedUser;
import ru.otus.orderservice.service.IdempotentOrderService;
import java.math.BigDecimal;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class IdempotentOrderControllerTest {
    private final IdempotentOrderService service = mock(IdempotentOrderService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new IdempotentOrderController(service))
                .setControllerAdvice(new OrderExceptionHandler())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    public boolean supportsParameter(MethodParameter p) {
                        return p.getParameterType() == AuthenticatedUser.class;
                    }
                    public Object resolveArgument(MethodParameter p, ModelAndViewContainer m,
                            NativeWebRequest r, WebDataBinderFactory b) {
                        return new AuthenticatedUser(7L, "buyer", "buyer@example.com");
                    }
                }).build();
    }

    @Test
    void returnsStoredJsonAsJsonWithAcceptedStatus() throws Exception {
        when(service.create(7, "buyer@example.com", "key", new BigDecimal("50")))
                .thenReturn("{\"id\":1,\"status\":\"PENDING\"}");
        mvc.perform(post("/orders/idempotent").header("Idempotency-Key", "key")
                        .contentType("application/json").content("{\"price\":50}"))
                .andExpect(status().isAccepted()).andExpect(content().contentType("application/json"))
                .andExpect(jsonPath("$.id").value(1));
    }

    @Test
    void missingKeyAndInvalidPriceAreRejectedBeforeCallingService() throws Exception {
        mvc.perform(post("/orders/idempotent").contentType("application/json").content("{\"price\":50}"))
                .andExpect(status().isBadRequest());
        for (String body : new String[]{"{}", "{\"price\":0}", "{\"price\":-1}", "{\"price\":1.001}"}) {
            mvc.perform(post("/orders/idempotent").header("Idempotency-Key", "key")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        }
        verifyNoInteractions(service);
    }

    @Test
    void reusedKeyWithDifferentPriceReturnsConflict() throws Exception {
        when(service.create(anyLong(), anyString(), anyString(), any()))
                .thenThrow(new IdempotentOrderService.IdempotencyConflictException());
        mvc.perform(post("/orders/idempotent").header("Idempotency-Key", "key")
                        .contentType("application/json").content("{\"price\":51}"))
                .andExpect(status().isConflict());
    }
}
