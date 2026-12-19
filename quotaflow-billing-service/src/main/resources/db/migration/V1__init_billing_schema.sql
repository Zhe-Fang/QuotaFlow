CREATE TABLE IF NOT EXISTS tenant_wallets (
    tenant_id BIGINT PRIMARY KEY,
    balance_micro_usd BIGINT NOT NULL DEFAULT 0,
    total_topup_micro_usd BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS wallet_topups (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    tenant_id BIGINT NOT NULL,
    topup_ref VARCHAR(64) NOT NULL UNIQUE,
    amount_micro_usd BIGINT NOT NULL,
    remark VARCHAR(128) NOT NULL DEFAULT '',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    INDEX idx_wallet_topups_tenant (tenant_id)
);

-- Seed balances:
-- Tenant 1 (DataPilot-Team): $10.00 = 10,000,000 microUSD
-- Tenant 2 (Demo-Lab):       $0.50  =    500,000 microUSD (for quick low-balance & alert testing)
INSERT INTO tenant_wallets (tenant_id, balance_micro_usd, total_topup_micro_usd) VALUES
    (1, 10000000, 10000000),
    (2, 500000, 500000);

INSERT INTO wallet_topups (tenant_id, topup_ref, amount_micro_usd, remark) VALUES
    (1, 'seed-topup-tenant-1', 10000000, 'Initial demo budget for DataPilot-Team'),
    (2, 'seed-topup-tenant-2', 500000, 'Initial demo budget for Demo-Lab');
