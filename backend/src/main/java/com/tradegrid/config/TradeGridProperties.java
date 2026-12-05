package com.tradegrid.config;

import com.tradegrid.domain.ExecutionMode;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

@ConfigurationProperties(prefix = "tradegrid")
public record TradeGridProperties(
        ExecutionMode mode,
        KiteProperties kite,
        MtmProperties mtm,
        StreamProperties stream,
        ScopeProperties scope,
        PaperProperties paper
) {
    public record KiteProperties(
            String apiKey,
            String apiSecret,
            String frontendRedirectUrl,
            String tokenEncryptionSecret
    ) {
    }

    public record MtmProperties(long staleThresholdMs, long watchdogIntervalMs) {
    }

    public record StreamProperties(long coalesceIntervalMs) {
    }

    public record ScopeProperties(List<String> allowedUnderlyings) {
    }

    public record PaperProperties(long syntheticTickIntervalMs) {
    }
}
