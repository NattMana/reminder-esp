\set ON_ERROR_STOP on

-- Seed two independent Google OAuth users (Alice & Bob)
INSERT INTO auth.users (id, email, raw_user_meta_data)
VALUES
    ('11111111-1111-4111-8111-111111111111', 'alice@example.com', '{"full_name":"Alice Somchai"}'::jsonb),
    ('22222222-2222-4222-8222-222222222222', 'bob@example.com',   '{"full_name":"Bob Srisai"}'::jsonb);

-- Seed one active ESP32 for Alice, and test the partial unique index (1 active ESP32 per user)
INSERT INTO public.devices (id, user_id, device_type, device_name, hardware_uid, secret_hash, is_active)
VALUES (
    'eeeeeeee-1111-4111-8111-111111111111',
    '11111111-1111-4111-8111-111111111111',
    'ESP32',
    'Alice Desk CYD #1',
    'AA:BB:CC:DD:EE:01',
    'dummy_hash_1',
    TRUE
);

DO $$
DECLARE
    v_dup_blocked BOOLEAN := FALSE;
BEGIN
    BEGIN
        INSERT INTO public.devices (user_id, device_type, device_name, is_active)
        VALUES ('11111111-1111-4111-8111-111111111111', 'ESP32', 'Second Active ESP32', TRUE);
    EXCEPTION WHEN unique_violation THEN
        v_dup_blocked := TRUE;
    END;

    IF NOT v_dup_blocked THEN
        RAISE EXCEPTION 'TEST FAILED: Expected 2nd active ESP32 per user to be blocked by partial unique index!';
    END IF;
    RAISE NOTICE '[PASS] 1-active-ESP32-per-account database constraint enforced';
END $$;

-- Seed an expired (>60d) record to test 60-day retention later
INSERT INTO public.reminders (id, user_id, template_type, title, client_updated_at)
VALUES ('99999999-1111-4111-8111-111111111111', '11111111-1111-4111-8111-111111111111', 'STANDARD', 'Old Reminder', NOW() - INTERVAL '90 days');

INSERT INTO public.reminder_occurrences (
    id, reminder_id, user_id, scheduled_date, scheduled_time, scheduled_at, effective_trigger_at, state
)
VALUES (
    public.compute_occurrence_id('99999999-1111-4111-8111-111111111111', (CURRENT_DATE - 65), '08:00:00'),
    '99999999-1111-4111-8111-111111111111',
    '11111111-1111-4111-8111-111111111111',
    (CURRENT_DATE - 65),
    '08:00:00',
    NOW() - INTERVAL '65 days',
    NOW() - INTERVAL '65 days',
    'COMPLETED'
);

INSERT INTO public.notification_history (
    user_id, occurrence_id, reminder_id, reminder_title, notification_date, notification_time, final_status
)
VALUES (
    '11111111-1111-4111-8111-111111111111',
    public.compute_occurrence_id('99999999-1111-4111-8111-111111111111', (CURRENT_DATE - 65), '08:00:00'),
    '99999999-1111-4111-8111-111111111111',
    'Old Reminder',
    (CURRENT_DATE - 65),
    '08:00:00',
    'COMPLETED'
);

-- ============================================================================
-- Switch into role `authenticated` as ALICE (Android OAuth JWT)
-- ============================================================================
SET ROLE authenticated;
SELECT set_config(
    'request.jwt.claims',
    '{"sub":"11111111-1111-4111-8111-111111111111","role":"authenticated"}',
    false
);

DO $$
DECLARE
    v_android_id  UUID;
    v_push_res    JSONB;
    v_stale_res   JSONB;
    v_pull_res    JSONB;
    v_act_res     JSONB;
    v_rem_id      UUID := '8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04';
    v_det_occ_08  UUID;
BEGIN
    -- A. Deterministic UUIDv5 verification vector (must match Kotlin & ESP32 C++ byte-for-byte)
    v_det_occ_08 := public.compute_occurrence_id(v_rem_id, DATE '2026-12-25', TIME '08:00:00');
    RAISE NOTICE 'UUIDv5 Test Vector (8e5f2c1a...:2026-12-25:08:00:00) = %', v_det_occ_08;

    -- B. Register 2 Android devices for Alice (1 account = multiple Android devices)
    v_android_id := public.register_android_device('pixel-8-uid', 'Alice Pixel 8', '1.0.0');
    PERFORM public.register_android_device('galaxy-tab-uid', 'Alice Galaxy Tab', '1.0.0');
    RAISE NOTICE '[PASS] Multiple Android devices registered for 1 user';

    -- C. Push Medication Reminder (3 times/day: 08:00, 13:00, 20:00) + Custom Template
    v_push_res := public.sync_push(
        v_android_id,
        '{"language":"th","client_updated_at":"2026-12-24T12:00:00Z"}'::jsonb,
        '[{"id":"77777777-1111-4111-8111-111111111111","name":"ดูแลต้นไม้","icon_key":"plant","field_schema":[{"key":"water_ml","label":"ปริมาณน้ำ (ml)","type":"NUMBER"}],"client_updated_at":"2026-12-24T12:00:00Z"}]'::jsonb,
        jsonb_build_array(jsonb_build_object(
            'id', v_rem_id,
            'template_type', 'MEDICATION',
            'title', 'Metformin 500mg',
            'description', 'หลังอาหาร',
            'status', 'ENABLED',
            'completion_tracking', TRUE,
            'repeat_notif_enabled', TRUE,
            'repeat_interval_min', 5,
            'repeat_max_count', 3,
            'client_updated_at', '2026-12-24T12:10:00Z',
            'schedule', jsonb_build_object(
                'frequency', 'DAILY',
                'times', jsonb_build_array('08:00:00', '13:00:00', '20:00:00'),
                'days_of_week', '[]'::jsonb,
                'interval_days', 1,
                'start_date', CURRENT_DATE::text,
                'timezone', 'Asia/Bangkok'
            ),
            'custom_fields', jsonb_build_array(
                jsonb_build_object('field_key', 'med_type', 'field_label', 'Type', 'field_type', 'TEXT', 'field_value', 'Tablet', 'sort_order', 0),
                jsonb_build_object('field_key', 'dose', 'field_label', 'Dose', 'field_type', 'NUMBER', 'field_value', '500', 'sort_order', 1),
                jsonb_build_object('field_key', 'unit', 'field_label', 'Unit', 'field_type', 'UNIT', 'field_value', 'mg', 'sort_order', 2)
            )
        )),
        '[]'::jsonb
    );

    IF (v_push_res -> 'reminders_results' -> 0 ->> 'outcome') <> 'APPLIED' THEN
        RAISE EXCEPTION 'TEST FAILED: Expected initial reminder sync_push to be APPLIED: %', v_push_res;
    END IF;

    -- D. LWW test: push STALE reminder edit (12:05 < 12:10) -> must be SUPERSEDED_BY_SERVER
    v_stale_res := public.sync_push(
        v_android_id,
        NULL,
        '[]'::jsonb,
        jsonb_build_array(jsonb_build_object(
            'id', v_rem_id,
            'template_type', 'MEDICATION',
            'title', 'STALE TITLE SHOULD NOT OVERWRITE',
            'client_updated_at', '2026-12-24T12:05:00Z'
        )),
        '[]'::jsonb
    );

    IF (v_stale_res -> 'reminders_results' -> 0 ->> 'outcome') <> 'SUPERSEDED_BY_SERVER' THEN
        RAISE EXCEPTION 'TEST FAILED: Expected stale metadata edit to be SUPERSEDED_BY_SERVER: %', v_stale_res;
    END IF;
    RAISE NOTICE '[PASS] LWW metadata conflict resolution preserved newer title';

    -- E. Occurrence Action Test: SNOOZE -> COMPLETE -> attempt stale SNOOZE (must keep COMPLETED!)
    v_act_res := public.occurrence_action(
        'aaaa0001-0000-4000-8000-000000000001'::uuid,
        v_android_id,
        NULL,
        v_rem_id,
        CURRENT_DATE,
        TIME '08:00:00',
        'SNOOZE',
        10,
        NOW()
    );
    IF (v_act_res ->> 'resolution') <> 'APPLIED'
       OR (v_act_res -> 'affected_occurrences' -> 0 ->> 'state') <> 'SNOOZED' THEN
        RAISE EXCEPTION 'TEST FAILED: Expected SNOOZE to apply: %', v_act_res;
    END IF;

    -- Idempotency replay with same key
    v_act_res := public.occurrence_action(
        'aaaa0001-0000-4000-8000-000000000001'::uuid,
        v_android_id,
        NULL,
        v_rem_id,
        CURRENT_DATE,
        TIME '08:00:00',
        'SNOOZE',
        10,
        NOW()
    );
    IF (v_act_res ->> 'deduplicated')::boolean IS NOT TRUE THEN
        RAISE EXCEPTION 'TEST FAILED: Expected duplicate idempotency key to short-circuit: %', v_act_res;
    END IF;
    RAISE NOTICE '[PASS] Idempotency key deduplication verified';

    -- Mark 08:00 COMPLETED
    v_act_res := public.occurrence_action(
        'aaaa0002-0000-4000-8000-000000000002'::uuid,
        v_android_id,
        NULL,
        v_rem_id,
        CURRENT_DATE,
        TIME '08:00:00',
        'COMPLETE',
        10,
        NOW()
    );
    IF (v_act_res -> 'affected_occurrences' -> 0 ->> 'state') <> 'COMPLETED' THEN
        RAISE EXCEPTION 'TEST FAILED: Expected COMPLETE to transition to COMPLETED: %', v_act_res;
    END IF;

    -- Offline stale device attempts to revert 08:00 back to SNOOZE or DISMISS -> MUST NOT REVERT!
    v_act_res := public.occurrence_action(
        'aaaa0003-0000-4000-8000-000000000003'::uuid,
        'eeeeeeee-1111-4111-8111-111111111111'::uuid,
        NULL,
        v_rem_id,
        CURRENT_DATE,
        TIME '08:00:00',
        'SNOOZE',
        10,
        NOW()
    );
    IF (v_act_res ->> 'resolution') <> 'KEPT_TERMINAL'
       OR (v_act_res -> 'affected_occurrences' -> 0 ->> 'state') <> 'COMPLETED' THEN
        RAISE EXCEPTION 'TEST FAILED: Terminal state COMPLETED reverted on stale SNOOZE! %', v_act_res;
    END IF;
    RAISE NOTICE '[PASS] Terminal state COMPLETED immune to stale SNOOZE/DISMISS reversion';

    -- F. Dismiss for Today on 13:00 -> must mark BOTH 13:00 AND remaining 20:00 as DISMISSED_TODAY!
    v_act_res := public.occurrence_action(
        'aaaa0004-0000-4000-8000-000000000004'::uuid,
        v_android_id,
        NULL,
        v_rem_id,
        CURRENT_DATE,
        TIME '13:00:00',
        'DISMISS_FOR_TODAY',
        10,
        NOW()
    );
    IF jsonb_array_length(v_act_res -> 'affected_occurrences') <> 2 THEN
        RAISE EXCEPTION 'TEST FAILED: Expected DISMISS_FOR_TODAY at 13:00 to affect 13:00 + 20:00 (2 items): %', v_act_res;
    END IF;
    RAISE NOTICE '[PASS] DISMISS_FOR_TODAY expanded across remaining daily occurrences (13:00 & 20:00)';
END $$;

-- ============================================================================
-- Switch to BOB -> verify strict RLS Zero Cross-Account Leakage
-- ============================================================================
SELECT set_config(
    'request.jwt.claims',
    '{"sub":"22222222-2222-4222-8222-222222222222","role":"authenticated"}',
    false
);

DO $$
DECLARE
    v_bob_pull JSONB;
    v_leak_cnt INT;
BEGIN
    SELECT COUNT(*) INTO v_leak_cnt FROM public.reminders;
    IF v_leak_cnt <> 0 THEN
        RAISE EXCEPTION 'TEST FAILED: RLS leak! Bob saw % reminders belonging to Alice!', v_leak_cnt;
    END IF;

    v_bob_pull := public.sync_pull(0, NULL, 50, TRUE);
    IF jsonb_array_length(v_bob_pull -> 'changes' -> 'reminders') <> 0 THEN
        RAISE EXCEPTION 'TEST FAILED: RLS leak in sync_pull!';
    END IF;
    RAISE NOTICE '[PASS] Strict RLS cross-account isolation verified (Bob sees 0 of Alice rows)';
END $$;

-- ============================================================================
-- Switch to ALICE's Paired ESP32 Device JWT -> verify sync works while active,
-- then unpair ESP32 and verify instant RLS revocation even before JWT expiry!
-- ============================================================================
SELECT set_config(
    'request.jwt.claims',
    '{"sub":"11111111-1111-4111-8111-111111111111","role":"authenticated","app_metadata":{"device_id":"eeeeeeee-1111-4111-8111-111111111111"}}',
    false
);

DO $$
DECLARE
    v_esp_pull JSONB;
BEGIN
    v_esp_pull := public.sync_pull(0, 'eeeeeeee-1111-4111-8111-111111111111'::uuid, 25, TRUE);
    IF jsonb_array_length(v_esp_pull -> 'changes' -> 'reminders') < 1 THEN
        RAISE EXCEPTION 'TEST FAILED: Active paired ESP32 could not sync_pull Alice reminders!';
    END IF;
    RAISE NOTICE '[PASS] Active ESP32 device-scoped JWT pulled delta feed successfully';
END $$;

-- Alice unpairs her ESP32 from Android
SELECT set_config(
    'request.jwt.claims',
    '{"sub":"11111111-1111-4111-8111-111111111111","role":"authenticated"}',
    false
);
SELECT public.unpair_esp32_device();

-- Revoked ESP32 tries to call sync_pull with its not-yet-expired 24h JWT -> MUST FAIL!
SELECT set_config(
    'request.jwt.claims',
    '{"sub":"11111111-1111-4111-8111-111111111111","role":"authenticated","app_metadata":{"device_id":"eeeeeeee-1111-4111-8111-111111111111"}}',
    false
);

DO $$
DECLARE
    v_blocked BOOLEAN := FALSE;
BEGIN
    BEGIN
        PERFORM public.sync_pull(0, 'eeeeeeee-1111-4111-8111-111111111111'::uuid, 25, TRUE);
    EXCEPTION WHEN insufficient_privilege THEN
        v_blocked := TRUE;
    END;

    IF NOT v_blocked THEN
        RAISE EXCEPTION 'TEST FAILED: Revoked ESP32 JWT was NOT blocked by RLS!';
    END IF;
    RAISE NOTICE '[PASS] Revoked ESP32 JWT immediately blocked by RLS is_authorized_caller()';
END $$;

-- ============================================================================
-- Reset to superuser to run 60-day retention purge & assert >60d rows purged
-- while today's history remains intact
-- ============================================================================
RESET ROLE;

DO $$
DECLARE
    v_purge_res JSONB;
    v_rem_hist  INT;
BEGIN
    v_purge_res := public.purge_expired_reminder_data();
    IF (v_purge_res ->> 'purged_history')::int <> 1
       OR (v_purge_res ->> 'purged_occurrences')::int <> 1 THEN
        RAISE EXCEPTION 'TEST FAILED: Expected 60-day purge to remove 1 old history & 1 old occurrence: %', v_purge_res;
    END IF;

    SELECT COUNT(*) INTO v_rem_hist FROM public.notification_history;
    IF v_rem_hist <> 3 THEN
        RAISE EXCEPTION 'TEST FAILED: Expected 3 current-day history rows (08:00 COMPLETED, 13:00 & 20:00 DISMISSED_TODAY) to survive purge, got %', v_rem_hist;
    END IF;
    RAISE NOTICE '[PASS] 60-day retention purge verified: %', v_purge_res;
END $$;
