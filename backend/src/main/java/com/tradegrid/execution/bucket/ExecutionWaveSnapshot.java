package com.tradegrid.execution.bucket;

import java.util.List;

public record ExecutionWaveSnapshot(
        String waveId,
        int waveIndex,
        WaveStatus status,
        List<WaveLegSlice> legs
) {
}
