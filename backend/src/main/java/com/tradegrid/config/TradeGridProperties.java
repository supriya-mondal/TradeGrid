package com.tradegrid.config;

import com.tradegrid.domain.ExecutionMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.List;

@ConfigurationProperties(prefix = "tradegrid")
public record TradeGridProperties(
        ExecutionMode mode,
        KiteProperties kite,
        MtmProperties mtm,
        StreamProperties stream,
        ScopeProperties scope,
        PaperProperties paper,
        RiskProperties risk
) {
    @ConstructorBinding
    public TradeGridProperties {
    }

    public TradeGridProperties(
            ExecutionMode mode,
            KiteProperties kite,
            MtmProperties mtm,
            StreamProperties stream,
            ScopeProperties scope,
            PaperProperties paper
    ) {
        this(mode, kite, mtm, stream, scope, paper, null);
    }

    public record KiteProperties(
            String apiKey,
            String apiSecret,
            String frontendRedirectUrl,
            String tokenEncryptionSecret
    ) {
    }

    public record MtmProperties(
            long staleThresholdMs,
            long watchdogIntervalMs,
            long livePositionSyncMs,
            long indexTickerRefreshMs
    ) {
        @ConstructorBinding
        public MtmProperties {
        }

        public MtmProperties(long staleThresholdMs, long watchdogIntervalMs) {
            this(staleThresholdMs, watchdogIntervalMs, 3000L, 1000L);
        }
    }

    public record StreamProperties(long coalesceIntervalMs) {
    }

    public record ScopeProperties(List<String> allowedUnderlyings) {
    }

    public record PaperProperties(long syntheticTickIntervalMs, long tickPollMs) {
        @ConstructorBinding
        public PaperProperties {
        }

        public PaperProperties(long syntheticTickIntervalMs) {
            this(syntheticTickIntervalMs, 50L);
        }
    }

    public record RiskProperties(long evalIntervalMs) {
    }
}
