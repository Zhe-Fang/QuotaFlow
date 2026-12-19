package com.quotaflow.tenant.controller;

import com.quotaflow.tenant.entity.ModelPricingEntity;
import com.quotaflow.tenant.service.TenantManagementService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;

/**
 * OpenAI-compatible GET /v1/models endpoint (inspired by LiteLLM & New API)
 * so SDKs, OpenWebUI, and DataPilot can auto-discover enabled models.
 */
@RestController
public class OpenAiModelsController {

    private final TenantManagementService service;

    public OpenAiModelsController(TenantManagementService service) {
        this.service = service;
    }

    @GetMapping("/v1/models")
    public ModelListResponse listModels() {
        List<ModelItem> items = service.listModels().stream()
                .filter(ModelPricingEntity::isEnabled)
                .map(m -> new ModelItem(
                        m.getModelName(),
                        "model",
                        m.getUpdatedAt() != null ? m.getUpdatedAt().getEpochSecond() : Instant.now().getEpochSecond(),
                        "quotaflow"
                ))
                .toList();
        return new ModelListResponse("list", items);
    }

    public record ModelListResponse(String object, List<ModelItem> data) {}

    public record ModelItem(String id, String object, long created, String owned_by) {}
}
