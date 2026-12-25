package com.reminder.general.data.remote

import android.net.Uri
import android.os.Build
import com.reminder.general.data.prefs.AppPreferences
import com.reminder.general.data.prefs.AuthSessionState
import com.reminder.general.domain.AppLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

@Serializable
data class SupabaseAuthResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String = "",
    @SerialName("expires_in") val expiresIn: Long = 3600,
    @SerialName("expires_at") val expiresAt: Long? = null,
    val user: SupabaseUserDto? = null
)

@Serializable
data class SupabaseUserDto(
    val id: String,
    val email: String? = null
)

@Serializable
data class PairInitResponseDto(
    @SerialName("pairing_token") val pairingToken: String,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("expires_in") val expiresIn: Int
)

class SupabaseApiClient(
    private val prefs: AppPreferences
) {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    /**
     * Converts a plain username (e.g. "somchai") into a deterministic internal email
     * (`somchai@grs.local`) for Supabase Auth without requiring a real email inbox.
     * Note: Requires "Confirm email" to be OFF in Supabase Dashboard -> Authentication -> Email.
     */
    private fun usernameToInternalEmail(rawUsername: String): String {
        val trimmed = rawUsername.trim().lowercase()
        if (trimmed.contains("@")) return trimmed
        return "$trimmed@$USERNAME_EMAIL_DOMAIN"
    }

    private fun validateUsernameAndPassword(
        rawUsername: String,
        password: String,
        lang: AppLanguage
    ): String? {
        val isTh = (lang == AppLanguage.TH)
        val u = rawUsername.trim()
        if (u.length < 3) {
            return if (isTh) "Username ต้องมีอย่างน้อย 3 ตัวอักษร"
            else "Username must be at least 3 characters."
        }
        if (!u.contains("@") && !Regex("^[a-zA-Z0-9._-]+$").matches(u)) {
            return if (isTh) "Username ใช้ได้เฉพาะตัวอักษรอังกฤษ ตัวเลข จุด (.) ขีด (_) หรือขีดกลาง (-)"
            else "Username may only contain letters, numbers, '.', '_', or '-'."
        }
        if (password.length < 6) {
            return if (isTh) "Password ต้องมีอย่างน้อย 6 ตัวอักษร"
            else "Password must be at least 6 characters."
        }
        return null
    }

    suspend fun signUpWithUsername(
        rawUsername: String,
        password: String,
        lang: AppLanguage
    ): Result<AuthSessionState> = withContext(Dispatchers.IO) {
        val isTh = (lang == AppLanguage.TH)
        if (!prefs.isSupabaseConfigured()) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (isTh) "กรุณาตั้งค่า SUPABASE_URL และ SUPABASE_ANON_KEY ก่อน"
                    else "Please configure SUPABASE_URL and SUPABASE_ANON_KEY first."
                )
            )
        }
        validateUsernameAndPassword(rawUsername, password, lang)?.let {
            return@withContext Result.failure(IllegalArgumentException(it))
        }

        val email = usernameToInternalEmail(rawUsername)
        val cleanDisplay = rawUsername.trim().substringBefore("@")
        runCatching {
            val payload = buildJsonObject {
                put("email", email)
                put("password", password)
                put("data", buildJsonObject {
                    put("full_name", cleanDisplay)
                    put("username", cleanDisplay.lowercase())
                })
            }
            val reqBuilder = Request.Builder()
                .url("${prefs.supabaseUrl}/auth/v1/signup")
                .addHeader("apikey", prefs.supabaseAnonKey)
                .post(payload.toString().toRequestBody(jsonMediaType))
            if (prefs.supabaseAnonKey.startsWith("eyJ")) {
                reqBuilder.addHeader("Authorization", "Bearer ${prefs.supabaseAnonKey}")
            }

            http.newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val lower = bodyStr.lowercase()
                    val msg = when {
                        "already registered" in lower || "user_already_exists" in lower ->
                            if (isTh) "Username '$cleanDisplay' มีผู้ใช้แล้ว กรุณากด 'เข้าสู่ระบบ' แทน"
                            else "Username '$cleanDisplay' is already taken. Try signing in."
                        else ->
                            if (isTh) "สมัครสมาชิกไม่สำเร็จ (${resp.code}): $bodyStr"
                            else "Sign up failed (${resp.code}): $bodyStr"
                    }
                    error(msg)
                }

                // If Supabase "Confirm email" is still ON, signup returns user object without access_token
                val root = runCatching { json.parseToJsonElement(bodyStr).jsonObject }.getOrNull()
                if (root == null || root["access_token"] == null) {
                    error(
                        if (isTh) "กรุณาปิด 'Confirm email' ในหน้า Supabase Dashboard → Authentication → Providers → Email แล้วลองใหม่"
                        else "Please disable 'Confirm email' in Supabase Dashboard → Authentication → Providers → Email and try again."
                    )
                }

                val dto = json.decodeFromString<SupabaseAuthResponse>(bodyStr)
                val resolvedUser = dto.user ?: fetchCurrentUser(dto.accessToken)
                val nowSec = System.currentTimeMillis() / 1000L
                val session = AuthSessionState(
                    userId = resolvedUser.id,
                    email = cleanDisplay,
                    accessToken = dto.accessToken,
                    refreshToken = dto.refreshToken,
                    expiresAtEpochSec = dto.expiresAt ?: (nowSec + dto.expiresIn)
                )
                prefs.saveSession(session)

                val deviceId = runCatching { registerAndroidDevice(session.accessToken!!) }.getOrNull()
                if (!deviceId.isNullOrBlank()) {
                    session.copy(registeredDeviceId = deviceId).also { prefs.saveSession(it) }
                } else {
                    session
                }
            }
        }
    }

    suspend fun signInWithUsername(
        rawUsername: String,
        password: String,
        lang: AppLanguage
    ): Result<AuthSessionState> = withContext(Dispatchers.IO) {
        val isTh = (lang == AppLanguage.TH)
        if (!prefs.isSupabaseConfigured()) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (isTh) "กรุณาตั้งค่า SUPABASE_URL และ SUPABASE_ANON_KEY ก่อน"
                    else "Please configure SUPABASE_URL and SUPABASE_ANON_KEY first."
                )
            )
        }
        validateUsernameAndPassword(rawUsername, password, lang)?.let {
            return@withContext Result.failure(IllegalArgumentException(it))
        }

        val email = usernameToInternalEmail(rawUsername)
        val cleanDisplay = rawUsername.trim().substringBefore("@")
        runCatching {
            val payload = buildJsonObject {
                put("email", email)
                put("password", password)
            }
            val reqBuilder = Request.Builder()
                .url("${prefs.supabaseUrl}/auth/v1/token?grant_type=password")
                .addHeader("apikey", prefs.supabaseAnonKey)
                .post(payload.toString().toRequestBody(jsonMediaType))
            if (prefs.supabaseAnonKey.startsWith("eyJ")) {
                reqBuilder.addHeader("Authorization", "Bearer ${prefs.supabaseAnonKey}")
            }

            http.newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val lower = bodyStr.lowercase()
                    val msg = when {
                        "email not confirmed" in lower ->
                            if (isTh) "กรุณาปิด 'Confirm email' ใน Supabase Dashboard → Authentication → Providers → Email"
                            else "Please disable 'Confirm email' in Supabase Dashboard → Authentication → Providers → Email."
                        "invalid login credentials" in lower || "invalid_credentials" in lower ->
                            if (isTh) "Username หรือ Password ไม่ถูกต้อง (ถ้ายังไม่เคยสมัคร ให้กด 'สมัครสมาชิก')"
                            else "Invalid username or password (tap 'Sign Up' if you haven't created an account)."
                        else ->
                            if (isTh) "เข้าสู่ระบบไม่สำเร็จ (${resp.code}): $bodyStr"
                            else "Sign in failed (${resp.code}): $bodyStr"
                    }
                    error(msg)
                }

                val dto = json.decodeFromString<SupabaseAuthResponse>(bodyStr)
                val resolvedUser = dto.user ?: fetchCurrentUser(dto.accessToken)
                val nowSec = System.currentTimeMillis() / 1000L
                val session = AuthSessionState(
                    userId = resolvedUser.id,
                    email = cleanDisplay,
                    accessToken = dto.accessToken,
                    refreshToken = dto.refreshToken,
                    expiresAtEpochSec = dto.expiresAt ?: (nowSec + dto.expiresIn)
                )
                prefs.saveSession(session)

                val deviceId = runCatching { registerAndroidDevice(session.accessToken!!) }.getOrNull()
                if (!deviceId.isNullOrBlank()) {
                    session.copy(registeredDeviceId = deviceId).also { prefs.saveSession(it) }
                } else {
                    session
                }
            }
        }
    }

    /**
     * Verifies that SUPABASE_URL is reachable, SUPABASE_ANON_KEY is valid, and Google Provider
     * is enabled BEFORE opening Chrome Custom Tabs (preventing browser NXDOMAIN dead-ends).
     */
    suspend fun preflightAndBuildGoogleOAuthUri(lang: AppLanguage): Result<Uri> = withContext(Dispatchers.IO) {
        val isTh = (lang == AppLanguage.TH)
        val baseUrl = prefs.supabaseUrl
        val anonKey = prefs.supabaseAnonKey

        if (!AppPreferences.isValidSupabaseEndpoint(baseUrl, anonKey)) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (isTh) "กรุณาตั้งค่า SUPABASE_URL และ SUPABASE_ANON_KEY ก่อนเข้าสู่ระบบด้วย Google"
                    else "Please configure SUPABASE_URL and SUPABASE_ANON_KEY before signing in with Google."
                )
            )
        }

        try {
            val reqBuilder = Request.Builder()
                .url("$baseUrl/auth/v1/settings")
                .addHeader("apikey", anonKey)
                .get()
            if (anonKey.startsWith("eyJ")) {
                reqBuilder.addHeader("Authorization", "Bearer $anonKey")
            }

            http.newCall(reqBuilder.build()).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            if (isTh) "SUPABASE_ANON_KEY ไม่ถูกต้อง (${resp.code}) กรุณาตรวจสอบค่า Public Anon Key"
                            else "Invalid SUPABASE_ANON_KEY (HTTP ${resp.code}). Please check your Public Anon Key."
                        )
                    )
                }
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            if (isTh) "เชื่อมต่อ Supabase Auth ไม่สำเร็จ (HTTP ${resp.code})"
                            else "Supabase Auth endpoint returned HTTP ${resp.code}."
                        )
                    )
                }

                val settingsJson = runCatching { json.parseToJsonElement(bodyStr).jsonObject }.getOrNull()
                val googleEnabled = settingsJson
                    ?.get("external")
                    ?.let { runCatching { it.jsonObject["google"]?.jsonPrimitive?.booleanOrNull }.getOrNull() }

                if (googleEnabled == false) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            if (isTh) "โปรเจกต์ Supabase นี้ยังไม่ได้เปิดใช้ Google Provider (เปิดได้ที่ Supabase Dashboard → Authentication → Providers → Google)"
                            else "Google Provider is disabled on this Supabase project (enable it in Supabase Dashboard → Authentication → Providers → Google)."
                        )
                    )
                }
            }
        } catch (_: UnknownHostException) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (isTh) "ไม่พบโดเมน $baseUrl กรุณาตรวจสอบว่าพิมพ์ SUPABASE_URL ถูกต้องและเชื่อมต่ออินเทอร์เน็ตแล้ว"
                    else "Cannot resolve $baseUrl. Please check your SUPABASE_URL and internet connection."
                )
            )
        } catch (e: Exception) {
            return@withContext Result.failure(
                IllegalStateException(
                    if (isTh) "เชื่อมต่อ Supabase ไม่ได้: ${e.message ?: "Network error"}"
                    else "Could not connect to Supabase: ${e.message ?: "Network error"}"
                )
            )
        }

        Result.success(buildGoogleOAuthAuthorizeUri())
    }

    /**
     * Builds the Supabase Google OAuth PKCE authorization URL (`com.reminder.general://auth-callback`).
     */
    fun buildGoogleOAuthAuthorizeUri(): Uri {
        val verifierBytes = ByteArray(48).also { SecureRandom().nextBytes(it) }
        val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(verifierBytes)
        prefs.pkceCodeVerifier = verifier

        val challengeBytes = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)

        return Uri.parse("${prefs.supabaseUrl}/auth/v1/authorize")
            .buildUpon()
            .appendQueryParameter("provider", "google")
            .appendQueryParameter("redirect_to", REDIRECT_URI)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
    }

    /**
     * Handles `com.reminder.general://auth-callback?code=...` (PKCE) or `#access_token=...` redirect.
     */
    suspend fun completeOAuthCallback(uri: Uri): Result<AuthSessionState> = withContext(Dispatchers.IO) {
        runCatching {
            val fragmentParams = parseQueryOrFragment(uri.fragment)

            // 1. Check explicit OAuth error returned by Supabase / Google
            val oauthErr = uri.getQueryParameter("error_description")
                ?: fragmentParams["error_description"]
                ?: uri.getQueryParameter("error")
                ?: fragmentParams["error"]
            if (!oauthErr.isNullOrBlank()) {
                error(oauthErr.replace('+', ' '))
            }

            val authCode = uri.getQueryParameter("code") ?: fragmentParams["code"]
            val session = if (!authCode.isNullOrBlank()) {
                val verifier = prefs.pkceCodeVerifier
                    ?: error("Missing PKCE code_verifier — please tap Sign in with Google again")
                val payload = buildJsonObject {
                    put("auth_code", authCode)
                    put("code_verifier", verifier)
                }
                val reqBuilder = Request.Builder()
                    .url("${prefs.supabaseUrl}/auth/v1/token?grant_type=pkce")
                    .addHeader("apikey", prefs.supabaseAnonKey)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                if (prefs.supabaseAnonKey.startsWith("eyJ")) {
                    reqBuilder.addHeader("Authorization", "Bearer ${prefs.supabaseAnonKey}")
                }

                http.newCall(reqBuilder.build()).execute().use { resp ->
                    val bodyStr = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        error("OAuth token exchange failed (${resp.code}): $bodyStr")
                    }
                    val dto = json.decodeFromString<SupabaseAuthResponse>(bodyStr)
                    val resolvedUser = dto.user ?: fetchCurrentUser(dto.accessToken)
                    val nowSec = System.currentTimeMillis() / 1000L
                    AuthSessionState(
                        userId = resolvedUser.id,
                        email = resolvedUser.email,
                        accessToken = dto.accessToken,
                        refreshToken = dto.refreshToken,
                        expiresAtEpochSec = dto.expiresAt ?: (nowSec + dto.expiresIn)
                    )
                }
            } else {
                // Implicit fragment fallback (#access_token=...)
                val access = fragmentParams["access_token"]
                    ?: error("No authorization code or access_token in OAuth callback")
                val refresh = fragmentParams["refresh_token"].orEmpty()
                val expIn = fragmentParams["expires_in"]?.toLongOrNull() ?: 3600L
                val user = fetchCurrentUser(access)
                AuthSessionState(
                    userId = user.id,
                    email = user.email,
                    accessToken = access,
                    refreshToken = refresh,
                    expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + expIn
                )
            }

            prefs.pkceCodeVerifier = null
            prefs.saveSession(session)

            // Register this Android device non-fatally (if migrations aren't applied yet, login still succeeds
            // and SyncManager retries device registration lazily on subsequent syncs).
            val deviceId = runCatching { registerAndroidDevice(session.accessToken!!) }.getOrNull()
            val finalSession = if (!deviceId.isNullOrBlank()) {
                session.copy(registeredDeviceId = deviceId).also { prefs.saveSession(it) }
            } else {
                session
            }
            finalSession
        }
    }

    suspend fun ensureFreshAccessToken(): String = withContext(Dispatchers.IO) {
        val current = prefs.authSession.value
        if (!current.isSignedIn) error("NOT_SIGNED_IN")
        val nowSec = System.currentTimeMillis() / 1000L
        if (current.expiresAtEpochSec > nowSec + 60L) {
            return@withContext current.accessToken!!
        }

        val refreshTok = current.refreshToken?.takeIf { it.isNotBlank() } ?: error("MISSING_REFRESH_TOKEN")
        val payload = buildJsonObject {
            put("refresh_token", refreshTok)
        }
        val reqBuilder = Request.Builder()
            .url("${prefs.supabaseUrl}/auth/v1/token?grant_type=refresh_token")
            .addHeader("apikey", prefs.supabaseAnonKey)
            .post(payload.toString().toRequestBody(jsonMediaType))
        if (prefs.supabaseAnonKey.startsWith("eyJ")) {
            reqBuilder.addHeader("Authorization", "Bearer ${prefs.supabaseAnonKey}")
        }

        http.newCall(reqBuilder.build()).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Token refresh failed (${resp.code})")
            }
            val dto = json.decodeFromString<SupabaseAuthResponse>(bodyStr)
            val updated = current.copy(
                userId = dto.user?.id ?: current.userId,
                email = dto.user?.email ?: current.email,
                accessToken = dto.accessToken,
                refreshToken = dto.refreshToken.ifBlank { refreshTok },
                expiresAtEpochSec = dto.expiresAt ?: (nowSec + dto.expiresIn)
            )
            prefs.saveSession(updated)
            updated.accessToken!!
        }
    }

    private fun fetchCurrentUser(accessToken: String): SupabaseUserDto {
        val req = Request.Builder()
            .url("${prefs.supabaseUrl}/auth/v1/user")
            .addHeader("apikey", prefs.supabaseAnonKey)
            .addHeader("Authorization", "Bearer $accessToken")
            .get()
            .build()

        return http.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Failed fetching user (${resp.code})")
            json.decodeFromString<SupabaseUserDto>(bodyStr)
        }
    }

    suspend fun registerAndroidDevice(accessTokenOverride: String? = null): String = withContext(Dispatchers.IO) {
        val token = accessTokenOverride ?: ensureFreshAccessToken()
        val payload = buildJsonObject {
            put("p_hardware_uid", prefs.hardwareUid)
            put("p_device_name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            put("p_app_version", "1.0.0")
        }
        val res = callPostgrestRpcRaw("register_android_device", payload, token)
        res.trim().removeSurrounding("\"")
    }

    suspend fun syncPush(
        deviceId: String?,
        profilePatch: JsonObject?,
        customTemplates: JsonArray,
        reminders: JsonArray,
        occurrenceActions: JsonArray
    ): JsonObject = withContext(Dispatchers.IO) {
        val token = ensureFreshAccessToken()
        val payload = buildJsonObject {
            if (!deviceId.isNullOrBlank()) put("p_device_id", deviceId)
            if (profilePatch != null) put("p_profile_patch", profilePatch)
            put("p_custom_templates", customTemplates)
            put("p_reminders", reminders)
            put("p_occurrence_actions", occurrenceActions)
        }
        val raw = callPostgrestRpcRaw("sync_push", payload, token)
        json.parseToJsonElement(raw) as JsonObject
    }

    suspend fun syncPull(
        sinceSeq: Long,
        deviceId: String?,
        limit: Int = 100
    ): JsonObject = withContext(Dispatchers.IO) {
        val token = ensureFreshAccessToken()
        val payload = buildJsonObject {
            put("p_since_seq", sinceSeq)
            if (!deviceId.isNullOrBlank()) put("p_device_id", deviceId)
            put("p_limit", limit)
            put("p_include_history", true)
        }
        val raw = callPostgrestRpcRaw("sync_pull", payload, token)
        json.parseToJsonElement(raw) as JsonObject
    }

    suspend fun requestEsp32PairingToken(): PairInitResponseDto = withContext(Dispatchers.IO) {
        val token = ensureFreshAccessToken()
        val req = Request.Builder()
            .url("${prefs.supabaseUrl}/functions/v1/device-pair-init")
            .addHeader("apikey", prefs.supabaseAnonKey)
            .addHeader("Authorization", "Bearer $token")
            .post("{}".toRequestBody(jsonMediaType))
            .build()

        http.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("Pairing init failed (${resp.code}): $bodyStr")
            }
            json.decodeFromString<PairInitResponseDto>(bodyStr)
        }
    }

    suspend fun unpairEsp32Device(): Boolean = withContext(Dispatchers.IO) {
        val token = ensureFreshAccessToken()
        val raw = callPostgrestRpcRaw("unpair_esp32_device", buildJsonObject {}, token)
        raw.trim().equals("true", ignoreCase = true)
    }

    private fun callPostgrestRpcRaw(
        rpcName: String,
        payload: JsonElement,
        bearerToken: String
    ): String {
        val req = Request.Builder()
            .url("${prefs.supabaseUrl}/rest/v1/rpc/$rpcName")
            .addHeader("apikey", prefs.supabaseAnonKey)
            .addHeader("Authorization", "Bearer $bearerToken")
            .post(json.encodeToString(payload).toRequestBody(jsonMediaType))
            .build()

        return http.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("RPC $rpcName failed (${resp.code}): $bodyStr")
            }
            bodyStr
        }
    }

    companion object {
        const val REDIRECT_URI = "com.reminder.general://auth-callback"
        const val USERNAME_EMAIL_DOMAIN = "grs.local"

        fun toInternalEmail(rawUsername: String): String {
            val trimmed = rawUsername.trim().lowercase()
            return if (trimmed.contains("@")) trimmed else "$trimmed@$USERNAME_EMAIL_DOMAIN"
        }

        fun parseQueryOrFragment(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            return raw.split("&").mapNotNull { part ->
                val kv = part.split("=", limit = 2)
                if (kv.size == 2 && kv[0].isNotBlank()) kv[0] to Uri.decode(kv[1]) else null
            }.toMap()
        }
    }
}
