package com.platform1.discount.consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.apache.kafka.common.config.TopicConfig;
import org.junit.jupiter.api.Test;

class EventsPropertiesTest {

    @Test
    void defaultsKeepTheDedupeWindowLongerThanTheTopic() {
        EventsProperties p = new EventsProperties(null, 0, 0, 0);
        assertThat(p.retention()).isEqualTo(Duration.ofDays(7));
        assertThat(p.dedupeRetention()).isEqualTo(Duration.ofDays(8));
        assertThat(p.purgeBatch()).isEqualTo(10_000);
    }

    @Test
    void aDedupeWindowNotLongerThanTheTopicIsRefusedAtStart() {
        assertThatThrownBy(() -> new EventsProperties("t", 3, 4, 5000, Duration.ofDays(7), Duration.ofDays(7),
                Duration.ofHours(1), 10)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("dedupe-retention");
    }

    @Test
    void theTopicCarriesItsRetention() {
        var topic = new KafkaTopicsConfig().ordersPlaced(new EventsProperties(null, 0, 0, 0));
        assertThat(topic.configs()).containsEntry(TopicConfig.RETENTION_MS_CONFIG, Long.toString(Duration.ofDays(7).toMillis()));
    }
}
