package com.example.aichatbot.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for CloudWatch export settings defaults and clamping. */
class MonitoringPropertiesTest {

    @Test
    void appliesDefaultsWhenValuesAreMissing() {
        MonitoringProperties properties = new MonitoringProperties(false, null, null, null);

        assertThat(properties.enabled()).isFalse();
        assertThat(properties.namespace()).isEqualTo("AiChatbot/local");
        assertThat(properties.step()).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.region()).isEqualTo("us-east-1");
    }

    @Test
    void trimsValuesAndKeepsStepAtOrAboveOneMinute() {
        MonitoringProperties properties = new MonitoringProperties(
                true, "  AiChatbot/ai-chatbot-prod ", Duration.ofSeconds(10), " us-west-2 ");

        assertThat(properties.enabled()).isTrue();
        assertThat(properties.namespace()).isEqualTo("AiChatbot/ai-chatbot-prod");
        assertThat(properties.step()).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.region()).isEqualTo("us-west-2");
    }

    @Test
    void keepsLongerStepConfiguredByOperator() {
        MonitoringProperties properties = new MonitoringProperties(
                true, "AiChatbot/custom", Duration.ofMinutes(5), "eu-west-1");

        assertThat(properties.step()).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void treatsBlankNamespaceAndRegionAsMissing() {
        MonitoringProperties properties = new MonitoringProperties(
                true, "   ", Duration.ofMinutes(2), "  ");

        assertThat(properties.namespace()).isEqualTo("AiChatbot/local");
        assertThat(properties.region()).isEqualTo("us-east-1");
        assertThat(properties.step()).isEqualTo(Duration.ofMinutes(2));
    }
}
