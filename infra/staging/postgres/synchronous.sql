-- Run on the primary once the standby streams (setup-server.sh does). From then on a commit returns only once
-- standby1 has it. Kept in postgresql.auto.conf, so it survives restarts.
--
-- While the standby is down every write waits. To keep writing without it, deliberately and with a second operator's
-- agreement: ALTER SYSTEM RESET synchronous_standby_names; SELECT pg_reload_conf();  -- then run this file again once
-- the standby is back.
ALTER SYSTEM SET synchronous_standby_names = 'ANY 1 (standby1)';
SELECT pg_reload_conf();
