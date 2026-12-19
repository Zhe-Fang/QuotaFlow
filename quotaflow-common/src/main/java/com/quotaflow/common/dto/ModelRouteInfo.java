package com.quotaflow.common.dto;

import java.util.List;

public record ModelRouteInfo(
        String modelName,
        long inputPricePer1kMicroUsd,
        long outputPricePer1kMicroUsd,
        int defaultMaxTokens,
        List<UpstreamChannelInfo> channels
) {
}
