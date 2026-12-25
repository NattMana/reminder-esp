-- ============================================================================
-- Milestone 1 Automated Verification Suite
-- Simulates Supabase Auth (`auth.users`, `auth.uid()`, `auth.jwt()`, role `authenticated`)
-- and verifies RLS isolation, 1-ESP32-per-account constraint, revoked ESP32 denial,
-- LWW conflict resolution, terminal occurrence non-reversion, Dismiss-for-Today
-- sibling expansion, incremental sync_pull cursors, and 60-day retention purge.
-- ============================================================================

\set ON_ERROR_STOP on

-- 1. Bootstrap minimal Supabase auth schema shim if running on vanilla PostgreSQL container
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_namespace WHERE nspname = 'auth') THEN
        CREATE SCHEMA auth;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'authenticated') THEN
        CREATE ROLE authenticated NOLOGIN;
    END IF;

    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'anon') THEN
        CREATE ROLE anon NOLOGIN;
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS auth.users (
    id                 UUID PRIMARY KEY,
    email              TEXT,
    raw_user_meta_data JSONB DEFAULT '{}'::jsonb,
    created_at         TIMESTAMPTZ DEFAULT NOW()
);

CREATE OR REPLACE FUNCTION auth.jwt()
RETURNS JSONB
LANGUAGE sql
STABLE
AS $$
    SELECT COALESCE(NULLIF(current_setting('request.jwt.claims', true), ''), '{}')::jsonb;
$$;

CREATE OR REPLACE FUNCTION auth.uid()
RETURNS UUID
LANGUAGE sql
STABLE
AS $$
    SELECT NULLIF(auth.jwt() ->> 'sub', '')::uuid;
$$;

GRANT USAGE ON SCHEMA public TO authenticated;
GRANT USAGE ON SCHEMA auth TO authenticated;
GRANT EXECUTE ON FUNCTION auth.jwt() TO authenticated;
GRANT EXECUTE ON FUNCTION auth.uid() TO authenticated;

-- Load Migrations 001 & 002 before running assertions (invoked by runner script)
