import { createClient } from "https://esm.sh/@supabase/supabase-js@2.47.10";
import { corsHeaders, jsonResponse } from "../_shared/cors.ts";
import { randomTokenHex, sha256Hex } from "../_shared/crypto.ts";

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") {
    return new Response("ok", { headers: corsHeaders });
  }
  if (req.method !== "POST") {
    return jsonResponse({ error: "METHOD_NOT_ALLOWED" }, 405);
  }

  try {
    const authHeader = req.headers.get("Authorization");
    if (!authHeader?.startsWith("Bearer ")) {
      return jsonResponse({ error: "MISSING_BEARER_TOKEN" }, 401);
    }

    const supabaseUrl = Deno.env.get("SUPABASE_URL") ?? "";
    const anonKey = Deno.env.get("SUPABASE_ANON_KEY") ?? "";
    const serviceRoleKey = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";

    if (!supabaseUrl || !anonKey || !serviceRoleKey) {
      return jsonResponse({ error: "SERVER_MISCONFIGURED" }, 500);
    }

    // 1. Authenticate caller via standard Google OAuth User JWT
    const userClient = createClient(supabaseUrl, anonKey, {
      global: { headers: { Authorization: authHeader } },
      auth: { persistSession: false },
    });

    const { data: userData, error: userErr } = await userClient.auth.getUser();
    if (userErr || !userData?.user) {
      return jsonResponse({ error: "INVALID_USER_SESSION" }, 401);
    }

    // Prevent an ESP32 device JWT from initiating new device pairings
    if (userData.user.app_metadata?.device_id) {
      return jsonResponse({ error: "DEVICE_TOKEN_CANNOT_PAIR" }, 403);
    }

    const userId = userData.user.id;

    // 2. Mint 10-minute single-use pairing token; persist only SHA-256 hash
    const pairingToken = `ptk_${randomTokenHex(24)}`;
    const tokenHash = await sha256Hex(pairingToken);
    const expiresInSeconds = 600;
    const expiresAtIso = new Date(Date.now() + expiresInSeconds * 1000).toISOString();

    const adminClient = createClient(supabaseUrl, serviceRoleKey, {
      auth: { persistSession: false },
    });

    // Invalidate any lingering unconsumed pairing tokens for this user first
    await adminClient
      .from("device_pairing_sessions")
      .update({ consumed_at: new Date().toISOString() })
      .eq("user_id", userId)
      .is("consumed_at", null);

    const { error: insertErr } = await adminClient
      .from("device_pairing_sessions")
      .insert({
        user_id: userId,
        token_hash: tokenHash,
        expires_at: expiresAtIso,
      });

    if (insertErr) {
      return jsonResponse({ error: "PAIRING_SESSION_CREATE_FAILED" }, 500);
    }

    return jsonResponse({
      pairing_token: pairingToken,
      expires_at: expiresAtIso,
      expires_in: expiresInSeconds,
    });
  } catch (_err) {
    return jsonResponse({ error: "INTERNAL_ERROR" }, 500);
  }
});
