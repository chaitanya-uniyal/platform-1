package com.platform1.discount.consumer;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.retrytopic.SameIntervalTopicReuseStrategy;
import org.springframework.kafka.retrytopic.TopicSuffixingStrategy;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.retry.annotation.Backoff;
import org.springframework.stereotype.Component;

/**
 * Failure path: a failing event is republished to {@code orders.placed.retry} and retried after a
 * delay without blocking the main topic (other users' events keep flowing), then moved to
 * {@code orders.placed.dlt} after the configured attempts. The exception message and stack trace travel in
 * the DLT record's headers, which is where the error is recorded.
 *
 * <p>Offsets: the container commits a record's offset only after this method returns, which happens only
 * after the processor's DB transaction committed. A crash in between redelivers the event; the dedupe
 * table makes that harmless. Cost: duplicates are possible and must be tolerated, which is exactly why the
 * processor is idempotent. Committing before processing would instead lose events on a crash.
 */
@Component
public class OrderEventListener {

    private static final Logger log = LoggerFactory.getLogger(OrderEventListener.class);

    private final OrderEventParser parser;
    private final EntitlementEventProcessor processor;
    private final MeterRegistry metrics;

    public OrderEventListener(OrderEventParser parser, EntitlementEventProcessor processor, MeterRegistry metrics) {
        this.parser = parser;
        this.processor = processor;
        this.metrics = metrics;
    }

    @RetryableTopic(
            attempts = "${events.orders-placed.max-attempts}",
            backoff = @Backoff(delayExpression = "${events.orders-placed.retry-delay-ms}"),
            // One shared retry topic and one DLT, named as the plan specifies.
            retryTopicSuffix = ".retry",
            dltTopicSuffix = ".dlt",
            topicSuffixingStrategy = TopicSuffixingStrategy.SUFFIX_WITH_INDEX_VALUE,
            sameIntervalTopicReuseStrategy = SameIntervalTopicReuseStrategy.SINGLE_TOPIC,
            exclude = InvalidEventException.class)
    @KafkaListener(topics = "${events.orders-placed.topic}")
    public void onMessage(ConsumerRecord<String, String> record) {
        ProcessResult result = processor.process(parser.parse(record.value()));
        metrics.counter("entitlement.events", "result", result.name().toLowerCase()).increment();
    }

    @DltHandler
    public void onDeadLetter(ConsumerRecord<String, String> record) {
        Header msg = record.headers().lastHeader(KafkaHeaders.EXCEPTION_MESSAGE);
        metrics.counter("entitlement.events", "result", "dead_letter").increment();
        // The payload is not logged in full: it may carry user identifiers.
        log.error("Event dead-lettered key={} partition={} offset={} error={}",
                record.key(), record.partition(), record.offset(), msg == null ? "?" : new String(msg.value()));
    }
}
