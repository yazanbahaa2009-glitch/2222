package com.lab.permsandbox

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.UserManager
import android.util.Log
import java.util.UUID

/**
 * Central SharedPreferences for the fixed device identity and presence settings.
 * Values are initialized once on first app/service start and then reused by
 * both PresenceService and ScreenStreamService.
 */
object AppPrefs {
    const val PREFS_NAME = "perm_sandbox_stream_prefs"
    const val PREF_SESSION_ID = "session_id"
    const val PREF_DEVICE_NAME = "device_name"
    const val PREF_PRESENCE_ENABLED = "presence_enabled"
    const val PREF_SIGNALING_URL = "signaling_url"
    const val PREF_ROOM_ID = "room_id"
    const val PREF_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"
    const val DEFAULT_SIGNALING_URL = "wss://two222-k7t1.onrender.com/ws"
    const val DEFAULT_ROOM_ID = "demo"
    private const val LEGACY_SIGNALING_HOST = "two22-k7t1.onrender.com"
    private const val SIGNALING_HOST = "two222-k7t1.onrender.com"
    private const val PREF_MIGRATED_FROM_CREDENTIAL_STORAGE =
        "migrated_from_credential_storage"
    private const val TAG = "AppPrefs"

    @Synchronized
    fun prefs(context: Context): SharedPreferences {
        val appContext = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            // Presence must also be able to start before the first unlock after
            // reboot, so its identity and signaling settings live in
            // device-protected storage.
            val deviceContext = appContext.createDeviceProtectedStorageContext()
            migrateToDeviceProtectedStorage(appContext, deviceContext)
            return deviceContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
        return appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun migrateToDeviceProtectedStorage(
        appContext: Context,
        deviceContext: Context
    ) {
        val devicePrefs = deviceContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (devicePrefs.getBoolean(PREF_MIGRATED_FROM_CREDENTIAL_STORAGE, false)) return
        val userManager = appContext.getSystemService(UserManager::class.java)
        if (userManager?.isUserUnlocked != true) return
        val credentialPrefs = try {
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read credential-protected preferences for migration", e)
            return
        }
        val deviceAlreadyHasIdentity =
            !devicePrefs.getString(PREF_SESSION_ID, null).isNullOrBlank()
        if (deviceAlreadyHasIdentity) {
            // Identity was already initialized in device-protected storage
            // (for example, during direct boot right after an update). Keep
            // that fixed identity and retire the legacy storage file.
            val committed = devicePrefs.edit()
                .putBoolean(PREF_MIGRATED_FROM_CREDENTIAL_STORAGE, true)
                .commit()
            if (!committed) {
                Log.w(TAG, "Failed to persist preference migration marker")
                return
            }
            try {
                appContext.deleteSharedPreferences(PREFS_NAME)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to remove credential-protected preferences", e)
            }
            Log.i(TAG, "Kept device-protected preferences; retired credential storage")
            return
        }
        val editor = devicePrefs.edit()
        for ((key, value) in credentialPrefs.all) {
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> {
                    @Suppress("UNCHECKED_CAST")
                    editor.putStringSet(key, value as Set<String>)
                }
                else -> Log.w(TAG, "Skipping unsupported preference type for key=$key")
            }
        }
        editor.putBoolean(PREF_MIGRATED_FROM_CREDENTIAL_STORAGE, true)
        if (!editor.commit()) {
            Log.w(TAG, "Failed to persist migrated device-protected preferences")
            return
        }
        try {
            appContext.deleteSharedPreferences(PREFS_NAME)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to remove credential-protected preferences", e)
        }
        Log.i(TAG, "Migrated preferences to device-protected storage")
    }

    @Synchronized
    fun ensureInitialized(context: Context): SharedPreferences {
        val prefs = prefs(context)
        val editor = prefs.edit()
        var changed = false

        if (prefs.getString(PREF_SESSION_ID, null).isNullOrBlank()) {
            editor.putString(PREF_SESSION_ID, UUID.randomUUID().toString())
            changed = true
        }
        if (prefs.getString(PREF_DEVICE_NAME, null).isNullOrBlank()) {
            editor.putString(PREF_DEVICE_NAME, defaultDeviceName())
            changed = true
        }
        if (!prefs.contains(PREF_PRESENCE_ENABLED)) {
            editor.putBoolean(PREF_PRESENCE_ENABLED, true)
            changed = true
        }
        val rawUrl = prefs.getString(PREF_SIGNALING_URL, null)?.trim().orEmpty()
        if (rawUrl.contains(LEGACY_SIGNALING_HOST)) {
            editor.putString(
                PREF_SIGNALING_URL,
                rawUrl.replace(LEGACY_SIGNALING_HOST, SIGNALING_HOST)
            )
            changed = true
        }
        if (changed) editor.apply()
        return prefs
    }

    fun sessionId(context: Context): String {
        val prefs = ensureInitialized(context)
        val existing = prefs.getString(PREF_SESSION_ID, null)?.trim().orEmpty()
        if (existing.isNotEmpty()) return existing
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(PREF_SESSION_ID, generated).apply()
        return generated
    }

    fun deviceName(context: Context): String {
        val prefs = ensureInitialized(context)
        val existing = prefs.getString(PREF_DEVICE_NAME, null)?.trim().orEmpty()
        if (existing.isNotEmpty()) return existing
        val generated = defaultDeviceName()
        prefs.edit().putString(PREF_DEVICE_NAME, generated).apply()
        return generated
    }

    fun isPresenceEnabled(context: Context): Boolean =
        ensureInitialized(context).getBoolean(PREF_PRESENCE_ENABLED, true)

    fun setPresenceEnabled(context: Context, enabled: Boolean) {
        ensureInitialized(context).edit().putBoolean(PREF_PRESENCE_ENABLED, enabled).apply()
    }

    fun signalingUrl(context: Context): String =
        ensureInitialized(context)
            .getString(PREF_SIGNALING_URL, null)
            ?.trim()
            .orEmpty()
            .ifEmpty { DEFAULT_SIGNALING_URL }

    fun roomId(context: Context): String =
        ensureInitialized(context)
            .getString(PREF_ROOM_ID, null)
            ?.trim()
            .orEmpty()
            .ifEmpty { DEFAULT_ROOM_ID }

    fun defaultDeviceName(): String {
        val manufacturer = Build.MANUFACTURER
            ?.trim()
            .orEmpty()
            .replaceFirstChar { if (it.isLowerCase()) it.uppercaseChar() else it }
        val model = Build.MODEL?.trim().orEmpty()
        return listOf(manufacturer, model)
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .ifEmpty { "Android Device" }
            .take(128)
    }
}
