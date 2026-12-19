package com.quotaflow.billing.client;

import com.quotaflow.common.dto.ModelRouteInfo;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * OpenFeign RPC client calling quotaflow-tenant-service via Nacos discovery.
 * Uses query parameter so vendor-prefixed model names containing '/' (e.g., deepseek-ai/DeepSeek-R1) route cleanly.
 */
@FeignClient(name = "quotaflow-tenant-service")
public interface TenantServiceClient {

    @GetMapping("/internal/models/route")
    ModelRouteInfo getModelRoute(@RequestParam("modelName") String modelName);
}
