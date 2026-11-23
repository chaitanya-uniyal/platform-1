package com.platform1.discount.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.platform1.discount.entitlement.OrderStatus;
import org.junit.jupiter.api.Test;

class OrderEventParserTest {

    private final OrderEventParser parser = new OrderEventParser(new ObjectMapper().registerModule(new JavaTimeModule()));

    @Test
    void parsesAValidEvent() {
        var change = parser.parse("""
                {"eventId":"e1","userId":"u1","orderId":"o1","status":"PLACED",
                 "countableOrderCount":1,"version":1,"occurredAt":"2026-01-01T00:00:00Z"}""");
        assertThat(change.status()).isEqualTo(OrderStatus.PLACED);
        assertThat(change.version()).isEqualTo(1);
    }

    @Test
    void rejectsGarbageAndInvariantViolations() {
        assertThatThrownBy(() -> parser.parse("{not json")).isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> parser.parse("""
                {"eventId":"","userId":"u1","orderId":"o1","status":"PLACED",
                 "countableOrderCount":1,"version":1,"occurredAt":"2026-01-01T00:00:00Z"}"""))
                .isInstanceOf(InvalidEventException.class);
        assertThatThrownBy(() -> parser.parse("""
                {"eventId":"e","userId":"u1","orderId":"o1","status":"WHATEVER",
                 "countableOrderCount":1,"version":1,"occurredAt":"2026-01-01T00:00:00Z"}"""))
                .isInstanceOf(InvalidEventException.class);
    }
}
