CREATE TABLE IF NOT EXISTS usage_ledger (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    request_id VARCHAR(64) NOT NULL UNIQUE,
    tenant_id BIGINT NOT NULL,
    api_key_id BIGINT NOT NULL,
    model_name VARCHAR(64) NOT NULL,
    channel_name VARCHAR(64) NOT NULL,
    prompt_tokens INT NOT NULL,
    completion_tokens INT NOT NULL,
    total_tokens INT NOT NULL,
    reserved_micro_usd BIGINT NOT NULL,
    actual_cost_micro_usd BIGINT NOT NULL,
    balance_after_micro_usd BIGINT NOT NULL,
    latency_ms BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_usage_ledger_tenant_time (tenant_id, occurred_at DESC)
);

CREATE TABLE IF NOT EXISTS alert_records (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    alert_type VARCHAR(32) NOT NULL,
    message VARCHAR(255) NOT NULL,
    balance_micro_usd BIGINT NOT NULL,
    threshold_micro_usd BIGINT NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_alert_records_tenant_time (tenant_id, created_at DESC)
);
