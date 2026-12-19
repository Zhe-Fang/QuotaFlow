-- Refresh seeded demo catalog with modern 2026 LLM models and neutral demo tenant names.
UPDATE tenants SET name = 'Team Alpha' WHERE id = 1 AND name = 'DataPilot-Team';
UPDATE tenants SET name = 'Sandbox Lab' WHERE id = 2 AND name = 'Demo-Lab';

UPDATE model_pricing
SET model_name = 'gpt-5-mini',
    input_price_per_1k_micro_usd = 250,
    output_price_per_1k_micro_usd = 2000,
    default_max_tokens = 1024
WHERE model_name = 'gpt-4o-mini';

UPDATE model_pricing
SET model_name = 'deepseek-v3.2',
    input_price_per_1k_micro_usd = 280,
    output_price_per_1k_micro_usd = 420,
    default_max_tokens = 1024
WHERE model_name = 'deepseek-chat';

UPDATE model_pricing
SET model_name = 'claude-sonnet-4.6',
    input_price_per_1k_micro_usd = 3000,
    output_price_per_1k_micro_usd = 15000,
    default_max_tokens = 1024
WHERE model_name = 'gpt-4.1-mini';

INSERT IGNORE INTO model_pricing (model_name, input_price_per_1k_micro_usd, output_price_per_1k_micro_usd, default_max_tokens, enabled)
VALUES ('gemini-2.5-flash', 300, 2500, 1024, TRUE);
