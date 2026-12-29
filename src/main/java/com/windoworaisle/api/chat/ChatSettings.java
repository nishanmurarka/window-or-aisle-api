package com.windoworaisle.api.chat;

import jakarta.validation.constraints.*;
import java.time.Instant;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Configuration;
import org.springframework.validation.annotation.Validated;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ChatSettings.class)
class ChatConfiguration {
}

@Validated
@ConfigurationProperties("chat")
public record ChatSettings(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("4") @Min(1) @Max(64) int concurrentRequests,
        @DefaultValue("500") @Min(1) @Max(5000) int maxSockets,
        @DefaultValue("4") @Min(1) @Max(20) int tabs,
        @DefaultValue("4") @Min(1) @Max(32) int connectChecks,
        @DefaultValue("20000") @Min(100) @Max(200000) int maxKeys,
        @DefaultValue("127.0.0.1/32,::1/128") @NotNull String trustedProxies,
        @DefaultValue("300") @Min(1) @Max(300) int introLength,
        @DefaultValue("2000") @Min(1) @Max(2000) int messageLength,
        @DefaultValue("24") @Min(1) @Max(24) int activeHours,
        @DefaultValue("7") @Min(1) @Max(7) int historyDays,
        @DefaultValue("30") @Min(1) @Max(30) int reportDays,
        @DefaultValue("10") @Min(1) @Max(100) int introsPerHour,
        @DefaultValue("3") @Min(1) @Max(30) int introsPerMinute,
        @DefaultValue("30") @Min(1) @Max(120) int messagesPerMinute,
        @DefaultValue("5") @Min(1) @Max(30) int messagesPerSecond,
        @DefaultValue("60") @Min(1) @Max(600) int readsPerMinute,
        @DefaultValue("5") @Min(1) @Max(100) int moderationPerHour,
        @DefaultValue("60") @Min(1) @Max(600) int upgradesPerMinute,
        @DefaultValue("256") @Min(1) @Max(1024) int queueCapacity,
        @DefaultValue("15000") @Min(5000) @Max(60000) int heartbeatMillis,
        @DefaultValue("2000") @Min(50) @Max(5000) int lockMillis,
        @DefaultValue("4000") @Min(100) @Max(10000) int statementMillis) {
    public ChatSchedule schedule(Instant cutoff, Instant departure, Instant arrival) {
        return ChatSchedule.from(cutoff, departure, arrival, activeHours, historyDays);
    }
}
