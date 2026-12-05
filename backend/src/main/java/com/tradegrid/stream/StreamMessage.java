package com.tradegrid.stream;

public record StreamMessage<T>(
        String type,
        T payload
) {
}
