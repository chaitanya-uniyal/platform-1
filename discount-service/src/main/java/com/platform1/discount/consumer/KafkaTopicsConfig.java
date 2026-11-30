package com.platform1.discount.consumer;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * The main topic. Keyed by user ID, so one user's events always land on one partition and stay in order.
 * (Retry/DLT topics are created by @RetryableTopic.) In production topics are provisioned by infrastructure
 * code, with replication factor 3; here a single local broker forces replicas(1).
 */
@Configuration
class KafkaTopicsConfig {

    @Bean
    NewTopic ordersPlaced(EventsProperties props) {
        // Retention set on the topic, not left to the broker default: the dedupe table's retention is checked against it.
        return TopicBuilder.name(props.topic()).partitions(props.partitions()).replicas(1)
                .config(TopicConfig.RETENTION_MS_CONFIG, Long.toString(props.retention().toMillis())).build();
    }
}
