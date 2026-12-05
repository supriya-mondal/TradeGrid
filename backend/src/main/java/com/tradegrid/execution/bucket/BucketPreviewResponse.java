package com.tradegrid.execution.bucket;

import java.util.List;

public record BucketPreviewResponse(
        int totalWaves,
        List<ExecutionWaveSnapshot> waves,
        String summary
) {
}
