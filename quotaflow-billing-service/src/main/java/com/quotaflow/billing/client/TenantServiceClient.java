package com.quotaflow.billing.client;

import com.quotaflow.common.dto.ModelRouteInfo;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/**
 * OpenFeign RPC client calling quotaflow-tenant-service via Nacos discovery.
 */
@FeignClient(name = "quotaflow-tenant-service")
public interface TenantServiceClient {

    @GetMapping("/internal/models/{modelName}/route")
    ModelRouteInfo getModelRoute(@PathVariable("modelName") String modelName);
}
