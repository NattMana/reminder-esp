-- ============================================================================
-- General Reminder System V1
-- Migration 002: Sync RPCs (LWW + Monotonic Occurrence State Lattice) & 60d Purge
-- ============================================================================

-- State precedence rank:
-- Non-terminal (< 10): PENDING=0, TRIGGERED=1, SNOOZED=2, MISSED=2
-- Terminal (>= 10):    DISMISSED=10, DISMISSED_TODAY=11, COMPLETED=12
CREATE OR REPLACE FUNCTION public.occurrence_state_rank(p_state TEXT)
RETURNS INT
LANGUAGE sql
IMMUTABLE
PARALLEL SAFE
AS $$
    SELECT CASE p_state
        WHEN 'PENDING'         THEN 0
        WHEN 'TRIGGERED'       THEN 1
        WHEN 'SNOOZED'         THEN 2
        WHEN 'MISSED'          THEN 2
        WHEN 'DISMISSED'       THEN 10
        WHEN 'DISMISSED_TODAY' THEN 11
        WHEN 'COMPLETED'       THEN 12
        ELSE -1
    END;
$$;

-- ============================================================================
-- Helper RPC: Register or refresh an Android device entry on login
-- ============================================================================
CREATE OR REPLACE FUNCTION public.register_android_device(
    p_hardware_uid TEXT,
    p_device_name  TEXT,
    p_app_version  TEXT DEFAULT '1.0.0'
)
RETURNS UUID
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
    v_user_id   UUID := auth.uid();
    v_device_id UUID;
BEGIN
    IF v_user_id IS NULL OR NOT public.is_authorized_caller(v_user_id) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = '42501';
    END IF;

    INSERT INTO public.devices (
        user_id, device_type, device_name, hardware_uid, firmware_or_app_ver, is_active, last_seen_at
    )
    VALUES (
        v_user_id, 'ANDROID', COALESCE(NULLIF(trim(p_device_name), ''), 'Android Device'),
        p_hardware_uid, p_app_version, TRUE, NOW()
    )
    ON CONFLICT (user_id, hardware_uid) WHERE (device_type = 'ANDROID' AND hardware_uid IS NOT NULL)
    DO UPDATE SET
        device_name         = EXCLUDED.device_name,
        firmware_or_app_ver = EXCLUDED.firmware_or_app_ver,
        is_active           = TRUE,
        last_seen_at        = NOW()
    RETURNING id INTO v_device_id;

    INSERT INTO public.device_sync_state (device_id, user_id)
    VALUES (v_device_id, v_user_id)
    ON CONFLICT (device_id) DO NOTHING;

    RETURN v_device_id;
END;
$$;

-- ============================================================================
-- Helper RPC: Unpair active ESP32 from Android Settings
-- ============================================================================
CREATE OR REPLACE FUNCTION public.unpair_esp32_device()
RETURNS BOOLEAN
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
    v_user_id UUID := auth.uid();
    v_count   INT;
BEGIN
    IF v_user_id IS NULL OR NOT public.is_authorized_caller(v_user_id) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = '42501';
    END IF;

    UPDATE public.devices
    SET is_active = FALSE,
        revoked_at = NOW(),
        secret_hash = NULL
    WHERE user_id = v_user_id
      AND device_type = 'ESP32'
      AND is_active = TRUE;

    GET DIAGNOSTICS v_count = ROW_COUNT;
    RETURN v_count > 0;
END;
$$;

-- ============================================================================
-- Core Contract 3: POST /occurrences/:id/action -> public.occurrence_action(...)
-- Enforces idempotency, monotonic terminal-state preservation, Dismiss-for-Today
-- sibling expansion, and notification_history snapshot logging.
-- ============================================================================
CREATE OR REPLACE FUNCTION public.occurrence_action(
    p_idempotency_key UUID,
    p_device_id       UUID,
    p_occurrence_id   UUID,
    p_reminder_id     UUID,
    p_scheduled_date  DATE,
    p_scheduled_time  TIME,
    p_action          TEXT,
    p_snooze_minutes  INT DEFAULT 10,
    p_acted_at        TIMESTAMPTZ DEFAULT NOW()
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
    v_user_id         UUID := auth.uid();
    v_det_occ_id      UUID;
    v_reminder        public.reminders%ROWTYPE;
    v_schedule        public.reminder_schedules%ROWTYPE;
    v_existing        public.reminder_occurrences%ROWTYPE;
    v_has_existing    BOOLEAN := FALSE;
    v_target_state    TEXT;
    v_cur_rank        INT;
    v_new_rank        INT;
    v_acted_ts        TIMESTAMPTZ := LEAST(COALESCE(p_acted_at, NOW()), NOW() + INTERVAL '5 minutes');
    v_sched_at        TIMESTAMPTZ;
    v_eff_at          TIMESTAMPTZ;
    v_resolution      TEXT := 'APPLIED';
    v_sib_time        TIME;
    v_sib_id          UUID;
    v_sib_sched_at    TIMESTAMPTZ;
    v_affected_ids    UUID[] := ARRAY[]::UUID[];
    v_affected_json   JSONB;
BEGIN
    IF v_user_id IS NULL OR NOT public.is_authorized_caller(v_user_id) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = '42501';
    END IF;

    -- 1. Validate reminder ownership & fetch schedule/timezone
    SELECT * INTO v_reminder
    FROM public.reminders
    WHERE id = p_reminder_id AND user_id = v_user_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'REMINDER_NOT_FOUND' USING ERRCODE = 'P0002';
    END IF;

    SELECT * INTO v_schedule
    FROM public.reminder_schedules
    WHERE reminder_id = p_reminder_id AND user_id = v_user_id;

    v_det_occ_id := public.compute_occurrence_id(p_reminder_id, p_scheduled_date, p_scheduled_time);
    v_sched_at   := ((p_scheduled_date::text || ' ' || p_scheduled_time::text)::timestamp)
                    AT TIME ZONE COALESCE(v_schedule.timezone, 'Asia/Bangkok');

    -- 2. Idempotency short-circuit
    IF p_idempotency_key IS NOT NULL AND EXISTS (
        SELECT 1 FROM public.occurrence_action_dedup
        WHERE idempotency_key = p_idempotency_key AND user_id = v_user_id
    ) THEN
        SELECT COALESCE(jsonb_agg(jsonb_build_object(
            'id', o.id,
            'reminder_id', o.reminder_id,
            'scheduled_date', o.scheduled_date,
            'scheduled_time', o.scheduled_time,
            'scheduled_at', o.scheduled_at,
            'effective_trigger_at', o.effective_trigger_at,
            'state', o.state,
            'snooze_count', o.snooze_count,
            'acted_at', o.acted_at,
            'sync_seq', o.sync_seq
        )), '[]'::jsonb)
        INTO v_affected_json
        FROM public.reminder_occurrences o
        WHERE o.id = v_det_occ_id AND o.user_id = v_user_id;

        RETURN jsonb_build_object(
            'deduplicated', TRUE,
            'resolution', 'DUPLICATE_IDEMPOTENCY_KEY',
            'affected_occurrences', v_affected_json
        );
    END IF;

    -- 3. Map requested action to target state
    v_target_state := CASE upper(p_action)
        WHEN 'TRIGGERED'         THEN 'TRIGGERED'
        WHEN 'SNOOZE'            THEN 'SNOOZED'
        WHEN 'SNOOZED'           THEN 'SNOOZED'
        WHEN 'MISSED'            THEN 'MISSED'
        WHEN 'DISMISS'           THEN 'DISMISSED'
        WHEN 'DISMISSED'         THEN 'DISMISSED'
        WHEN 'DISMISS_FOR_TODAY' THEN 'DISMISSED_TODAY'
        WHEN 'DISMISSED_TODAY'   THEN 'DISMISSED_TODAY'
        WHEN 'COMPLETE'          THEN CASE WHEN v_reminder.completion_tracking THEN 'COMPLETED' ELSE 'DISMISSED' END
        WHEN 'COMPLETED'         THEN CASE WHEN v_reminder.completion_tracking THEN 'COMPLETED' ELSE 'DISMISSED' END
        ELSE NULL
    END;

    IF v_target_state IS NULL THEN
        RAISE EXCEPTION 'INVALID_ACTION: %', p_action USING ERRCODE = '22023';
    END IF;

    v_new_rank := public.occurrence_state_rank(v_target_state);

    -- 4. Lock existing occurrence if present
    SELECT * INTO v_existing
    FROM public.reminder_occurrences
    WHERE id = v_det_occ_id AND user_id = v_user_id
    FOR UPDATE;

    v_has_existing := FOUND;

    IF v_has_existing THEN
        v_cur_rank := public.occurrence_state_rank(v_existing.state);

        -- Monotonic Terminal Rule: Once rank >= 10, never revert to non-terminal,
        -- and only upgrade if incoming terminal rank is strictly higher (e.g. COMPLETED > DISMISSED).
        IF v_cur_rank >= 10 AND v_new_rank <= v_cur_rank THEN
            v_resolution := 'KEPT_TERMINAL';
            v_affected_ids := array_append(v_affected_ids, v_det_occ_id);
        ELSIF v_existing.state = 'SNOOZED' AND v_target_state = 'MISSED' THEN
            -- Do not let a stale missed-check overwrite an active snooze
            v_resolution := 'KEPT_ACTIVE_SNOOZE';
            v_affected_ids := array_append(v_affected_ids, v_det_occ_id);
        ELSE
            v_eff_at := CASE
                WHEN v_target_state = 'SNOOZED' THEN v_acted_ts + make_interval(mins => GREATEST(COALESCE(p_snooze_minutes, 10), 1))
                ELSE v_existing.effective_trigger_at
            END;

            UPDATE public.reminder_occurrences
            SET state                = v_target_state,
                effective_trigger_at = v_eff_at,
                snooze_count         = CASE WHEN v_target_state = 'SNOOZED' THEN v_existing.snooze_count + 1 ELSE v_existing.snooze_count END,
                acted_at             = v_acted_ts,
                acted_by_device_id   = p_device_id,
                last_idempotency_key = COALESCE(p_idempotency_key, last_idempotency_key)
            WHERE id = v_det_occ_id;

            v_affected_ids := array_append(v_affected_ids, v_det_occ_id);
        END IF;
    ELSE
        v_eff_at := CASE
            WHEN v_target_state = 'SNOOZED' THEN v_acted_ts + make_interval(mins => GREATEST(COALESCE(p_snooze_minutes, 10), 1))
            ELSE v_sched_at
        END;

        INSERT INTO public.reminder_occurrences (
            id, reminder_id, user_id, scheduled_date, scheduled_time,
            scheduled_at, effective_trigger_at, state, snooze_count,
            acted_at, acted_by_device_id, last_idempotency_key
        )
        VALUES (
            v_det_occ_id, p_reminder_id, v_user_id, p_scheduled_date, p_scheduled_time,
            v_sched_at, v_eff_at, v_target_state,
            CASE WHEN v_target_state = 'SNOOZED' THEN 1 ELSE 0 END,
            v_acted_ts, p_device_id, p_idempotency_key
        );

        v_affected_ids := array_append(v_affected_ids, v_det_occ_id);
    END IF;

    -- 5. Record history snapshot when applied (terminal states + MISSED/SNOOZED/TRIGGERED progression)
    IF v_resolution = 'APPLIED' THEN
        INSERT INTO public.notification_history (
            user_id, occurrence_id, reminder_id, reminder_title,
            notification_date, notification_time, final_status, acted_at
        )
        VALUES (
            v_user_id, v_det_occ_id, p_reminder_id, v_reminder.title,
            p_scheduled_date, p_scheduled_time, v_target_state, v_acted_ts
        )
        ON CONFLICT (occurrence_id) DO UPDATE SET
            final_status = EXCLUDED.final_status,
            acted_at     = EXCLUDED.acted_at;
    END IF;

    -- 6. Expand DISMISS_FOR_TODAY across remaining scheduled times on p_scheduled_date
    IF v_target_state = 'DISMISSED_TODAY' AND v_schedule.times IS NOT NULL THEN
        FOREACH v_sib_time IN ARRAY v_schedule.times
        LOOP
            IF v_sib_time > p_scheduled_time THEN
                v_sib_id := public.compute_occurrence_id(p_reminder_id, p_scheduled_date, v_sib_time);
                v_sib_sched_at := ((p_scheduled_date::text || ' ' || v_sib_time::text)::timestamp)
                                  AT TIME ZONE COALESCE(v_schedule.timezone, 'Asia/Bangkok');

                INSERT INTO public.reminder_occurrences (
                    id, reminder_id, user_id, scheduled_date, scheduled_time,
                    scheduled_at, effective_trigger_at, state, acted_at, acted_by_device_id
                )
                VALUES (
                    v_sib_id, p_reminder_id, v_user_id, p_scheduled_date, v_sib_time,
                    v_sib_sched_at, v_sib_sched_at, 'DISMISSED_TODAY', v_acted_ts, p_device_id
                )
                ON CONFLICT (id) DO UPDATE
                    SET state              = 'DISMISSED_TODAY',
                        acted_at           = EXCLUDED.acted_at,
                        acted_by_device_id = EXCLUDED.acted_by_device_id
                    WHERE public.occurrence_state_rank(public.reminder_occurrences.state) < 11;

                INSERT INTO public.notification_history (
                    user_id, occurrence_id, reminder_id, reminder_title,
                    notification_date, notification_time, final_status, acted_at
                )
                VALUES (
                    v_user_id, v_sib_id, p_reminder_id, v_reminder.title,
                    p_scheduled_date, v_sib_time, 'DISMISSED_TODAY', v_acted_ts
                )
                ON CONFLICT (occurrence_id) DO UPDATE
                    SET final_status = 'DISMISSED_TODAY',
                        acted_at     = EXCLUDED.acted_at
                    WHERE public.occurrence_state_rank(public.notification_history.final_status) < 11;

                v_affected_ids := array_append(v_affected_ids, v_sib_id);
            END IF;
        END LOOP;
    END IF;

    -- 7. Record idempotency key
    IF p_idempotency_key IS NOT NULL THEN
        INSERT INTO public.occurrence_action_dedup (
            idempotency_key, user_id, occurrence_id, action_type
        )
        VALUES (
            p_idempotency_key, v_user_id, v_det_occ_id, upper(p_action)
        )
        ON CONFLICT (idempotency_key) DO NOTHING;
    END IF;

    SELECT COALESCE(jsonb_agg(jsonb_build_object(
        'id', o.id,
        'reminder_id', o.reminder_id,
        'scheduled_date', o.scheduled_date,
        'scheduled_time', o.scheduled_time,
        'scheduled_at', o.scheduled_at,
        'effective_trigger_at', o.effective_trigger_at,
        'state', o.state,
        'snooze_count', o.snooze_count,
        'acted_at', o.acted_at,
        'acted_by_device_id', o.acted_by_device_id,
        'sync_seq', o.sync_seq
    ) ORDER BY o.scheduled_time), '[]'::jsonb)
    INTO v_affected_json
    FROM public.reminder_occurrences o
    WHERE o.id = ANY(v_affected_ids) AND o.user_id = v_user_id;

    RETURN jsonb_build_object(
        'deduplicated', FALSE,
        'resolution', v_resolution,
        'affected_occurrences', v_affected_json
    );
END;
$$;

-- ============================================================================
-- Core Contract 2: POST /sync/push -> public.sync_push(...)
-- Atomically applies offline CRUD batches (LWW on client_updated_at) + queued actions
-- ============================================================================
CREATE OR REPLACE FUNCTION public.sync_push(
    p_device_id          UUID DEFAULT NULL,
    p_profile_patch      JSONB DEFAULT NULL,
    p_custom_templates   JSONB DEFAULT '[]'::jsonb,
    p_reminders          JSONB DEFAULT '[]'::jsonb,
    p_occurrence_actions JSONB DEFAULT '[]'::jsonb
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
    v_user_id           UUID := auth.uid();
    v_item              JSONB;
    v_field             JSONB;
    v_existing_ts       TIMESTAMPTZ;
    v_incoming_ts       TIMESTAMPTZ;
    v_rem_id            UUID;
    v_tpl_id            UUID;
    v_rem_results       JSONB := '[]'::jsonb;
    v_tpl_results       JSONB := '[]'::jsonb;
    v_occ_results       JSONB := '[]'::jsonb;
    v_occ_res           JSONB;
    v_curr_seq          BIGINT;
    v_win_rem           JSONB;
    v_kept_keys         TEXT[];
BEGIN
    IF v_user_id IS NULL OR NOT public.is_authorized_caller(v_user_id) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = '42501';
    END IF;

    -- 1. Profile LWW patch (language / timezone / grace_minutes)
    IF p_profile_patch IS NOT NULL AND jsonb_typeof(p_profile_patch) = 'object' THEN
        v_incoming_ts := LEAST(
            COALESCE((p_profile_patch ->> 'client_updated_at')::timestamptz, NOW()),
            NOW() + INTERVAL '5 minutes'
        );
        UPDATE public.profiles
        SET language          = COALESCE(p_profile_patch ->> 'language', language),
            timezone          = COALESCE(p_profile_patch ->> 'timezone', timezone),
            grace_minutes     = COALESCE((p_profile_patch ->> 'grace_minutes')::int, grace_minutes),
            client_updated_at = v_incoming_ts
        WHERE id = v_user_id
          AND client_updated_at <= v_incoming_ts;
    END IF;

    -- 2. Custom Templates LWW upsert
    FOR v_item IN SELECT * FROM jsonb_array_elements(COALESCE(p_custom_templates, '[]'::jsonb))
    LOOP
        v_tpl_id := (v_item ->> 'id')::uuid;
        v_incoming_ts := LEAST(
            COALESCE((v_item ->> 'client_updated_at')::timestamptz, NOW()),
            NOW() + INTERVAL '5 minutes'
        );

        SELECT client_updated_at INTO v_existing_ts
        FROM public.custom_templates
        WHERE id = v_tpl_id AND user_id = v_user_id
        FOR UPDATE;

        IF NOT FOUND THEN
            INSERT INTO public.custom_templates (
                id, user_id, name, icon_key, field_schema, client_updated_at, deleted_at
            )
            VALUES (
                v_tpl_id,
                v_user_id,
                v_item ->> 'name',
                COALESCE(v_item ->> 'icon_key', 'custom'),
                COALESCE(v_item -> 'field_schema', '[]'::jsonb),
                v_incoming_ts,
                (v_item ->> 'deleted_at')::timestamptz
            )
            RETURNING sync_seq INTO v_curr_seq;

            v_tpl_results := v_tpl_results || jsonb_build_object('id', v_tpl_id, 'outcome', 'APPLIED', 'sync_seq', v_curr_seq);
        ELSIF v_incoming_ts >= v_existing_ts THEN
            UPDATE public.custom_templates
            SET name              = COALESCE(v_item ->> 'name', name),
                icon_key          = COALESCE(v_item ->> 'icon_key', icon_key),
                field_schema      = COALESCE(v_item -> 'field_schema', field_schema),
                client_updated_at = v_incoming_ts,
                deleted_at        = (v_item ->> 'deleted_at')::timestamptz
            WHERE id = v_tpl_id AND user_id = v_user_id
            RETURNING sync_seq INTO v_curr_seq;

            v_tpl_results := v_tpl_results || jsonb_build_object('id', v_tpl_id, 'outcome', 'APPLIED', 'sync_seq', v_curr_seq);
        ELSE
            v_tpl_results := v_tpl_results || jsonb_build_object('id', v_tpl_id, 'outcome', 'SUPERSEDED_BY_SERVER');
        END IF;
    END LOOP;

    -- 3. Reminders + Schedule + Custom Fields LWW upsert
    FOR v_item IN SELECT * FROM jsonb_array_elements(COALESCE(p_reminders, '[]'::jsonb))
    LOOP
        v_rem_id := (v_item ->> 'id')::uuid;
        v_incoming_ts := LEAST(
            COALESCE((v_item ->> 'client_updated_at')::timestamptz, NOW()),
            NOW() + INTERVAL '5 minutes'
        );

        SELECT client_updated_at INTO v_existing_ts
        FROM public.reminders
        WHERE id = v_rem_id AND user_id = v_user_id
        FOR UPDATE;

        IF NOT FOUND OR v_incoming_ts >= v_existing_ts THEN
            INSERT INTO public.reminders (
                id, user_id, template_type, custom_template_id, title, description,
                status, completion_tracking, repeat_notif_enabled, repeat_interval_min,
                repeat_max_count, client_updated_at, last_modified_device_id, deleted_at
            )
            VALUES (
                v_rem_id,
                v_user_id,
                COALESCE(v_item ->> 'template_type', 'STANDARD'),
                NULLIF(v_item ->> 'custom_template_id', '')::uuid,
                v_item ->> 'title',
                COALESCE(v_item ->> 'description', ''),
                COALESCE(v_item ->> 'status', 'ENABLED'),
                COALESCE((v_item ->> 'completion_tracking')::boolean, TRUE),
                COALESCE((v_item ->> 'repeat_notif_enabled')::boolean, FALSE),
                COALESCE((v_item ->> 'repeat_interval_min')::int, 5),
                COALESCE((v_item ->> 'repeat_max_count')::int, 3),
                v_incoming_ts,
                p_device_id,
                (v_item ->> 'deleted_at')::timestamptz
            )
            ON CONFLICT (id) DO UPDATE SET
                template_type           = EXCLUDED.template_type,
                custom_template_id      = EXCLUDED.custom_template_id,
                title                   = EXCLUDED.title,
                description             = EXCLUDED.description,
                status                  = EXCLUDED.status,
                completion_tracking     = EXCLUDED.completion_tracking,
                repeat_notif_enabled    = EXCLUDED.repeat_notif_enabled,
                repeat_interval_min     = EXCLUDED.repeat_interval_min,
                repeat_max_count        = EXCLUDED.repeat_max_count,
                client_updated_at       = EXCLUDED.client_updated_at,
                last_modified_device_id = EXCLUDED.last_modified_device_id,
                deleted_at              = EXCLUDED.deleted_at
            RETURNING sync_seq INTO v_curr_seq;

            -- Upsert 1:1 schedule if provided
            IF v_item ? 'schedule' AND jsonb_typeof(v_item -> 'schedule') = 'object' THEN
                INSERT INTO public.reminder_schedules (
                    reminder_id, user_id, frequency, times, days_of_week,
                    interval_days, start_date, end_date, timezone
                )
                VALUES (
                    v_rem_id,
                    v_user_id,
                    COALESCE(v_item -> 'schedule' ->> 'frequency', 'DAILY'),
                    ARRAY(SELECT (x)::time FROM jsonb_array_elements_text(v_item -> 'schedule' -> 'times') AS x),
                    COALESCE(
                        ARRAY(SELECT (x)::smallint FROM jsonb_array_elements_text(COALESCE(v_item -> 'schedule' -> 'days_of_week', '[]'::jsonb)) AS x),
                        '{}'::smallint[]
                    ),
                    COALESCE((v_item -> 'schedule' ->> 'interval_days')::int, 1),
                    (v_item -> 'schedule' ->> 'start_date')::date,
                    NULLIF(v_item -> 'schedule' ->> 'end_date', '')::date,
                    COALESCE(v_item -> 'schedule' ->> 'timezone', 'Asia/Bangkok')
                )
                ON CONFLICT (reminder_id) DO UPDATE SET
                    frequency     = EXCLUDED.frequency,
                    times         = EXCLUDED.times,
                    days_of_week  = EXCLUDED.days_of_week,
                    interval_days = EXCLUDED.interval_days,
                    start_date    = EXCLUDED.start_date,
                    end_date      = EXCLUDED.end_date,
                    timezone      = EXCLUDED.timezone;
            END IF;

            -- Replace/sync custom fields if provided
            IF v_item ? 'custom_fields' AND jsonb_typeof(v_item -> 'custom_fields') = 'array' THEN
                v_kept_keys := ARRAY[]::TEXT[];
                FOR v_field IN SELECT * FROM jsonb_array_elements(v_item -> 'custom_fields')
                LOOP
                    v_kept_keys := array_append(v_kept_keys, v_field ->> 'field_key');
                    INSERT INTO public.reminder_custom_fields (
                        reminder_id, user_id, field_key, field_label, field_type, field_value, sort_order, deleted_at
                    )
                    VALUES (
                        v_rem_id,
                        v_user_id,
                        v_field ->> 'field_key',
                        COALESCE(v_field ->> 'field_label', v_field ->> 'field_key'),
                        COALESCE(v_field ->> 'field_type', 'TEXT'),
                        COALESCE(v_field ->> 'field_value', ''),
                        COALESCE((v_field ->> 'sort_order')::smallint, 0),
                        NULL
                    )
                    ON CONFLICT (reminder_id, field_key) DO UPDATE SET
                        field_label = EXCLUDED.field_label,
                        field_type  = EXCLUDED.field_type,
                        field_value = EXCLUDED.field_value,
                        sort_order  = EXCLUDED.sort_order,
                        deleted_at  = NULL;
                END LOOP;

                UPDATE public.reminder_custom_fields
                SET deleted_at = NOW()
                WHERE reminder_id = v_rem_id
                  AND user_id = v_user_id
                  AND deleted_at IS NULL
                  AND NOT (field_key = ANY(v_kept_keys));
            END IF;

            v_rem_results := v_rem_results || jsonb_build_object(
                'id', v_rem_id,
                'outcome', 'APPLIED',
                'sync_seq', v_curr_seq,
                'winning_record', NULL
            );
        ELSE
            -- Stale edit rejected by LWW: return authoritative server record so client converges
            SELECT jsonb_build_object(
                'id', r.id,
                'template_type', r.template_type,
                'custom_template_id', r.custom_template_id,
                'title', r.title,
                'description', r.description,
                'status', r.status,
                'completion_tracking', r.completion_tracking,
                'repeat_notif_enabled', r.repeat_notif_enabled,
                'repeat_interval_min', r.repeat_interval_min,
                'repeat_max_count', r.repeat_max_count,
                'client_updated_at', r.client_updated_at,
                'deleted_at', r.deleted_at,
                'sync_seq', r.sync_seq
            ) INTO v_win_rem
            FROM public.reminders r
            WHERE r.id = v_rem_id AND r.user_id = v_user_id;

            v_rem_results := v_rem_results || jsonb_build_object(
                'id', v_rem_id,
                'outcome', 'SUPERSEDED_BY_SERVER',
                'sync_seq', (v_win_rem ->> 'sync_seq')::bigint,
                'winning_record', v_win_rem
            );
        END IF;
    END LOOP;

    -- 4. Replay queued offline occurrence actions through occurrence_action(...)
    FOR v_item IN SELECT * FROM jsonb_array_elements(COALESCE(p_occurrence_actions, '[]'::jsonb))
    LOOP
        v_occ_res := public.occurrence_action(
            NULLIF(v_item ->> 'idempotency_key', '')::uuid,
            p_device_id,
            NULLIF(v_item ->> 'occurrence_id', '')::uuid,
            (v_item ->> 'reminder_id')::uuid,
            (v_item ->> 'scheduled_date')::date,
            (v_item ->> 'scheduled_time')::time,
            v_item ->> 'action',
            COALESCE((v_item ->> 'snooze_minutes')::int, 10),
            COALESCE((v_item ->> 'acted_at')::timestamptz, NOW())
        );
        v_occ_results := v_occ_results || v_occ_res;
    END LOOP;

    -- 5. Update device sync state
    IF p_device_id IS NOT NULL THEN
        INSERT INTO public.device_sync_state (device_id, user_id, last_pushed_at, last_sync_status, updated_at)
        VALUES (p_device_id, v_user_id, NOW(), 'SYNCED', NOW())
        ON CONFLICT (device_id) DO UPDATE SET
            last_pushed_at   = NOW(),
            last_sync_status = 'SYNCED',
            last_error_code  = NULL,
            updated_at       = NOW();

        UPDATE public.devices SET last_seen_at = NOW() WHERE id = p_device_id AND user_id = v_user_id;
    END IF;

    SELECT last_value INTO v_curr_seq FROM public.global_sync_seq;

    RETURN jsonb_build_object(
        'server_time', NOW(),
        'latest_sync_seq', v_curr_seq,
        'template_results', v_tpl_results,
        'reminders_results', v_rem_results,
        'occurrence_results', v_occ_results
    );
END;
$$;

-- ============================================================================
-- Core Contract 1: GET /sync/changes -> public.sync_pull(...)
-- Cursor-paginated incremental delta feed optimized for both Android & ESP32 (520KB SRAM)
-- ============================================================================
CREATE OR REPLACE FUNCTION public.sync_pull(
    p_since_seq       BIGINT DEFAULT 0,
    p_device_id       UUID DEFAULT NULL,
    p_limit           INT DEFAULT 100,
    p_include_history BOOLEAN DEFAULT TRUE
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY INVOKER
SET search_path = public
AS $$
DECLARE
    v_user_id       UUID := auth.uid();
    v_eff_limit     INT  := LEAST(GREATEST(COALESCE(p_limit, 100), 5), 250);
    v_profile_json  JSONB := NULL;
    v_tpl_json      JSONB := '[]'::jsonb;
    v_rem_json      JSONB := '[]'::jsonb;
    v_occ_json      JSONB := '[]'::jsonb;
    v_hist_json     JSONB := '[]'::jsonb;
    v_max_seq       BIGINT := p_since_seq;
    v_has_more      BOOLEAN := FALSE;
    v_rem_more      BOOLEAN := FALSE;
    v_occ_more      BOOLEAN := FALSE;
    v_hist_more     BOOLEAN := FALSE;
BEGIN
    IF v_user_id IS NULL OR NOT public.is_authorized_caller(v_user_id) THEN
        RAISE EXCEPTION 'UNAUTHORIZED' USING ERRCODE = '42501';
    END IF;

    -- 1. Profile delta
    SELECT jsonb_build_object(
        'id', p.id,
        'email', p.email,
        'display_name', p.display_name,
        'language', p.language,
        'timezone', p.timezone,
        'grace_minutes', p.grace_minutes,
        'client_updated_at', p.client_updated_at,
        'sync_seq', p.sync_seq
    )
    INTO v_profile_json
    FROM public.profiles p
    WHERE p.id = v_user_id AND p.sync_seq > p_since_seq;

    IF v_profile_json IS NOT NULL THEN
        v_max_seq := GREATEST(v_max_seq, (v_profile_json ->> 'sync_seq')::bigint);
    END IF;

    -- 2. Custom templates delta
    SELECT COALESCE(jsonb_agg(t_obj ORDER BY seq), '[]'::jsonb)
    INTO v_tpl_json
    FROM (
        SELECT ct.sync_seq AS seq,
               jsonb_build_object(
                   'id', ct.id,
                   'name', ct.name,
                   'icon_key', ct.icon_key,
                   'field_schema', ct.field_schema,
                   'client_updated_at', ct.client_updated_at,
                   'deleted_at', ct.deleted_at,
                   'sync_seq', ct.sync_seq
               ) AS t_obj
        FROM public.custom_templates ct
        WHERE ct.user_id = v_user_id
          AND ct.sync_seq > p_since_seq
          AND (p_since_seq > 0 OR ct.deleted_at IS NULL)
        ORDER BY ct.sync_seq ASC
        LIMIT v_eff_limit
    ) sub;

    SELECT GREATEST(v_max_seq, COALESCE(MAX((x ->> 'sync_seq')::bigint), v_max_seq))
    INTO v_max_seq
    FROM jsonb_array_elements(v_tpl_json) AS x;

    -- 3. Reminders delta (triggers whenever reminder, its schedule, or its custom fields changed)
    WITH changed_reminders AS (
        SELECT r.*,
               GREATEST(
                   r.sync_seq,
                   COALESCE(s.sync_seq, 0),
                   COALESCE((SELECT MAX(cf.sync_seq) FROM public.reminder_custom_fields cf WHERE cf.reminder_id = r.id), 0)
               ) AS effective_seq
        FROM public.reminders r
        LEFT JOIN public.reminder_schedules s ON s.reminder_id = r.id
        WHERE r.user_id = v_user_id
          AND (p_since_seq > 0 OR r.deleted_at IS NULL)
    ),
    filtered_reminders AS (
        SELECT *
        FROM changed_reminders
        WHERE effective_seq > p_since_seq
        ORDER BY effective_seq ASC
        LIMIT v_eff_limit + 1
    )
    SELECT
        COUNT(*) > v_eff_limit,
        COALESCE(jsonb_agg(r_obj ORDER BY eff_seq), '[]'::jsonb)
    INTO v_rem_more, v_rem_json
    FROM (
        SELECT fr.effective_seq AS eff_seq,
               jsonb_build_object(
                   'id', fr.id,
                   'template_type', fr.template_type,
                   'custom_template_id', fr.custom_template_id,
                   'title', fr.title,
                   'description', fr.description,
                   'status', fr.status,
                   'completion_tracking', fr.completion_tracking,
                   'repeat_notif_enabled', fr.repeat_notif_enabled,
                   'repeat_interval_min', fr.repeat_interval_min,
                   'repeat_max_count', fr.repeat_max_count,
                   'client_updated_at', fr.client_updated_at,
                   'deleted_at', fr.deleted_at,
                   'sync_seq', fr.effective_seq,
                   'schedule', (
                       SELECT jsonb_build_object(
                           'frequency', s.frequency,
                           'times', to_jsonb(ARRAY(SELECT to_char(t, 'HH24:MI:SS') FROM unnest(s.times) AS t)),
                           'days_of_week', to_jsonb(s.days_of_week),
                           'interval_days', s.interval_days,
                           'start_date', s.start_date,
                           'end_date', s.end_date,
                           'timezone', s.timezone
                       )
                       FROM public.reminder_schedules s
                       WHERE s.reminder_id = fr.id
                   ),
                   'custom_fields', COALESCE((
                       SELECT jsonb_agg(jsonb_build_object(
                           'field_key', cf.field_key,
                           'field_label', cf.field_label,
                           'field_type', cf.field_type,
                           'field_value', cf.field_value,
                           'sort_order', cf.sort_order
                       ) ORDER BY cf.sort_order, cf.field_key)
                       FROM public.reminder_custom_fields cf
                       WHERE cf.reminder_id = fr.id AND cf.deleted_at IS NULL
                   ), '[]'::jsonb)
               ) AS r_obj
        FROM (SELECT * FROM filtered_reminders ORDER BY effective_seq ASC LIMIT v_eff_limit) fr
    ) sub_r;

    SELECT GREATEST(v_max_seq, COALESCE(MAX((x ->> 'sync_seq')::bigint), v_max_seq))
    INTO v_max_seq
    FROM jsonb_array_elements(v_rem_json) AS x;

    -- 4. Occurrences delta
    WITH filtered_occ AS (
        SELECT *
        FROM public.reminder_occurrences o
        WHERE o.user_id = v_user_id
          AND o.sync_seq > p_since_seq
          AND o.scheduled_date >= (CURRENT_DATE - INTERVAL '60 days')
        ORDER BY o.sync_seq ASC
        LIMIT v_eff_limit + 1
    )
    SELECT
        COUNT(*) > v_eff_limit,
        COALESCE(jsonb_agg(o_obj ORDER BY seq), '[]'::jsonb)
    INTO v_occ_more, v_occ_json
    FROM (
        SELECT fo.sync_seq AS seq,
               jsonb_build_object(
                   'id', fo.id,
                   'reminder_id', fo.reminder_id,
                   'scheduled_date', fo.scheduled_date,
                   'scheduled_time', to_char(fo.scheduled_time, 'HH24:MI:SS'),
                   'scheduled_at', fo.scheduled_at,
                   'effective_trigger_at', fo.effective_trigger_at,
                   'state', fo.state,
                   'snooze_count', fo.snooze_count,
                   'acted_at', fo.acted_at,
                   'acted_by_device_id', fo.acted_by_device_id,
                   'sync_seq', fo.sync_seq
               ) AS o_obj
        FROM (SELECT * FROM filtered_occ ORDER BY sync_seq ASC LIMIT v_eff_limit) fo
    ) sub_o;

    SELECT GREATEST(v_max_seq, COALESCE(MAX((x ->> 'sync_seq')::bigint), v_max_seq))
    INTO v_max_seq
    FROM jsonb_array_elements(v_occ_json) AS x;

    -- 5. Notification history delta
    IF p_include_history THEN
        WITH filtered_hist AS (
            SELECT *
            FROM public.notification_history h
            WHERE h.user_id = v_user_id
              AND h.sync_seq > p_since_seq
              AND h.notification_date >= (CURRENT_DATE - INTERVAL '60 days')
            ORDER BY h.sync_seq ASC
            LIMIT v_eff_limit + 1
        )
        SELECT
            COUNT(*) > v_eff_limit,
            COALESCE(jsonb_agg(h_obj ORDER BY seq), '[]'::jsonb)
        INTO v_hist_more, v_hist_json
        FROM (
            SELECT fh.sync_seq AS seq,
                   jsonb_build_object(
                       'id', fh.id,
                       'occurrence_id', fh.occurrence_id,
                       'reminder_id', fh.reminder_id,
                       'reminder_title', fh.reminder_title,
                       'notification_date', fh.notification_date,
                       'notification_time', to_char(fh.notification_time, 'HH24:MI:SS'),
                       'final_status', fh.final_status,
                       'acted_at', fh.acted_at,
                       'sync_seq', fh.sync_seq
                   ) AS h_obj
            FROM (SELECT * FROM filtered_hist ORDER BY sync_seq ASC LIMIT v_eff_limit) fh
        ) sub_h;

        SELECT GREATEST(v_max_seq, COALESCE(MAX((x ->> 'sync_seq')::bigint), v_max_seq))
        INTO v_max_seq
        FROM jsonb_array_elements(v_hist_json) AS x;
    END IF;

    v_has_more := v_rem_more OR v_occ_more OR v_hist_more;

    -- If paginated (v_has_more = true), take the minimum non-empty category max_seq so no entity stream skips rows!
    IF v_has_more THEN
        SELECT MIN(cat_max) INTO v_max_seq
        FROM (
            SELECT (SELECT MAX((x ->> 'sync_seq')::bigint) FROM jsonb_array_elements(v_rem_json) x) AS cat_max WHERE v_rem_more
            UNION ALL
            SELECT (SELECT MAX((x ->> 'sync_seq')::bigint) FROM jsonb_array_elements(v_occ_json) x) AS cat_max WHERE v_occ_more
            UNION ALL
            SELECT (SELECT MAX((x ->> 'sync_seq')::bigint) FROM jsonb_array_elements(v_hist_json) x) AS cat_max WHERE v_hist_more
        ) ceilings
        WHERE cat_max IS NOT NULL;
    END IF;

    IF p_device_id IS NOT NULL THEN
        INSERT INTO public.device_sync_state (device_id, user_id, last_pulled_seq, last_pulled_at, last_sync_status, updated_at)
        VALUES (p_device_id, v_user_id, v_max_seq, NOW(), 'SYNCED', NOW())
        ON CONFLICT (device_id) DO UPDATE SET
            last_pulled_seq  = GREATEST(public.device_sync_state.last_pulled_seq, EXCLUDED.last_pulled_seq),
            last_pulled_at   = NOW(),
            last_sync_status = 'SYNCED',
            last_error_code  = NULL,
            updated_at       = NOW();

        UPDATE public.devices SET last_seen_at = NOW() WHERE id = p_device_id AND user_id = v_user_id;
    END IF;

    RETURN jsonb_build_object(
        'server_time', NOW(),
        'reset_required', FALSE,
        'next_since_seq', v_max_seq,
        'has_more', v_has_more,
        'changes', jsonb_build_object(
            'profile', v_profile_json,
            'custom_templates', v_tpl_json,
            'reminders', v_rem_json,
            'occurrences', v_occ_json,
            'history', v_hist_json
        )
    );
END;
$$;

-- ============================================================================
-- 60-Day Retention Cleanup Function + Automatic pg_cron Registration
-- ============================================================================
CREATE OR REPLACE FUNCTION public.purge_expired_reminder_data()
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
    v_hist_del INT := 0;
    v_occ_del  INT := 0;
    v_ded_del  INT := 0;
    v_rem_del  INT := 0;
    v_tpl_del  INT := 0;
BEGIN
    DELETE FROM public.notification_history
    WHERE notification_date < (CURRENT_DATE - INTERVAL '60 days');
    GET DIAGNOSTICS v_hist_del = ROW_COUNT;

    DELETE FROM public.reminder_occurrences
    WHERE scheduled_date < (CURRENT_DATE - INTERVAL '60 days');
    GET DIAGNOSTICS v_occ_del = ROW_COUNT;

    DELETE FROM public.occurrence_action_dedup
    WHERE processed_at < (NOW() - INTERVAL '60 days');
    GET DIAGNOSTICS v_ded_del = ROW_COUNT;

    DELETE FROM public.reminders
    WHERE deleted_at IS NOT NULL AND deleted_at < (NOW() - INTERVAL '60 days');
    GET DIAGNOSTICS v_rem_del = ROW_COUNT;

    DELETE FROM public.custom_templates
    WHERE deleted_at IS NOT NULL AND deleted_at < (NOW() - INTERVAL '60 days');
    GET DIAGNOSTICS v_tpl_del = ROW_COUNT;

    DELETE FROM public.device_pairing_sessions
    WHERE expires_at < (NOW() - INTERVAL '1 day');

    RETURN jsonb_build_object(
        'purged_history', v_hist_del,
        'purged_occurrences', v_occ_del,
        'purged_dedup_keys', v_ded_del,
        'purged_tombstone_reminders', v_rem_del,
        'purged_tombstone_templates', v_tpl_del
    );
END;
$$;

-- Gracefully register daily pg_cron job (03:15 Asia/Bangkok = 20:15 UTC) if pg_cron is available
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name = 'pg_cron') THEN
        CREATE EXTENSION IF NOT EXISTS pg_cron;
        PERFORM cron.schedule(
            'daily-60d-reminder-purge',
            '15 20 * * *',
            'SELECT public.purge_expired_reminder_data();'
        );
    END IF;
EXCEPTION
    WHEN OTHERS THEN
        RAISE NOTICE 'pg_cron extension not active in this instance; enable pg_cron in Supabase Dashboard -> Extensions to activate automatic daily schedule.';
END $$;

-- Grant table & RPC permissions to authenticated users (RLS + SECURITY INVOKER enforces row isolation;
-- note `device_pairing_sessions` is intentionally excluded from `authenticated` grants)
GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE
    public.profiles,
    public.devices,
    public.custom_templates,
    public.reminders,
    public.reminder_schedules,
    public.reminder_custom_fields,
    public.reminder_occurrences,
    public.occurrence_action_dedup,
    public.notification_history,
    public.device_sync_state
TO authenticated;

GRANT USAGE, SELECT ON SEQUENCE public.global_sync_seq TO authenticated;
GRANT EXECUTE ON FUNCTION public.compute_occurrence_id(UUID, DATE, TIME) TO authenticated;
GRANT EXECUTE ON FUNCTION public.register_android_device(TEXT, TEXT, TEXT) TO authenticated;
GRANT EXECUTE ON FUNCTION public.unpair_esp32_device() TO authenticated;
GRANT EXECUTE ON FUNCTION public.occurrence_action(UUID, UUID, UUID, UUID, DATE, TIME, TEXT, INT, TIMESTAMPTZ) TO authenticated;
GRANT EXECUTE ON FUNCTION public.sync_push(UUID, JSONB, JSONB, JSONB, JSONB) TO authenticated;
GRANT EXECUTE ON FUNCTION public.sync_pull(BIGINT, UUID, INT, BOOLEAN) TO authenticated;
