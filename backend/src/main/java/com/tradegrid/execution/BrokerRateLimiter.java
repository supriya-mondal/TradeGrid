package com.tradegrid.execution;

import com.tradegrid.config.TradeGridConstants;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Component
public class BrokerRateLimiter {

    private final long minIntervalNanos;
    private long nextAllowedNanos = 0L;

    public BrokerRateLimiter() {
        this(TradeGridConstants.BROKER_MAX_OPS_PER_SECOND);
    }

    public BrokerRateLimiter(int maxOpsPerSecond) {
        this.minIntervalNanos = maxOpsPerSecond > 0
                ? TimeUnit.SECONDS.toNanos(1) / maxOpsPerSecond
                : 0L;
    }

    public void acquire() {
        if (minIntervalNanos <= 0) {
            return;
        }
        long waitNanos;
        synchronized (this) {
            long now = System.nanoTime();
            if (now < nextAllowedNanos) {
                waitNanos = nextAllowedNanos - now;
                nextAllowedNanos += minIntervalNanos;
            } else {
                waitNanos = 0L;
                nextAllowedNanos = now + minIntervalNanos;
            }
        }
        if (waitNanos > 0) {
            long millis = waitNanos / 1_000_000L;
            int nanos = (int) (waitNanos % 1_000_000L);
            try {
                Thread.sleep(millis, nanos);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
