-- Keycloak's database on the staging pair, so it is replicated, archived and backed up with the rest. Idempotent; run on
-- the primary by bin/db-setup with -v password=...
SELECT format('CREATE ROLE keycloak WITH LOGIN PASSWORD %L', :'password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'keycloak')
\gexec
SELECT format('ALTER ROLE keycloak WITH LOGIN PASSWORD %L', :'password')
\gexec
SELECT 'CREATE DATABASE keycloak OWNER keycloak'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'keycloak')
\gexec
