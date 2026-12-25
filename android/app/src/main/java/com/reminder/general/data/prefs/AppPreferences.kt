package com.reminder.general.data.prefs

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.reminder.general.BuildConfig
import com.reminder.general.domain.AppLanguage
import com.reminder.general.domain.SyncUiStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.URI
import java.util.UUID

data class AuthSessionState(
    val userId: String? = null,
    val email: String? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val expiresAtEpochSec: Long = 0L,
    val registeredDeviceId: String? = null
) {
    val isSignedIn: Boolean get() = !userId.isNullOrBlank() && !accessToken.isNullOrBlank()
}

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences = runCatching {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context.applicationContext,
            "grs_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }.getOrElse {
        context.applicationContext.getSharedPreferences("grs_fallback_prefs", Context.MODE_PRIVATE)
    }

    private val _language = MutableStateFlow(AppLanguage.fromCode(prefs.getString(KEY_LANGUAGE, "th")))
    val language: StateFlow<AppLanguage> = _language.asStateFlow()

    private val _syncStatus = MutableStateFlow(
        runCatching { SyncUiStatus.valueOf(prefs.getString(KEY_SYNC_STATUS, "OFFLINE")!!) }
            .getOrDefault(SyncUiStatus.OFFLINE)
    )
    val syncStatus: StateFlow<SyncUiStatus> = _syncStatus.asStateFlow()

    private val _lastSyncError = MutableStateFlow(prefs.getString(KEY_LAST_SYNC_ERROR, null))
    val lastSyncError: StateFlow<String?> = _lastSyncError.asStateFlow()

    private val _authSession = MutableStateFlow(readSession())
    val authSession: StateFlow<AuthSessionState> = _authSession.asStateFlow()

    private val _pairedEsp32Name = MutableStateFlow(prefs.getString(KEY_PAIRED_ESP32_NAME, null))
    val pairedEsp32Name: StateFlow<String?> = _pairedEsp32Name.asStateFlow()

    private val defaultBuildUrl = sanitizeSupabaseUrl(BuildConfig.DEFAULT_SUPABASE_URL)
    private val defaultBuildKey = sanitizeSupabaseAnonKey(BuildConfig.DEFAULT_SUPABASE_ANON_KEY)
    private val savedUrlInit = sanitizeSupabaseUrl(prefs.getString(KEY_SUPABASE_URL, null))
    private val savedKeyInit = sanitizeSupabaseAnonKey(prefs.getString(KEY_SUPABASE_ANON_KEY, null))
    private val useSavedInit = isValidSupabaseEndpoint(savedUrlInit, savedKeyInit)

    private val _supabaseUrlFlow = MutableStateFlow(
        if (useSavedInit) savedUrlInit else defaultBuildUrl
    )
    val supabaseUrlFlow: StateFlow<String> = _supabaseUrlFlow.asStateFlow()

    private val _supabaseAnonKeyFlow = MutableStateFlow(
        if (useSavedInit) savedKeyInit else defaultBuildKey
    )
    val supabaseAnonKeyFlow: StateFlow<String> = _supabaseAnonKeyFlow.asStateFlow()

    var supabaseUrl: String
        get() = _supabaseUrlFlow.value
        set(value) {
            val clean = sanitizeSupabaseUrl(value)
            prefs.edit().putString(KEY_SUPABASE_URL, clean).apply()
            _supabaseUrlFlow.value = clean
        }

    var supabaseAnonKey: String
        get() = _supabaseAnonKeyFlow.value
        set(value) {
            val clean = sanitizeSupabaseAnonKey(value)
            prefs.edit().putString(KEY_SUPABASE_ANON_KEY, clean).apply()
            _supabaseAnonKeyFlow.value = clean
        }

    fun isSupabaseConfigured(): Boolean =
        isValidSupabaseEndpoint(supabaseUrl, supabaseAnonKey)

    var lastPulledSeq: Long
        get() = prefs.getLong(KEY_LAST_PULLED_SEQ, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_PULLED_SEQ, value).apply()
        }

    var graceMinutes: Int
        get() = prefs.getInt(KEY_GRACE_MINUTES, 60)
        set(value) {
            prefs.edit().putInt(KEY_GRACE_MINUTES, value.coerceIn(5, 1440)).apply()
        }

    val hardwareUid: String
        get() {
            val existing = prefs.getString(KEY_HARDWARE_UID, null)
            if (!existing.isNullOrBlank()) return existing
            val generated = "and_${UUID.randomUUID()}"
            prefs.edit().putString(KEY_HARDWARE_UID, generated).apply()
            return generated
        }

    var pkceCodeVerifier: String?
        get() = prefs.getString(KEY_PKCE_VERIFIER, null)
        set(value) {
            prefs.edit().putString(KEY_PKCE_VERIFIER, value).apply()
        }

    fun setLanguage(lang: AppLanguage, markDirty: Boolean = true) {
        prefs.edit()
            .putString(KEY_LANGUAGE, lang.code)
            .putBoolean(KEY_PROFILE_DIRTY, markDirty)
            .putLong(KEY_PROFILE_UPDATED_AT, System.currentTimeMillis())
            .apply()
        _language.value = lang
    }

    var isProfileDirty: Boolean
        get() = prefs.getBoolean(KEY_PROFILE_DIRTY, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PROFILE_DIRTY, value).apply()
        }

    val profileUpdatedAtMs: Long
        get() = prefs.getLong(KEY_PROFILE_UPDATED_AT, System.currentTimeMillis())

    fun setSyncStatus(status: SyncUiStatus, errorMsg: String? = null) {
        prefs.edit()
            .putString(KEY_SYNC_STATUS, status.name)
            .putString(KEY_LAST_SYNC_ERROR, errorMsg)
            .apply()
        _syncStatus.value = status
        _lastSyncError.value = errorMsg
    }

    fun saveSession(session: AuthSessionState) {
        prefs.edit()
            .putString(KEY_USER_ID, session.userId)
            .putString(KEY_USER_EMAIL, session.email)
            .putString(KEY_ACCESS_TOKEN, session.accessToken)
            .putString(KEY_REFRESH_TOKEN, session.refreshToken)
            .putLong(KEY_EXPIRES_AT, session.expiresAtEpochSec)
            .putString(KEY_DEVICE_ID, session.registeredDeviceId)
            .apply()
        _authSession.value = session
    }

    fun setPairedEsp32(name: String?) {
        prefs.edit().putString(KEY_PAIRED_ESP32_NAME, name).apply()
        _pairedEsp32Name.value = name
    }

    fun clearAuthAndSyncCursor() {
        prefs.edit()
            .remove(KEY_USER_ID)
            .remove(KEY_USER_EMAIL)
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_DEVICE_ID)
            .remove(KEY_PAIRED_ESP32_NAME)
            .putLong(KEY_LAST_PULLED_SEQ, 0L)
            .putString(KEY_SYNC_STATUS, SyncUiStatus.OFFLINE.name)
            .remove(KEY_LAST_SYNC_ERROR)
            .apply()
        _authSession.value = AuthSessionState()
        _pairedEsp32Name.value = null
        _syncStatus.value = SyncUiStatus.OFFLINE
        _lastSyncError.value = null
    }

    private fun readSession(): AuthSessionState = AuthSessionState(
        userId = prefs.getString(KEY_USER_ID, null),
        email = prefs.getString(KEY_USER_EMAIL, null),
        accessToken = prefs.getString(KEY_ACCESS_TOKEN, null),
        refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null),
        expiresAtEpochSec = prefs.getLong(KEY_EXPIRES_AT, 0L),
        registeredDeviceId = prefs.getString(KEY_DEVICE_ID, null)
    )

    companion object {
        private const val KEY_LANGUAGE = "language"
        private const val KEY_PROFILE_DIRTY = "profile_dirty"
        private const val KEY_PROFILE_UPDATED_AT = "profile_updated_at"
        private const val KEY_SYNC_STATUS = "sync_status"
        private const val KEY_LAST_SYNC_ERROR = "last_sync_error"
        private const val KEY_SUPABASE_URL = "supabase_url"
        private const val KEY_SUPABASE_ANON_KEY = "supabase_anon_key"
        private const val KEY_LAST_PULLED_SEQ = "last_pulled_seq"
        private const val KEY_GRACE_MINUTES = "grace_minutes"
        private const val KEY_HARDWARE_UID = "hardware_uid"
        private const val KEY_PKCE_VERIFIER = "pkce_code_verifier"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_USER_EMAIL = "user_email"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT = "expires_at_sec"
        private const val KEY_DEVICE_ID = "registered_device_id"
        private const val KEY_PAIRED_ESP32_NAME = "paired_esp32_name"

        fun sanitizeSupabaseUrl(raw: String?): String {
            var candidate = raw?.trim()?.removeSurrounding("\"")?.removeSurrounding("'")?.trim().orEmpty()
            if (candidate.isEmpty()) return ""
            if (candidate.contains("your-project-ref", ignoreCase = true)) return ""

            if (!candidate.startsWith("http://", ignoreCase = true) &&
                !candidate.startsWith("https://", ignoreCase = true)
            ) {
                candidate = "https://$candidate"
            }

            // Strip accidental API path suffixes if the user pasted e.g. https://xxx.supabase.co/auth/v1/...
            for (suffix in listOf("/auth/v1", "/rest/v1", "/functions/v1")) {
                val idx = candidate.indexOf(suffix, ignoreCase = true)
                if (idx > 0) {
                    candidate = candidate.substring(0, idx)
                }
            }
            return candidate.trimEnd('/')
        }

        fun sanitizeSupabaseAnonKey(raw: String?): String {
            val candidate = raw?.trim()?.removeSurrounding("\"")?.removeSurrounding("'")?.trim().orEmpty()
            if (candidate.equals("public-anon-key-placeholder", ignoreCase = true)) return ""
            return candidate
        }

        fun isValidSupabaseEndpoint(url: String, anonKey: String): Boolean {
            if (url.isBlank() || anonKey.length < 16) return false
            if (url.contains("your-project-ref", ignoreCase = true)) return false
            return runCatching {
                val parsed = URI(url)
                val schemeOk = parsed.scheme.equals("https", true) || parsed.scheme.equals("http", true)
                val host = parsed.host.orEmpty()
                schemeOk && host.isNotBlank() && (host.contains(".") || host == "localhost" || host == "10.0.2.2")
            }.getOrDefault(false)
        }
    }
}
