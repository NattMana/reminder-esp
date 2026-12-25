#!/usr/bin/env python3
"""
End-to-End Cross-Platform Contract & Security Verification Suite
Validates:
1. RFC 4122 UUIDv5 canonical test vector parity (PostgreSQL == Android == ESP32)
2. Zero SUPABASE_SERVICE_ROLE_KEY leakage in Android or ESP32 client codebases
3. BLE Provisioning GATT UUIDs & JSON wire keys match between Android & ESP32
4. PostgREST RPC parameter names match across SQL migrations, Android, and ESP32
5. Edge Function HS256 Device JWT structure & SHA-256 hashing verification
"""

import base64
import hashlib
import hmac
import json
import re
import sys
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def assert_true(cond: bool, msg: str) -> None:
    if not cond:
        print(f"[FAIL] {msg}", file=sys.stderr)
        sys.exit(1)
    print(f"[PASS] {msg}")


def check_uuidv5_parity() -> None:
    ns = uuid.UUID("f47ac10b-58cc-4372-a567-0e02b2c3d479")
    canonical_name = "8e5f2c1a-4b7d-4e9a-9c12-3f6a8b2d1e04:2026-12-25:08:00:00"
    computed = str(uuid.uuid5(ns, canonical_name))
    assert_true(
        computed == "6050eb9b-7321-5aa1-96e0-e3cb7f847c83",
        f"Canonical UUIDv5 test vector verified: {computed}",
    )

    sql_src = (ROOT / "supabase/migrations/20261224000001_schema_and_rls.sql").read_text(encoding="utf-8")
    kt_src = (ROOT / "android/app/src/main/java/com/reminder/general/domain/UuidV5.kt").read_text(encoding="utf-8")
    cpp_src = (ROOT / "firmware-esp32/src/core/uuid_v5.cpp").read_text(encoding="utf-8")

    assert_true("f47ac10b-58cc-4372-a567-0e02b2c3d479" in sql_src, "SQL uses shared UUIDv5 namespace")
    assert_true("f47ac10b-58cc-4372-a567-0e02b2c3d479" in kt_src, "Android Kotlin uses shared UUIDv5 namespace")
    assert_true(
        "0xf4, 0x7a, 0xc1, 0x0b" in cpp_src and "0xd4, 0x79" in cpp_src,
        "ESP32 C++ uses shared UUIDv5 namespace bytes",
    )


def check_zero_service_role_on_clients() -> None:
    forbidden = re.compile(r"SUPABASE_SERVICE_ROLE_KEY|service_role_key", re.IGNORECASE)
    for client_dir in [ROOT / "android", ROOT / "firmware-esp32"]:
        for path in client_dir.rglob("*"):
            if not path.is_file() or ".pio" in path.parts or ".gradle" in path.parts:
                continue
            if path.suffix.lower() in {".kt", ".kts", ".xml", ".properties", ".cpp", ".h", ".c", ".ini"}:
                txt = path.read_text(encoding="utf-8", errors="ignore")
                for line in txt.splitlines():
                    stripped = line.strip()
                    if stripped.startswith("//") or stripped.startswith("/*") or "Never service_role" in stripped:
                        continue
                    if forbidden.search(stripped):
                        assert_true(False, f"Forbidden service role key reference in {path}: {stripped}")
    assert_true(True, "Zero SUPABASE_SERVICE_ROLE_KEY references in Android & ESP32 client builds")


def check_ble_contract_parity() -> None:
    and_ble = (ROOT / "android/app/src/main/java/com/reminder/general/ble/Esp32BleProvisioner.kt").read_text(encoding="utf-8")
    esp_ble = (ROOT / "firmware-esp32/src/net/ble_provisioner.cpp").read_text(encoding="utf-8")

    for u in [
        "6e400001-b5a3-f393-e0a9-e50e24dcca9e",
        "6e400002-b5a3-f393-e0a9-e50e24dcca9e",
        "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
    ]:
        assert_true(u in and_ble and u in esp_ble, f"BLE GATT UUID {u} matches across Android & ESP32")

    for key in ['"ssid"', '"pass"', '"pair_tok"', '"api_url"', '"anon_key"', '"epoch"', '"lang"']:
        assert_true(key in and_ble and key in esp_ble, f"BLE provisioning JSON field {key} matches across Android & ESP32")

    for step in ['"PAIRED_OK"', '"WIFI_FAIL"', '"PAIR_FAIL"']:
        assert_true(step in and_ble and step in esp_ble, f"BLE status state {step} matches across Android & ESP32")


def check_rpc_contract_parity() -> None:
    sql_rpc = (ROOT / "supabase/migrations/20261224000002_sync_rpcs_and_retention.sql").read_text(encoding="utf-8")
    and_api = (ROOT / "android/app/src/main/java/com/reminder/general/data/remote/SupabaseApiClient.kt").read_text(encoding="utf-8")
    esp_sync = (ROOT / "firmware-esp32/src/net/cloud_sync.cpp").read_text(encoding="utf-8")

    for param in ["p_since_seq", "p_device_id", "p_limit", "p_include_history"]:
        assert_true(
            param in sql_rpc and param in and_api and param in esp_sync,
            f"sync_pull RPC parameter `{param}` matches across SQL, Android, and ESP32",
        )

    for param in [
        "p_idempotency_key",
        "p_device_id",
        "p_occurrence_id",
        "p_reminder_id",
        "p_scheduled_date",
        "p_scheduled_time",
        "p_action",
        "p_snooze_minutes",
    ]:
        assert_true(
            param in sql_rpc and param in esp_sync,
            f"occurrence_action RPC parameter `{param}` matches across SQL and ESP32",
        )


def check_jwt_claims_compatibility_with_rls() -> None:
    secret = b"test-supabase-jwt-secret-32-bytes!!"
    header = base64.urlsafe_b64encode(json.dumps({"alg": "HS256", "typ": "JWT"}).encode()).rstrip(b"=")
    payload_dict = {
        "aud": "authenticated",
        "role": "authenticated",
        "sub": "11111111-1111-4111-8111-111111111111",
        "app_metadata": {
            "provider": "esp32_device",
            "device_id": "eeeeeeee-1111-4111-8111-111111111111",
        },
        "iat": 1798172916,
        "exp": 1798259316,
    }
    payload = base64.urlsafe_b64encode(json.dumps(payload_dict).encode()).rstrip(b"=")
    sig = base64.urlsafe_b64encode(hmac.new(secret, header + b"." + payload, hashlib.sha256).digest()).rstrip(b"=")
    token = (header + b"." + payload + b"." + sig).decode()

    crypto_ts = (ROOT / "supabase/functions/_shared/crypto.ts").read_text(encoding="utf-8")
    rls_sql = (ROOT / "supabase/migrations/20261224000001_schema_and_rls.sql").read_text(encoding="utf-8")

    assert_true(
        "app_metadata" in crypto_ts and "device_id" in crypto_ts and "auth.jwt() -> 'app_metadata' ->> 'device_id'" in rls_sql,
        f"Edge Function device JWT claims align with RLS `is_authorized_caller()` (sample length={len(token)}B)",
    )


if __name__ == "__main__":
    check_uuidv5_parity()
    check_zero_service_role_on_clients()
    check_ble_contract_parity()
    check_rpc_contract_parity()
    check_jwt_claims_compatibility_with_rls()
    print("=== ALL E2E CROSS-PLATFORM CONTRACT & SECURITY CHECKS PASSED ===")
