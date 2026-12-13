package com.swiftdesk.app.data

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

data class SavedDesk(
    val target: String,
    val alias: String,
    val favorite: Boolean = false,
    val lastConnected: Long = 0L,
    val preset: String = "ultra"
)

data class NearbyDesk(
    val deskId: String,
    val deviceName: String,
    val ip: String,
    val port: Int,
    val lastSeenMs: Long
)

data class PermissionsConfig(
    val allowInput: Boolean = true,
    val allowClipboard: Boolean = true,
    val allowAudio: Boolean = true,
    val allowFiles: Boolean = true
)

class AppConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("swiftdesk_prefs", Context.MODE_PRIVATE)

    var deskId: String
        get() {
            var id = prefs.getString("desk_id", null)
            if (id == null || id.length != 9) {
                id = (100_000_000 + SecureRandom().nextInt(900_000_000)).toString()
                prefs.edit().putString("desk_id", id).apply()
            }
            return id
        }
        set(value) = prefs.edit().putString("desk_id", value).apply()

    var deviceName: String
        get() = prefs.getString("device_name", null)
            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
        set(value) = prefs.edit().putString("device_name", value.trim()).apply()

    var relayUrl: String
        get() = prefs.getString("relay_url", "") ?: ""
        set(value) = prefs.edit().putString("relay_url", value.trim()).apply()

    var unattendedHash: String
        get() = prefs.getString("unattended_hash", "") ?: ""
        set(value) = prefs.edit().putString("unattended_hash", value).apply()

    val unattendedEnabled: Boolean
        get() = unattendedHash.isNotEmpty()

    var requireApproval: Boolean
        get() = prefs.getBoolean("require_approval", true)
        set(value) = prefs.edit().putBoolean("require_approval", value).apply()

    var defaultPreset: String
        get() = prefs.getString("default_preset", "ultra") ?: "ultra"
        set(value) = prefs.edit().putString("default_preset", value).apply()

    var darkTheme: Boolean
        get() = prefs.getBoolean("dark_theme", true)
        set(value) = prefs.edit().putBoolean("dark_theme", value).apply()

    var permissions: PermissionsConfig
        get() = PermissionsConfig(
            allowInput = prefs.getBoolean("perm_input", true),
            allowClipboard = prefs.getBoolean("perm_clipboard", true),
            allowAudio = prefs.getBoolean("perm_audio", true),
            allowFiles = prefs.getBoolean("perm_files", true),
        )
        set(value) {
            prefs.edit()
                .putBoolean("perm_input", value.allowInput)
                .putBoolean("perm_clipboard", value.allowClipboard)
                .putBoolean("perm_audio", value.allowAudio)
                .putBoolean("perm_files", value.allowFiles)
                .apply()
        }

    fun getSavedDesks(): List<SavedDesk> {
        val raw = prefs.getString("saved_desks", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val out = mutableListOf<SavedDesk>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val t = o.optString("target")
            if (t.isNotEmpty()) {
                out.add(
                    SavedDesk(
                        target = t,
                        alias = o.optString("alias", formatDeskId(t)),
                        favorite = o.optBoolean("favorite", false),
                        lastConnected = o.optLong("lastConnected", 0L),
                        preset = o.optString("preset", "ultra")
                    )
                )
            }
        }
        return out
    }

    private fun saveDesksList(list: List<SavedDesk>) {
        val arr = JSONArray()
        for (d in list) {
            arr.put(
                JSONObject()
                    .put("target", d.target)
                    .put("alias", d.alias)
                    .put("favorite", d.favorite)
                    .put("lastConnected", d.lastConnected)
                    .put("preset", d.preset)
            )
        }
        prefs.edit().putString("saved_desks", arr.toString()).apply()
    }

    fun recordRecent(target: String, alias: String, preset: String) {
        val norm = normalizeTarget(target)
        val current = getSavedDesks().toMutableList()
        val existingIdx = current.indexOfFirst { it.target == norm }
        val now = System.currentTimeMillis()
        if (existingIdx >= 0) {
            val old = current[existingIdx]
            current[existingIdx] = old.copy(
                alias = alias.ifBlank { old.alias },
                lastConnected = now,
                preset = preset
            )
        } else {
            current.add(0, SavedDesk(norm, alias.ifBlank { formatDeskId(norm) }, false, now, preset))
        }
        val favs = current.filter { it.favorite }
        val recents = current.filter { !it.favorite }.sortedByDescending { it.lastConnected }.take(20)
        saveDesksList(favs + recents)
    }

    fun toggleFavorite(target: String) {
        val norm = normalizeTarget(target)
        val list = getSavedDesks().map {
            if (it.target == norm) it.copy(favorite = !it.favorite) else it
        }
        saveDesksList(list)
    }

    fun removeSaved(target: String) {
        val norm = normalizeTarget(target)
        saveDesksList(getSavedDesks().filterNot { it.target == norm })
    }

    companion object {
        fun formatDeskId(raw: String): String {
            val digits = raw.filter { it.isDigit() }
            return if (digits.length == 9) {
                "${digits.substring(0, 3)} ${digits.substring(3, 6)} ${digits.substring(6, 9)}"
            } else raw
        }

        fun normalizeTarget(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.contains("|") || trimmed.startsWith("swiftdesk://", ignoreCase = true)) {
                return trimmed
            }
            val digits = trimmed.replace(" ", "").replace("-", "")
            return if (digits.length == 9 && digits.all { it.isDigit() }) digits else trimmed
        }

        fun parseInternetInvite(raw: String): Pair<String?, String> {
            var s = raw.trim()
            if (s.startsWith("swiftdesk://", ignoreCase = true)) {
                s = s.substring("swiftdesk://".length)
            }
            if (s.contains("|")) {
                val parts = s.split("|", limit = 2)
                val relay = parts[0].trim().trimEnd('/')
                val id = parts[1].trim().replace(" ", "").replace("-", "")
                if ((relay.startsWith("ws://") || relay.startsWith("wss://")) && id.isNotEmpty()) {
                    return relay to id
                }
            }
            return null to raw.trim()
        }
    }
}
