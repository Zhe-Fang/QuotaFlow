package com.quotaflow.tenant.controller;

import com.quotaflow.common.dto.ApiKeyVerifyResult;
import com.quotaflow.common.dto.ModelRouteInfo;
import com.quotaflow.tenant.entity.TenantEntity;
import com.quotaflow.tenant.service.TenantManagementService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Internal RPC endpoints invoked by Gateway and Billing Service (via OpenFeign).
 */
@RestController
@RequestMapping("/internal")
public class InternalTenantController {

    private final TenantManagementService tenantManagementService;

    public InternalTenantController(TenantManagementService tenantManagementService) {
        this.tenantManagementService = tenantManagementService;
    }

    @PostMapping("/apikeys/verify")
    public ApiKeyVerifyResult verifyApiKey(@RequestBody VerifyKeyRequest request) {
        return tenantManagementService.verifyApiKey(request == null ? null : request.rawApiKey());
    }

    @GetMapping("/models/route")
    public ModelRouteInfo getModelRouteByQuery(@RequestParam("modelName") String modelName) {
        return tenantManagementService.getModelRoute(modelName);
    }

    @GetMapping("/models/{modelName}/route")
    public ModelRouteInfo getModelRoute(@PathVariable String modelName) {
        return tenantManagementService.getModelRoute(modelName);
    }

    @GetMapping("/tenants/{tenantId}")
    public TenantEntity getTenant(@PathVariable Long tenantId) {
        return tenantManagementService.getTenant(tenantId);
    }

    public record VerifyKeyRequest(String rawApiKey) {
    }
}
