-- ============================================================================
-- General Reminder System V1
-- Migration 001: Core Schema, Deterministic UUIDv5, Triggers & Strict RLS
-- ============================================================================

CREATE EXTENSION IF NOT EXISTS pgcrypto;
CREATE EXTENSION IF NOT EXISTS "uuid-ossp";

-- Global monotonic sequence for cursor-based delta sync (immune to client clock skew)
CREATE SEQUENCE IF NOT EXISTS public.global_sync_seq AS BIGINT START WITH 1;

-- Fixed RFC 4122 UUIDv5 namespace shared identically across PostgreSQL, Android, and ESP32:
-- Namespace UUID: f47ac10b-58cc-4372-a567-0e02b2c3d479
CREATE OR REPLACE FUNCTION public.compute_occurrence_id(
    p_reminder_id    UUID,
    p_scheduled_date DATE,
    p_scheduled_time TIME
)
RETURNS UUID
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
SET search_path = public, extensions
AS $$
    SELECT uuid_generate_v5(
        'f47ac10b-58cc-4372-a567-0e02b2c3d479'::uuid,
        lower(p_reminder_id::text)
        || ':' || to_char(p_scheduled_date, 'YYYY-MM-DD')
        || ':' || to_char(p_scheduled_time, 'HH24:MI:SS')
    );
$$;

-- Trigger function to stamp updated_at and advance global_sync_seq on every row update
CREATE OR REPLACE FUNCTION public.touch_sync_metadata()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.updated_at := NOW();
    NEW.sync_seq   := nextval('public.global_sync_seq');
    RETURN NEW;
END;
$$;

-- ============================================================================
-- 1. PROFILES
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.profiles (
    id              UUID PRIMARY KEY REFERENCES auth.users(id) ON DELETE CASCADE,
    email           TEXT,
    display_name    TEXT,
    language        TEXT NOT NULL DEFAULT 'th' CHECK (language IN ('th', 'en')),
    timezone        TEXT NOT NULL DEFAULT 'Asia/Bangkok',
    grace_minutes   INT  NOT NULL DEFAULT 60 CHECK (grace_minutes BETWEEN 5 AND 1440),
    client_updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq        BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq')
);

DROP TRIGGER IF EXISTS trg_profiles_sync ON public.profiles;
CREATE TRIGGER trg_profiles_sync
BEFORE UPDATE ON public.profiles
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

-- Automatically provision profile row when a user signs up via Google OAuth
CREATE OR REPLACE FUNCTION public.handle_new_user()
RETURNS TRIGGER
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
BEGIN
    INSERT INTO public.profiles (id, email, display_name)
    VALUES (
        NEW.id,
        NEW.email,
        COALESCE(NEW.raw_user_meta_data ->> 'full_name', NEW.raw_user_meta_data ->> 'name', NEW.email)
    )
    ON CONFLICT (id) DO UPDATE
        SET email = COALESCE(EXCLUDED.email, public.profiles.email);
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS on_auth_user_created ON auth.users;
CREATE TRIGGER on_auth_user_created
AFTER INSERT ON auth.users
FOR EACH ROW EXECUTE FUNCTION public.handle_new_user();

-- ============================================================================
-- 2. DEVICES (Multi-Android + Strictly Max 1 Active ESP32 per Account)
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.devices (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    device_type         TEXT NOT NULL CHECK (device_type IN ('ANDROID', 'ESP32')),
    device_name         TEXT NOT NULL,
    hardware_uid        TEXT,
    secret_hash         TEXT, -- SHA-256 hex digest of ESP32 device_secret (NULL for ANDROID)
    firmware_or_app_ver TEXT,
    is_active           BOOLEAN NOT NULL DEFAULT TRUE,
    paired_at           TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    revoked_at          TIMESTAMPTZ,
    last_seen_at        TIMESTAMPTZ DEFAULT NOW(),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq            BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq')
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_devices_one_active_esp32_per_user
    ON public.devices (user_id)
    WHERE (device_type = 'ESP32' AND is_active = TRUE);

CREATE UNIQUE INDEX IF NOT EXISTS idx_devices_android_hw_per_user
    ON public.devices (user_id, hardware_uid)
    WHERE (device_type = 'ANDROID' AND hardware_uid IS NOT NULL);

CREATE INDEX IF NOT EXISTS idx_devices_user_active
    ON public.devices (user_id, is_active);

DROP TRIGGER IF EXISTS trg_devices_sync ON public.devices;
CREATE TRIGGER trg_devices_sync
BEFORE UPDATE ON public.devices
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

-- Backend-only short-lived BLE pairing session tokens (no direct client RLS policy)
CREATE TABLE IF NOT EXISTS public.device_pairing_sessions (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id         UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    token_hash      TEXT NOT NULL UNIQUE,
    expires_at      TIMESTAMPTZ NOT NULL,
    consumed_at     TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_pairing_sessions_expiry
    ON public.device_pairing_sessions (expires_at);

-- ============================================================================
-- 3. CUSTOM TEMPLATES (Syncs user-defined templates across multiple Android logins)
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.custom_templates (
    id                  UUID PRIMARY KEY,
    user_id             UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    name                TEXT NOT NULL CHECK (char_length(name) BETWEEN 1 AND 80),
    icon_key            TEXT NOT NULL DEFAULT 'custom',
    field_schema        JSONB NOT NULL DEFAULT '[]'::jsonb,
    client_updated_at   TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    deleted_at          TIMESTAMPTZ,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq            BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq')
);

CREATE INDEX IF NOT EXISTS idx_custom_templates_user_sync
    ON public.custom_templates (user_id, sync_seq);

DROP TRIGGER IF EXISTS trg_custom_templates_sync ON public.custom_templates;
CREATE TRIGGER trg_custom_templates_sync
BEFORE UPDATE ON public.custom_templates
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

-- ============================================================================
-- 4. REMINDERS
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.reminders (
    id                      UUID PRIMARY KEY,
    user_id                 UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    template_type           TEXT NOT NULL CHECK (template_type IN (
                                'STANDARD', 'MEDICATION', 'EXERCISE', 'WATER', 'MEETING', 'READING', 'CUSTOM'
                            )),
    custom_template_id      UUID REFERENCES public.custom_templates(id) ON DELETE SET NULL,
    title                   TEXT NOT NULL CHECK (char_length(title) BETWEEN 1 AND 120),
    description             TEXT NOT NULL DEFAULT '',
    status                  TEXT NOT NULL DEFAULT 'ENABLED' CHECK (status IN ('ENABLED', 'DISABLED')),
    completion_tracking     BOOLEAN NOT NULL DEFAULT TRUE,
    repeat_notif_enabled    BOOLEAN NOT NULL DEFAULT FALSE,
    repeat_interval_min     INT  NOT NULL DEFAULT 5 CHECK (repeat_interval_min BETWEEN 1 AND 120),
    repeat_max_count        INT  NOT NULL DEFAULT 3 CHECK (repeat_max_count BETWEEN 1 AND 20),
    client_updated_at       TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    last_modified_device_id UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    deleted_at              TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq                BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq')
);

CREATE INDEX IF NOT EXISTS idx_reminders_user_sync
    ON public.reminders (user_id, sync_seq);
CREATE INDEX IF NOT EXISTS idx_reminders_user_active
    ON public.reminders (user_id, status)
    WHERE deleted_at IS NULL;

DROP TRIGGER IF EXISTS trg_reminders_sync ON public.reminders;
CREATE TRIGGER trg_reminders_sync
BEFORE UPDATE ON public.reminders
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

-- ============================================================================
-- 5. REMINDER SCHEDULES (1:1 normalized schedule definition)
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.reminder_schedules (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    reminder_id     UUID NOT NULL UNIQUE REFERENCES public.reminders(id) ON DELETE CASCADE,
    user_id         UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    frequency       TEXT NOT NULL CHECK (frequency IN ('ONCE', 'DAILY', 'WEEKLY', 'INTERVAL_DAYS')),
    times           TIME[] NOT NULL CHECK (cardinality(times) >= 1 AND cardinality(times) <= 24),
    days_of_week    SMALLINT[] NOT NULL DEFAULT '{}', -- ISO 1=Mon .. 7=Sun
    interval_days   INT NOT NULL DEFAULT 1 CHECK (interval_days >= 1),
    start_date      DATE NOT NULL,
    end_date        DATE,
    timezone        TEXT NOT NULL DEFAULT 'Asia/Bangkok',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq        BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq'),
    CONSTRAINT chk_valid_date_range CHECK (end_date IS NULL OR end_date >= start_date)
);

CREATE INDEX IF NOT EXISTS idx_reminder_schedules_user_sync
    ON public.reminder_schedules (user_id, sync_seq);

DROP TRIGGER IF EXISTS trg_reminder_schedules_sync ON public.reminder_schedules;
CREATE TRIGGER trg_reminder_schedules_sync
BEFORE UPDATE ON public.reminder_schedules
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

-- ============================================================================
-- 6. REMINDER CUSTOM FIELDS
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.reminder_custom_fields (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    reminder_id     UUID NOT NULL REFERENCES public.reminders(id) ON DELETE CASCADE,
    user_id         UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    field_key       TEXT NOT NULL,
    field_label     TEXT NOT NULL,
    field_type      TEXT NOT NULL DEFAULT 'TEXT' CHECK (field_type IN ('TEXT', 'NUMBER', 'UNIT', 'LIST')),
    field_value     TEXT NOT NULL,
    sort_order      SMALLINT NOT NULL DEFAULT 0,
    deleted_at      TIMESTAMPTZ,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq        BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq'),
    UNIQUE (reminder_id, field_key)
);

CREATE INDEX IF NOT EXISTS idx_reminder_custom_fields_user_sync
    ON public.reminder_custom_fields (user_id, sync_seq);

DROP TRIGGER IF EXISTS trg_reminder_custom_fields_sync ON public.reminder_custom_fields;
CREATE TRIGGER trg_reminder_custom_fields_sync
BEFORE UPDATE ON public.reminder_custom_fields
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

-- ============================================================================
-- 7. REMINDER OCCURRENCES (Shared Action State Across Android & ESP32)
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.reminder_occurrences (
    id                      UUID PRIMARY KEY,
    reminder_id             UUID NOT NULL REFERENCES public.reminders(id) ON DELETE CASCADE,
    user_id                 UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    scheduled_date          DATE NOT NULL,
    scheduled_time          TIME NOT NULL,
    scheduled_at            TIMESTAMPTZ NOT NULL,
    effective_trigger_at    TIMESTAMPTZ NOT NULL,
    state                   TEXT NOT NULL DEFAULT 'PENDING' CHECK (state IN (
                                'PENDING', 'TRIGGERED', 'SNOOZED', 'MISSED',
                                'DISMISSED', 'DISMISSED_TODAY', 'COMPLETED'
                            )),
    snooze_count            SMALLINT NOT NULL DEFAULT 0,
    repeat_fired_count      SMALLINT NOT NULL DEFAULT 0,
    acted_at                TIMESTAMPTZ,
    acted_by_device_id      UUID REFERENCES public.devices(id) ON DELETE SET NULL,
    last_idempotency_key    UUID,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq                BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq'),
    UNIQUE (reminder_id, scheduled_date, scheduled_time)
);

CREATE INDEX IF NOT EXISTS idx_occurrences_user_sync
    ON public.reminder_occurrences (user_id, sync_seq);
CREATE INDEX IF NOT EXISTS idx_occurrences_user_date
    ON public.reminder_occurrences (user_id, scheduled_date);

DROP TRIGGER IF EXISTS trg_occurrences_sync ON public.reminder_occurrences;
CREATE TRIGGER trg_occurrences_sync
BEFORE UPDATE ON public.reminder_occurrences
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

CREATE TABLE IF NOT EXISTS public.occurrence_action_dedup (
    idempotency_key UUID PRIMARY KEY,
    user_id         UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    occurrence_id   UUID NOT NULL REFERENCES public.reminder_occurrences(id) ON DELETE CASCADE,
    action_type     TEXT NOT NULL,
    processed_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_occurrence_dedup_processed_at
    ON public.occurrence_action_dedup (processed_at);

-- ============================================================================
-- 8. NOTIFICATION HISTORY (60-Day Retention)
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.notification_history (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    occurrence_id       UUID UNIQUE REFERENCES public.reminder_occurrences(id) ON DELETE SET NULL,
    reminder_id         UUID REFERENCES public.reminders(id) ON DELETE SET NULL,
    reminder_title      TEXT NOT NULL,
    notification_date   DATE NOT NULL,
    notification_time   TIME NOT NULL,
    final_status        TEXT NOT NULL CHECK (final_status IN (
                            'TRIGGERED', 'SNOOZED', 'COMPLETED', 'DISMISSED', 'DISMISSED_TODAY', 'MISSED'
                        )),
    acted_at            TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    sync_seq            BIGINT NOT NULL DEFAULT nextval('public.global_sync_seq')
);

CREATE INDEX IF NOT EXISTS idx_history_user_date
    ON public.notification_history (user_id, notification_date DESC, notification_time DESC);
CREATE INDEX IF NOT EXISTS idx_history_user_sync
    ON public.notification_history (user_id, sync_seq);

DROP TRIGGER IF EXISTS trg_history_sync ON public.notification_history;
CREATE TRIGGER trg_history_sync
BEFORE UPDATE ON public.notification_history
FOR EACH ROW EXECUTE FUNCTION public.touch_sync_metadata();

-- ============================================================================
-- 9. DEVICE SYNC STATE
-- ============================================================================
CREATE TABLE IF NOT EXISTS public.device_sync_state (
    device_id               UUID PRIMARY KEY REFERENCES public.devices(id) ON DELETE CASCADE,
    user_id                 UUID NOT NULL REFERENCES public.profiles(id) ON DELETE CASCADE,
    last_pulled_seq         BIGINT NOT NULL DEFAULT 0,
    last_pushed_at          TIMESTAMPTZ,
    last_pulled_at          TIMESTAMPTZ,
    last_sync_status        TEXT NOT NULL DEFAULT 'SYNCED' CHECK (last_sync_status IN ('SYNCED', 'FAILED')),
    last_error_code         TEXT,
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_device_sync_state_user
    ON public.device_sync_state (user_id);

-- ============================================================================
-- 10. STRICT ROW-LEVEL SECURITY (Account Isolation + Instant ESP32 Revocation)
-- ============================================================================
CREATE OR REPLACE FUNCTION public.is_authorized_caller(target_user_id UUID)
RETURNS BOOLEAN
LANGUAGE sql
STABLE
SECURITY DEFINER
SET search_path = public
AS $$
    SELECT
        auth.uid() IS NOT NULL
        AND auth.uid() = target_user_id
        AND (
            (auth.jwt() -> 'app_metadata' ->> 'device_id') IS NULL
            OR EXISTS (
                SELECT 1
                FROM public.devices d
                WHERE d.id = (auth.jwt() -> 'app_metadata' ->> 'device_id')::uuid
                  AND d.user_id = auth.uid()
                  AND d.device_type = 'ESP32'
                  AND d.is_active = TRUE
            )
        );
$$;

ALTER TABLE public.profiles                ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.devices                 ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.device_pairing_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.custom_templates        ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.reminders               ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.reminder_schedules      ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.reminder_custom_fields  ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.reminder_occurrences    ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.occurrence_action_dedup ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.notification_history    ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.device_sync_state       ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS pol_profiles_owner ON public.profiles;
CREATE POLICY pol_profiles_owner ON public.profiles
    FOR ALL TO authenticated
    USING (public.is_authorized_caller(id))
    WITH CHECK (public.is_authorized_caller(id));

DO $$
DECLARE
    tbl TEXT;
BEGIN
    FOREACH tbl IN ARRAY ARRAY[
        'devices',
        'custom_templates',
        'reminders',
        'reminder_schedules',
        'reminder_custom_fields',
        'reminder_occurrences',
        'occurrence_action_dedup',
        'notification_history',
        'device_sync_state'
    ]
    LOOP
        EXECUTE format('DROP POLICY IF EXISTS pol_%I_owner ON public.%I;', tbl, tbl);
        EXECUTE format(
            'CREATE POLICY pol_%I_owner ON public.%I FOR ALL TO authenticated '
            'USING (public.is_authorized_caller(user_id)) '
            'WITH CHECK (public.is_authorized_caller(user_id));',
            tbl, tbl
        );
    END LOOP;
END $$;
