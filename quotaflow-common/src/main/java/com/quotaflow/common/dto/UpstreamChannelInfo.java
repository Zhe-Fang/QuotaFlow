package com.quotaflow.common.dto;

public record UpstreamChannelInfo(
        Long channelId,
        String name,
        String baseUrl,
        String apiKey,
        int priority,
        int timeoutMs,
        boolean enabled
) {
}
