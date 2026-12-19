-- Upgrade seeded model catalog to late-2026 flagship & fast models and clear Chinese team names.
UPDATE tenants SET name = '核心研发组' WHERE id = 1;
UPDATE tenants SET name = '测试沙箱组' WHERE id = 2;

UPDATE model_pricing
SET model_name = 'gpt-6.1-sol',
    input_price_per_1k_micro_usd = 1500,
    output_price_per_1k_micro_usd = 6000,
    default_max_tokens = 1024
WHERE model_name = 'gpt-5-mini';

UPDATE model_pricing
SET model_name = 'claude-sonnet-5-5',
    input_price_per_1k_micro_usd = 3000,
    output_price_per_1k_micro_usd = 15000,
    default_max_tokens = 1024
WHERE model_name = 'claude-sonnet-4.6';

UPDATE model_pricing
SET model_name = 'gemini-3.8-flash',
    input_price_per_1k_micro_usd = 300,
    output_price_per_1k_micro_usd = 2500,
    default_max_tokens = 1024
WHERE model_name = 'gemini-2.5-flash';

UPDATE model_pricing
SET model_name = 'deepseek-v4-pro',
    input_price_per_1k_micro_usd = 500,
    output_price_per_1k_micro_usd = 1500,
    default_max_tokens = 1024
WHERE model_name = 'deepseek-v3.2';

INSERT IGNORE INTO model_pricing (model_name, input_price_per_1k_micro_usd, output_price_per_1k_micro_usd, default_max_tokens, enabled)
VALUES ('deepseek-flash', 150, 450, 1024, TRUE);
