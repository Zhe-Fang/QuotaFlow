-- Composite indexes for O(log N) keyset (cursor) pagination on append-only usage ledgers.
-- Eliminates deep OFFSET + filesort scans when paging historical LLM usage traces.
CREATE INDEX idx_usage_ledger_tenant_id ON usage_ledger (tenant_id, id DESC);
CREATE INDEX idx_usage_ledger_tenant_model_id ON usage_ledger (tenant_id, model_name, id DESC);
