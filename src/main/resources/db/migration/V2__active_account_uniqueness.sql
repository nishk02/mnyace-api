-- A deleted account keeps its digits and name so it can be restored, so uniqueness now applies to active accounts only.
-- Restoring re-checks both against the accounts that are active by then.
DROP INDEX idx_accounts_user_account_suffix;
CREATE UNIQUE INDEX idx_accounts_user_account_suffix ON accounts (user_id, account_suffix)
    WHERE account_suffix IS NOT NULL AND is_active = 1;

-- A listed bank's name comes from the catalog and may repeat; every other name is unique among active accounts
DROP INDEX idx_accounts_user_name;
CREATE UNIQUE INDEX idx_accounts_user_name ON accounts (user_id, name)
    WHERE is_active = 1 AND (bank_code IS NULL OR custom_bank = 1);
