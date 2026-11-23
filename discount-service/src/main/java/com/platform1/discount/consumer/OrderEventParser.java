package com.platform1.discount.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform1.discount.entitlement.OrderStateChange;
import org.springframework.stereotype.Component;

/**
 * We deserialize ourselves instead of using a Kafka deserializer: a deserializer failure happens before
 * the listener runs and can wedge a partition on a poison pill. Parsing inside the listener lets us send
 * bad payloads to the DLT while the partition keeps moving.
 */
@Component
public class OrderEventParser {

    private final ObjectMapper json;

    public OrderEventParser(ObjectMapper json) {
        this.json = json;
    }

    public OrderStateChange parse(String payload) {
        try {
            // The record's compact constructor enforces the invariants (non-blank ids, version >= 1, ...).
            return json.readValue(payload, OrderStateChange.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new InvalidEventException("invalid orders.placed payload", e);
        }
    }
}
