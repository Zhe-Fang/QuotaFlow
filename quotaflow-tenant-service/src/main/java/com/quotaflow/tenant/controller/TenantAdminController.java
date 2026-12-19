package com.quotaflow.tenant.controller;

import com.quotaflow.common.api.ApiResponse;
import com.quotaflow.common.constant.QuotaFlowConstants;
import com.quotaflow.tenant.entity.ApiKeyEntity;
import com.quotaflow.tenant.entity.ModelPricingEntity;
import com.quotaflow.tenant.entity.TenantEntity;
import com.quotaflow.tenant.entity.UpstreamChannelEntity;
import com.quotaflow.tenant.service.TenantManagementService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/tenant")
public class TenantAdminController {

    private final TenantManagementService service;

    public TenantAdminController(TenantManagementService service) {
        this.service = service;
    }

    @GetMapping("/tenants")
    public ApiResponse<List<TenantEntity>> listTenants(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(service.listTenants(), requestId);
    }

    @PostMapping("/tenants")
    public ApiResponse<TenantEntity> createTenant(
            @Valid @RequestBody CreateTenantRequest request,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(service.createTenant(request.name(), request.alertThresholdMicroUsd()), requestId);
    }

    @GetMapping("/keys")
    public ApiResponse<List<ApiKeyEntity>> listKeys(
            @RequestParam(required = false) Long tenantId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(service.listApiKeys(tenantId), requestId);
    }

    @PostMapping("/keys")
    public ApiResponse<TenantManagementService.CreatedApiKeyView> createKey(
            @Valid @RequestBody CreateKeyRequest request,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        int effectiveTpm = (request.tpmLimit() != null && request.tpmLimit() >= 100)
                ? request.tpmLimit()
                : com.quotaflow.common.dto.ApiKeyVerifyResult.DEFAULT_TPM_LIMIT;
        return ApiResponse.ok(
                service.createApiKey(request.tenantId(), request.keyName(), request.rpmLimit(), effectiveTpm),
                requestId
        );
    }

    @PostMapping("/keys/{keyId}/disable")
    public ApiResponse<ApiKeyEntity> disableKey(
            @PathVariable Long keyId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(service.disableApiKey(keyId), requestId);
    }

    @GetMapping("/models")
    public ApiResponse<List<ModelPricingEntity>> listModels(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(service.listModels(), requestId);
    }

    @PostMapping("/models")
    public ApiResponse<ModelPricingEntity> upsertModel(
            @Valid @RequestBody UpsertModelRequest request,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(
                service.upsertModelPricing(
                        request.modelName(),
                        request.inputPricePer1kMicroUsd(),
                        request.outputPricePer1kMicroUsd(),
                        request.defaultMaxTokens()
                ),
                requestId
        );
    }

    @GetMapping("/channels")
    public ApiResponse<List<UpstreamChannelEntity>> listChannels(
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(service.listChannels(), requestId);
    }

    @PostMapping("/channels")
    public ApiResponse<UpstreamChannelEntity> createChannel(
            @Valid @RequestBody CreateChannelRequest request,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(
                service.createChannel(
                        request.name(),
                        request.baseUrl(),
                        request.apiKey(),
                        request.priority(),
                        request.timeoutMs()
                ),
                requestId
        );
    }

    @PostMapping("/channels/{channelId}/toggle")
    public ApiResponse<UpstreamChannelEntity> toggleChannel(
            @PathVariable Long channelId,
            @RequestHeader(value = QuotaFlowConstants.HEADER_REQUEST_ID, required = false) String requestId
    ) {
        return ApiResponse.ok(service.toggleChannel(channelId), requestId);
    }

    public record CreateTenantRequest(
            @NotBlank String name,
            @Min(0) long alertThresholdMicroUsd
    ) {}

    public record CreateKeyRequest(
            @NotNull Long tenantId,
            @NotBlank String keyName,
            @Min(1) int rpmLimit,
            @Min(100) Integer tpmLimit
    ) {}

    public record UpsertModelRequest(
            @NotBlank String modelName,
            @Min(0) long inputPricePer1kMicroUsd,
            @Min(0) long outputPricePer1kMicroUsd,
            @Min(1) int defaultMaxTokens
    ) {}

    public record CreateChannelRequest(
            @NotBlank String name,
            @NotBlank String baseUrl,
            String apiKey,
            int priority,
            int timeoutMs
    ) {}
}
