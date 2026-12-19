-- QuotaFlow database-per-service initialization
CREATE DATABASE IF NOT EXISTS quotaflow_tenant DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS quotaflow_billing DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE DATABASE IF NOT EXISTS quotaflow_ledger DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

CREATE USER IF NOT EXISTS 'quotaflow'@'%' IDENTIFIED BY 'quotaflow_app_pass';
GRANT ALL PRIVILEGES ON quotaflow_tenant.* TO 'quotaflow'@'%';
GRANT ALL PRIVILEGES ON quotaflow_billing.* TO 'quotaflow'@'%';
GRANT ALL PRIVILEGES ON quotaflow_ledger.* TO 'quotaflow'@'%';
FLUSH PRIVILEGES;
