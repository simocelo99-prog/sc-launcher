package com.sc.launcher.remote

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

/**
 * Stores the pairing token per TV (keyed by host) plus the last connected TV.
 * Prefers EncryptedSharedPreferences; falls back to private SharedPreferences
 * if encrypted storage is unavailable on the device.
 *
 * Versioned storage (EXTENSIBLE): everything in this file is schema
 * version [STORE_VERSION], recorded under [KEY_STORE_VERSION].
 * - A fresh install writes version 1 on first use.
 * - A legacy install (v1.0.0 wrote tokens with no version key, value 0)
 *   is stamped version 1 as-is — its keys are already v1-shaped, so
 *   nothing moves and no token is lost.
 * - A store newer than this build understands is left untouched.
 * - Future versions add one migration step per version here
 *   (e.g. `if (stored == 1) { ...; stored = 2 }`) and bump STORE_VERSION.
 *   Never wipe the store on an unknown version — migrate or leave it.
 */
object TokenStore {

    /** Current schema version of the phone-side stored state. */
    const val STORE_VERSION = 1

    private const val PREFS_NAME = "sc_launcher_tokens"
    private const val KEY_STORE_VERSION = "store_version"
    private const val KEY_LAST_HOST = "last_host"
    private const val KEY_LAST_NAME = "last_name"

    /** Schema version actually stored on this phone (0 = pre-versioning). */
    fun getStoreVersion(context: Context): Int =
        prefs(context).getInt(KEY_STORE_VERSION, 0)

    /**
     * Bring the stored state up to [STORE_VERSION]. Safe to call on every
     * launch: it is a no-op once the stored version matches. See the class
     * doc for the migration rules.
     */
    fun migrateIfNeeded(context: Context) {
        val stored = getStoreVersion(context)
        if (stored == STORE_VERSION) return
        if (stored > STORE_VERSION) return // newer store: leave it alone
        // stored == 0 (legacy, no version key) or an older version:
        // v1 data needs no transformation, so just stamp the version.
        prefs(context).edit().putInt(KEY_STORE_VERSION, STORE_VERSION).apply()
    }

    private fun prefs(context: Context): SharedPreferences {
        return try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                PREFS_NAME,
                masterKeyAlias,
                context.applicationContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // Encrypted prefs unavailable — plain private prefs (app-private file).
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    private fun tokenKey(host: String) = "token_$host"

    fun getToken(context: Context, host: String): String? =
        prefs(context).getString(tokenKey(host), null)

    fun putToken(context: Context, host: String, token: String) {
        prefs(context).edit().putString(tokenKey(host), token).apply()
    }

    fun clearToken(context: Context, host: String) {
        prefs(context).edit().remove(tokenKey(host)).apply()
    }

    fun getLastHost(context: Context): String? =
        prefs(context).getString(KEY_LAST_HOST, null)

    fun getLastName(context: Context): String? =
        prefs(context).getString(KEY_LAST_NAME, null)

    fun putLastTv(context: Context, device: TvDevice) {
        prefs(context).edit()
            .putString(KEY_LAST_HOST, device.host)
            .putString(KEY_LAST_NAME, device.name)
            .apply()
    }
}
