package com.tradegrid.execution.bucket;

import java.time.Instant;
import java.util.List;

public record EntryBucketSnapshot(
        String bucketId,
        boolean sequential,
        BucketBarrierMode barrierMode,
        BucketStatus status,
        List<ExecutionWaveSnapshot> waves,
        String summary,
        boolean legInAlert,
        Instant createdAt,
        Instant updatedAt
) {
}
