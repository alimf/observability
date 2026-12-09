-- Database per service: each service owns its data and can only log in to its own database.
--
-- Run by the one-shot `postgres-init` Compose service on every `docker compose up`, so it must be idempotent:
-- it creates what is missing, resets the role passwords to the configured values, and leaves data alone.
-- Each service creates its own schema (user_schema / order_schema) with Flyway, as owner of its database.
--
-- psql variables (passed with -v by docker-compose.yml):
--   user_password  -> role user_service  (user-service DB_PASSWORD, default user_service)
--   order_password -> role order_service (order-service DB_PASSWORD, default order_service)
--   product_password -> role product_service (product-service DB_PASSWORD, default product_service)

\set ON_ERROR_STOP on

-- Roles: create if missing, then always set the password so it matches the Compose configuration.
SELECT format('CREATE ROLE %I LOGIN', 'user_service')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'user_service') \gexec
SELECT format('CREATE ROLE %I LOGIN', 'order_service')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'order_service') \gexec
SELECT format('CREATE ROLE %I LOGIN', 'product_service')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'product_service') \gexec

ALTER ROLE user_service WITH LOGIN PASSWORD :'user_password';
ALTER ROLE order_service WITH LOGIN PASSWORD :'order_password';
ALTER ROLE product_service WITH LOGIN PASSWORD :'product_password';

-- Databases (CREATE DATABASE can't run in a transaction or DO block, hence \gexec).
SELECT 'CREATE DATABASE user_db OWNER user_service'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'user_db') \gexec
SELECT 'CREATE DATABASE order_db OWNER order_service'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'order_db') \gexec
SELECT 'CREATE DATABASE product_db OWNER product_service'
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'product_db') \gexec

-- Databases are connectable by PUBLIC by default; restrict each to its owner.
REVOKE CONNECT ON DATABASE user_db FROM PUBLIC;
REVOKE CONNECT ON DATABASE order_db FROM PUBLIC;
REVOKE CONNECT ON DATABASE product_db FROM PUBLIC;
