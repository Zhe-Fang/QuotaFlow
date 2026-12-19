-- Add Tokens-Per-Minute (TPM) quota limit for dual-dimension AI gateway rate limiting (RPM + TPM)
ALTER TABLE api_keys
    ADD COLUMN tpm_limit INT NOT NULL DEFAULT 60000 AFTER rpm_limit;
