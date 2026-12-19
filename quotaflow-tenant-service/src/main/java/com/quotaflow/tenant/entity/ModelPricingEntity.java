package com.quotaflow.tenant.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

@Entity
@Table(name = "model_pricing")
public class ModelPricingEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "model_name", nullable = false, unique = true, length = 64)
    private String modelName;

    @Column(name = "input_price_per_1k_micro_usd", nullable = false)
    private long inputPricePer1kMicroUsd;

    @Column(name = "output_price_per_1k_micro_usd", nullable = false)
    private long outputPricePer1kMicroUsd;

    @Column(name = "default_max_tokens", nullable = false)
    private int defaultMaxTokens = 1024;

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
    public long getInputPricePer1kMicroUsd() { return inputPricePer1kMicroUsd; }
    public void setInputPricePer1kMicroUsd(long inputPricePer1kMicroUsd) { this.inputPricePer1kMicroUsd = inputPricePer1kMicroUsd; }
    public long getOutputPricePer1kMicroUsd() { return outputPricePer1kMicroUsd; }
    public void setOutputPricePer1kMicroUsd(long outputPricePer1kMicroUsd) { this.outputPricePer1kMicroUsd = outputPricePer1kMicroUsd; }
    public int getDefaultMaxTokens() { return defaultMaxTokens; }
    public void setDefaultMaxTokens(int defaultMaxTokens) { this.defaultMaxTokens = defaultMaxTokens; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
