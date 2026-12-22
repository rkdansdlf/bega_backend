-- Oracle counterpart of migration_postgresql/V203__add_purge_hold_clock_to_users.sql.
-- Purge-hold clock for deleted accounts: when a purge hold was first seen, and the day of the last alert.
DECLARE
    v_count NUMBER;
BEGIN
    SELECT COUNT(*) INTO v_count FROM user_tab_columns WHERE table_name = 'USERS' AND column_name = 'PURGE_HOLD_STARTED_AT';
    IF v_count = 0 THEN EXECUTE IMMEDIATE 'ALTER TABLE users ADD (purge_hold_started_at TIMESTAMP(6))'; END IF;
    SELECT COUNT(*) INTO v_count FROM user_tab_columns WHERE table_name = 'USERS' AND column_name = 'PURGE_HOLD_ALERTED_ON';
    IF v_count = 0 THEN EXECUTE IMMEDIATE 'ALTER TABLE users ADD (purge_hold_alerted_on DATE)'; END IF;
END;
/
