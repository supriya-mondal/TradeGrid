package com.tradegrid.audit;

import com.tradegrid.config.TradeGridConstants;
import com.tradegrid.domain.AuditEvent;
import com.tradegrid.domain.AuditSeverity;
import com.tradegrid.persistence.AuditEventRepository;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

@Service
@DependsOn("sqliteSchemaInitializer")
public class AuditService {

    private final AuditEventRepository repository;
    private final Clock clock;
    private final List<Consumer<AuditEvent>> listeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> clearListeners = new CopyOnWriteArrayList<>();

    public AuditService(AuditEventRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @PostConstruct
    @Scheduled(fixedDelay = 3_600_000L)
    public void purgeExpiredLogs() {
        Instant cutoff = clock.instant().minus(Duration.ofDays(TradeGridConstants.AUDIT_RETENTION_DAYS));
        repository.deleteOlderThan(cutoff);
    }

    public AuditEvent log(AuditSeverity severity, String category, String message) {
        return log(severity, category, message, null);
    }

    public AuditEvent log(AuditSeverity severity, String category, String message, String metadataJson) {
        AuditEvent event = repository.insert(severity, category, message, metadataJson, clock.instant());
        for (Consumer<AuditEvent> listener : listeners) {
            listener.accept(event);
        }
        return event;
    }

    public List<AuditEvent> recent(int limit) {
        return repository.findRecent(limit);
    }

    public int clearAll() {
        int deleted = repository.deleteAll();
        for (Runnable listener : clearListeners) {
            listener.run();
        }
        return deleted;
    }

    public void addListener(Consumer<AuditEvent> listener) {
        listeners.add(listener);
    }

    public void addClearListener(Runnable listener) {
        clearListeners.add(listener);
    }
}
