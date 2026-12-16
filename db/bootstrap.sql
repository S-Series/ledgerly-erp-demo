-- One-time setup for a local or CI PostgreSQL. Run as a superuser.
-- Two roles on purpose: the owner runs migrations, the app role serves requests.
-- The app role owns nothing and cannot bypass row-level security.
CREATE ROLE ledgerly_owner LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE PASSWORD 'ledgerly_owner';
CREATE ROLE ledgerly_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS PASSWORD 'ledgerly_app';
CREATE DATABASE ledgerly OWNER ledgerly_owner;
REVOKE ALL ON DATABASE ledgerly FROM PUBLIC;
GRANT CONNECT ON DATABASE ledgerly TO ledgerly_app;
\connect ledgerly
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO ledgerly_app;
