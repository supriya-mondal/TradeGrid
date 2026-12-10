package com.tradegrid.api;

import com.tradegrid.execution.bucket.BucketPreviewResponse;
import com.tradegrid.execution.bucket.CreateBucketRequest;
import com.tradegrid.execution.bucket.EntryBucketOrchestrator;
import com.tradegrid.execution.bucket.EntryBucketSnapshot;
import com.tradegrid.execution.bucket.ModifyBucketLegRequest;
import com.tradegrid.stream.StreamWebSocketHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/buckets")
public class BucketController {

    private final EntryBucketOrchestrator bucketOrchestrator;
    private final StreamWebSocketHandler streamWebSocketHandler;

    public BucketController(
            EntryBucketOrchestrator bucketOrchestrator,
            StreamWebSocketHandler streamWebSocketHandler
    ) {
        this.bucketOrchestrator = bucketOrchestrator;
        this.streamWebSocketHandler = streamWebSocketHandler;
    }

    @GetMapping
    public List<EntryBucketSnapshot> listBuckets() {
        return bucketOrchestrator.listBuckets();
    }

    @PostMapping("/preview")
    public BucketPreviewResponse preview(@RequestBody CreateBucketRequest request) {
        return bucketOrchestrator.preview(request);
    }

    @PostMapping
    public EntryBucketSnapshot createBucket(@RequestBody CreateBucketRequest request) {
        return bucketOrchestrator.submitBucket(request);
    }

    @PutMapping("/{bucketId}")
    public EntryBucketSnapshot updateBucket(
            @PathVariable String bucketId,
            @RequestBody CreateBucketRequest request
    ) {
        return bucketOrchestrator.updateWaitingBucket(bucketId, request);
    }

    @PutMapping("/{bucketId}/legs/{waveLegId}")
    public EntryBucketSnapshot modifyBucketLeg(
            @PathVariable String bucketId,
            @PathVariable String waveLegId,
            @RequestBody ModifyBucketLegRequest request
    ) {
        EntryBucketSnapshot snapshot = bucketOrchestrator.modifyWaveLeg(bucketId, waveLegId, request);
        streamWebSocketHandler.markOrdersDirty();
        return snapshot;
    }

    @PostMapping("/{bucketId}/legs/{legId}/chase")
    public Map<String, Object> chaseLeg(@PathVariable String bucketId, @PathVariable String legId) {
        boolean triggered = bucketOrchestrator.chaseLeg(bucketId, legId);
        return Map.of("bucketId", bucketId, "legId", legId, "triggered", triggered);
    }

    @PostMapping("/{bucketId}/cancel")
    public EntryBucketSnapshot cancelBucket(@PathVariable String bucketId) {
        return bucketOrchestrator.cancelBucket(bucketId);
    }

    @PostMapping("/{bucketId}/retry-sell")
    public EntryBucketSnapshot retrySell(@PathVariable String bucketId) {
        return bucketOrchestrator.retryHaltedSell(bucketId);
    }

    @PostMapping("/{bucketId}/trigger-now")
    public EntryBucketSnapshot triggerNow(@PathVariable String bucketId) {
        return bucketOrchestrator.triggerNow(bucketId);
    }

    @DeleteMapping("/{bucketId}")
    public Map<String, Object> removeBucket(@PathVariable String bucketId) {
        bucketOrchestrator.removeBucket(bucketId);
        return Map.of("removed", bucketId);
    }

    @DeleteMapping("/finished")
    public Map<String, Object> clearFinished() {
        int removed = bucketOrchestrator.clearFinishedBuckets();
        return Map.of("removedCount", removed);
    }
}
