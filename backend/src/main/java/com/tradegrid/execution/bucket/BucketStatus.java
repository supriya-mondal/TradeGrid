package com.tradegrid.execution.bucket;

public enum BucketStatus {
    DRAFT,
    WAITING_TRIGGER,
    RUNNING,
    COMPLETED,
    HALTED_NEEDS_ATTENTION,
    CANCELLED,
    RECOVERY_PAUSED
}
