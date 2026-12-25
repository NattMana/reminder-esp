import { createClient } from "https://esm.sh/@supabase/supabase-js@2.47.10";
import { corsHeaders, jsonResponse } from "../_shared/cors.ts";
import {
  sha256Hex,
  signDeviceJwt,
  timingSafeEqualStr,
} from "../_shared/crypto.ts";

interface RefreshBody {
  device_id?: string;
  device_secret?: string;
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
    const body = (await req.json()) as RefreshBody;
    const deviceId = body.device_id?.trim() ?? "";
    const deviceSecret = body.device_secret?.trim() ?? "";

    if (!deviceId || !deviceSecret.startsWith("dsec_")) {
      return jsonResponse({ error: "INVALID_CREDENTIALS" }, 400);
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

    const { data: device, error: devErr } = await adminClient
      .from("devices")
      .select("id, user_id, device_type, is_active, secret_hash")
      .eq("id", deviceId)
      .maybeSingle();

    if (
      devErr ||
      !device ||
      device.device_type !== "ESP32" ||
      !device.is_active ||
      !device.secret_hash
    ) {
      return jsonResponse(
        { error: "DEVICE_REVOKED", wipe_local_data: true },
        401,
      );
    }

    const presentedHash = await sha256Hex(deviceSecret);
    if (!timingSafeEqualStr(presentedHash, device.secret_hash)) {
      return jsonResponse(
        { error: "DEVICE_REVOKED", wipe_local_data: true },
        401,
      );
    }

    await adminClient
      .from("devices")
      .update({
        last_seen_at: new Date().toISOString(),
        ...(body.firmware_version
          ? { firmware_or_app_ver: body.firmware_version.slice(0, 32) }
          : {}),
      })
      .eq("id", device.id);

    const jwt = await signDeviceJwt({
      userId: device.user_id,
      deviceId: device.id,
      jwtSecret,
      ttlSeconds: 86400,
    });

    return jsonResponse({
      device_id: device.id,
      access_jwt: jwt.token,
      expires_at: jwt.expiresAt,
      expires_in: jwt.ttlSeconds,
      refresh_after_sec: 82800,
    });
  } catch (_err) {
    return jsonResponse({ error: "INTERNAL_ERROR" }, 500);
  }
});
