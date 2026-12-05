package com.tradegrid.execution.bucket;

public enum BucketStatus {
    DRAFT,
    RUNNING,
    COMPLETED,
    HALTED_NEEDS_ATTENTION,
    CANCELLED,
    RECOVERY_PAUSED
}
