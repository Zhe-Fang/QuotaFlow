CREATE TABLE IF NOT EXISTS tenants (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    name VARCHAR(64) NOT NULL UNIQUE,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    alert_threshold_micro_usd BIGINT NOT NULL DEFAULT 1000000,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS api_keys (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    key_name VARCHAR(64) NOT NULL,
    key_prefix VARCHAR(32) NOT NULL,
    key_hash CHAR(64) NOT NULL UNIQUE,
    rpm_limit INT NOT NULL DEFAULT 60,
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT fk_api_keys_tenant FOREIGN KEY (tenant_id) REFERENCES tenants(id)
);

CREATE TABLE IF NOT EXISTS model_pricing (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    model_name VARCHAR(64) NOT NULL UNIQUE,
    input_price_per_1k_micro_usd BIGINT NOT NULL,
    output_price_per_1k_micro_usd BIGINT NOT NULL,
    default_max_tokens INT NOT NULL DEFAULT 1024,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS upstream_channels (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    name VARCHAR(64) NOT NULL UNIQUE,
    base_url VARCHAR(255) NOT NULL,
    api_key VARCHAR(255) NOT NULL DEFAULT '',
    priority INT NOT NULL DEFAULT 1,
    timeout_ms INT NOT NULL DEFAULT 8000,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Seed two demo tenants (DataPilot team + Demo Lab)
INSERT INTO tenants (id, name, status, alert_threshold_micro_usd) VALUES
    (1, 'DataPilot-Team', 'ACTIVE', 2000000),
    (2, 'Demo-Lab', 'ACTIVE', 1000000);

-- Seed demo API keys (only SHA-256 digests stored; raw demo keys documented in README)
-- DataPilot demo key: qf_live_datapilot_demo_key_2026
-- Demo Lab key:       qf_live_demolab_rate_test_2026 (low RPM=5 for rate-limit testing)
INSERT INTO api_keys (id, tenant_id, key_name, key_prefix, key_hash, rpm_limit, status) VALUES
    (1, 1, 'DataPilot Local Agent Key', 'qf_live_datapi...2026', SHA2('qf_live_datapilot_demo_key_2026', 256), 60, 'ACTIVE'),
    (2, 2, 'RateLimit Demo Key', 'qf_live_demola...2026', SHA2('qf_live_demolab_rate_test_2026', 256), 5, 'ACTIVE');

-- Seed common model pricing (micro-USD per 1K tokens; 1 USD = 1,000,000 microUSD)
INSERT INTO model_pricing (model_name, input_price_per_1k_micro_usd, output_price_per_1k_micro_usd, default_max_tokens, enabled) VALUES
    ('gpt-4o-mini', 150, 600, 1024, 1),
    ('deepseek-chat', 270, 1100, 2048, 1),
    ('gpt-4.1-mini', 400, 1600, 1024, 1);

-- Seed built-in mock primary & backup channels for zero-cost local demo and failover testing
INSERT INTO upstream_channels (name, base_url, api_key, priority, timeout_ms, enabled) VALUES
    ('mock-primary', 'mock://primary', 'mock-token', 1, 5000, 1),
    ('mock-backup', 'mock://backup', 'mock-token', 2, 5000, 1);
