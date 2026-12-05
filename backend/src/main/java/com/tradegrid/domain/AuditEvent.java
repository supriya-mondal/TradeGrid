package com.tradegrid.domain;

import java.time.Instant;

public record AuditEvent(
        Long id,
        Instant timestamp,
        AuditSeverity severity,
        String category,
        String message,
        String metadataJson
) {
}
