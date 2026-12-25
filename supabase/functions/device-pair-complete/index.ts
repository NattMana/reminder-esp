import { createClient } from "https://esm.sh/@supabase/supabase-js@2.47.10";
import { corsHeaders, jsonResponse } from "../_shared/cors.ts";
import { randomTokenHex, sha256Hex, signDeviceJwt } from "../_shared/crypto.ts";

interface PairCompleteBody {
  pairing_token?: string;
  hardware_uid?: string;
  device_name?: string;
  firmware_version?: string;
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }
  if (req.method !== "POST") {
    return jsonResponse({ error: "METHOD_NOT_ALLOWED" }, 405);
  }

  try {
    const body = (await req.json()) as PairCompleteBody;
    const pairingToken = body.pairing_token?.trim() ?? "";
    if (!pairingToken.startsWith("ptk_")) {
      return jsonResponse({ error: "INVALID_PAIRING_TOKEN_FORMAT" }, 400);
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL") ?? "";
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
    const jwtSecret =
      Deno.env.get("DEVICE_JWT_SECRET") ??
      Deno.env.get("JWT_SECRET") ??
      Deno.env.get("SUPABASE_JWT_SECRET") ??
      "";

    if (!supabaseUrl || !serviceRoleKey || !jwtSecret) {
      return jsonResponse({ error: "SERVER_MISCONFIGURED" }, 500);
    }

    const adminClient = createClient(supabaseUrl, serviceRoleKey, {
      auth: { persistSession: false },
    });

    const tokenHash = await sha256Hex(pairingToken);
    const nowIso = new Date().toISOString();

    // 1. Atomically consume valid, unexpired pairing session
    const { data: sessionRow, error: sessionErr } = await adminClient
      .from("device_pairing_sessions")
      .update({ consumed_at: nowIso })
      .eq("token_hash", tokenHash)
      .is("consumed_at", null)
      .gt("expires_at", nowIso)
      .select("id, user_id")
      .maybeSingle();

    if (sessionErr || !sessionRow) {
      return jsonResponse({ error: "PAIRING_TOKEN_EXPIRED_OR_INVALID" }, 401);
    }

    const userId: string = sessionRow.user_id;

    // 2. Enforce "1 account = max 1 paired ESP32": revoke any previous active ESP32
    await adminClient
      .from("devices")
      .update({
        is_active: false,
        revoked_at: nowIso,
        secret_hash: null,
      })
      .eq("user_id", userId)
      .eq("device_type", "ESP32")
      .eq("is_active", true);

    // 3. Mint high-entropy device_secret (stored only as SHA-256 hash in DB)
    const deviceSecret = `dsec_${randomTokenHex(32)}`;
    const secretHash = await sha256Hex(deviceSecret);

    const { data: deviceRow, error: devErr } = await adminClient
      .from("devices")
      .insert({
        user_id: userId,
        device_type: "ESP32",
        device_name: (body.device_name?.trim() || "ESP32-CYD Display").slice(0, 64),
        hardware_uid: body.hardware_uid?.trim() || null,
        secret_hash: secretHash,
        firmware_or_app_ver: body.firmware_version?.trim() || "1.0.0",
        is_active: true,
        paired_at: nowIso,
        last_seen_at: nowIso,
      })
      .select("id")
      .single();

    if (devErr || !deviceRow) {
      return jsonResponse({ error: "DEVICE_REGISTER_FAILED" }, 500);
    }

    await adminClient.from("device_sync_state").upsert({
      device_id: deviceRow.id,
      user_id: userId,
      last_pulled_seq: 0,
      last_sync_status: "SYNCED",
    });

    // 4. Issue 24-hour user-scoped RLS JWT bound to this device_id
    const jwt = await signDeviceJwt({
      userId,
      deviceId: deviceRow.id,
      jwtSecret,
      ttlSeconds: 86400,
    });

    return jsonResponse({
      device_id: deviceRow.id,
      user_id: userId,
      device_secret: deviceSecret,
      access_jwt: jwt.token,
      expires_at: jwt.expiresAt,
      expires_in: jwt.ttlSeconds,
      refresh_after_sec: 82800,
    });
  } catch (_err) {
    return jsonResponse({ error: "INTERNAL_ERROR" }, 500);
  }
});
