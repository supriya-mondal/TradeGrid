package com.tradegrid.execution.bucket;

import java.util.List;

public record CreateBucketRequest(
        boolean sequential,
        BucketBarrierMode barrierMode,
        List<BucketLegRequest> legs
) {
}
