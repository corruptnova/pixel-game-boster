package com.pixel.gamebooster.utils

import android.annotation.SuppressLint
import android.content.SharedPreferences

enum class SettingsNamespace(val cli: String) {
    SYSTEM("system"),
    SECURE("secure"),
    GLOBAL("global"),
    ;

    companion object {
        fun fromCli(value: String): SettingsNamespace? = entries.firstOrNull { it.cli == value }
    }
}

/** A row in Android's `settings` provider, e.g. `global/private_dns_mode`. */
data class SettingKey(val namespace: SettingsNamespace, val name: String) {
    val id: String get() = "${namespace.cli}/$name"

    override fun toString(): String = id

    companion object {
        fun fromId(id: String): SettingKey? {
            val namespace = SettingsNamespace.fromCli(id.substringBefore('/', "")) ?: return null
            val name = id.substringAfter('/', "")
            return if (name.isEmpty()) null else SettingKey(namespace, name)
        }
    }
}

/** Groups of packages Game Mode changes, so they can be put back. */
enum class JournalPackageSet(internal val prefKey: String) {
    SUSPENDED_APPS("set:suspended_apps"),
    SUSPENDED_SERVICES("set:suspended_services"),
    GAME_INTERVENTIONS("set:game_interventions"),
}

/** Non-setting changes Game Mode makes that need an explicit undo. */
enum class JournalFlag(internal val prefKey: String) {
    DISPLAY_MODE_LOCKED("flag:display_mode_locked"),
    IP_REACH_DISCONNECT_DISABLED("flag:ip_reach_disconnect_disabled"),
    AUTO_SYNC_PAUSED("flag:auto_sync_paused"),
}

/**
 * Crash-safe record of every system change Game Mode makes, so each one can be undone.
 *
 * - The first time a setting is changed, its original value (or the fact that it was unset)
 *   is stored. Later writes never overwrite it, so restoring always returns to the value the
 *   user had before gaming, even after switching between games mid-session.
 * - Every change is committed to disk synchronously, before the matching system change is
 *   made, so a process death at any point still leaves enough on disk to undo it.
 */
@SuppressLint("ApplySharedPref") // commit() is the point: the record must be on disk before the change.
class SystemStateJournal(private val prefs: SharedPreferences) {

    @Synchronized
    fun hasSetting(key: SettingKey): Boolean = prefs.contains(settingPrefKey(key))

    /** Stores [original] for [key] unless an original is already recorded. Returns true if stored. */
    @Synchronized
    fun recordOriginalIfAbsent(key: SettingKey, original: String?): Boolean {
        val prefKey = settingPrefKey(key)
        if (prefs.contains(prefKey)) return false
        prefs.edit().putString(prefKey, encode(original)).commit()
        return true
    }

    /** Original values of every changed setting; a null value means the setting was unset. */
    @Synchronized
    fun recordedSettings(): Map<SettingKey, String?> =
        prefs.all.mapNotNull { (prefKey, stored) ->
            if (!prefKey.startsWith(SETTING_PREFIX) || stored !is String) return@mapNotNull null
            val key = SettingKey.fromId(prefKey.removePrefix(SETTING_PREFIX)) ?: return@mapNotNull null
            key to decode(stored)
        }.toMap()

    @Synchronized
    fun forgetSettings(keys: Collection<SettingKey>) {
        if (keys.isEmpty()) return
        val editor = prefs.edit()
        keys.forEach { editor.remove(settingPrefKey(it)) }
        editor.commit()
    }

    @Synchronized
    fun packages(set: JournalPackageSet): Set<String> =
        prefs.getStringSet(set.prefKey, emptySet())?.toSet().orEmpty()

    @Synchronized
    fun addPackages(set: JournalPackageSet, packages: Collection<String>) {
        if (packages.isEmpty()) return
        val updated = packages(set) + packages
        prefs.edit().putStringSet(set.prefKey, updated).commit()
    }

    @Synchronized
    fun removePackages(set: JournalPackageSet, packages: Collection<String>) {
        if (packages.isEmpty()) return
        val updated = packages(set) - packages.toSet()
        val editor = prefs.edit()
        if (updated.isEmpty()) editor.remove(set.prefKey) else editor.putStringSet(set.prefKey, updated)
        editor.commit()
    }

    @Synchronized
    fun isFlagSet(flag: JournalFlag): Boolean = prefs.getBoolean(flag.prefKey, false)

    @Synchronized
    fun setFlag(flag: JournalFlag, value: Boolean) {
        val editor = prefs.edit()
        if (value) editor.putBoolean(flag.prefKey, true) else editor.remove(flag.prefKey)
        editor.commit()
    }

    @Synchronized
    fun isEmpty(): Boolean = prefs.all.isEmpty()

    @Synchronized
    fun clear() {
        prefs.edit().clear().commit()
    }

    private fun settingPrefKey(key: SettingKey) = SETTING_PREFIX + key.id

    private companion object {
        const val SETTING_PREFIX = "setting:"
        const val UNSET = "unset"
        const val VALUE_PREFIX = "value:"

        fun encode(value: String?): String = if (value == null) UNSET else VALUE_PREFIX + value

        fun decode(stored: String): String? =
            if (stored.startsWith(VALUE_PREFIX)) stored.removePrefix(VALUE_PREFIX) else null
    }
}

/** Builds the shell commands that read, change and restore rows in the settings provider. */
object SettingsCommands {
    private const val LINE_MARKER = "#"

    val BACK_GESTURE_INSET_LEFT = SettingKey(SettingsNamespace.SECURE, "back_gesture_inset_scale_left")
    val BACK_GESTURE_INSET_RIGHT = SettingKey(SettingsNamespace.SECURE, "back_gesture_inset_scale_right")
    val WIFI_SCAN_ALWAYS_AVAILABLE = SettingKey(SettingsNamespace.GLOBAL, "wifi_scan_always_enabled")
    val LOW_POWER = SettingKey(SettingsNamespace.GLOBAL, "low_power")

    private const val BACK_GESTURE_DISABLED = "-1"

    fun shellQuote(arg: String): String = "'${arg.replace("'", "'\\''")}'"

    /** One command that prints each key's value on its own line, in order ("null" when unset). */
    fun readCommand(keys: List<SettingKey>): String =
        keys.joinToString("; ") { key ->
            "printf '$LINE_MARKER%s\\n' \"\$(settings get ${key.namespace.cli} ${key.name} 2>/dev/null)\""
        }

    /** Parses [readCommand] output. Returns null if the output doesn't contain one value per key. */
    fun parseReadOutput(keys: List<SettingKey>, output: String): Map<SettingKey, String?>? {
        val lines = output.lines().filter { it.startsWith(LINE_MARKER) }
        if (lines.size != keys.size) return null
        return keys.zip(lines) { key, line ->
            val value = line.removePrefix(LINE_MARKER).trimEnd()
            key to value.takeUnless { it == "null" }
        }.toMap()
    }

    /** Commands that set [key] to [value] (deleting it when null), plus any service it needs poked. */
    fun writeCommands(key: SettingKey, value: String?): List<String> {
        val write = if (value == null) {
            "settings delete ${key.namespace.cli} ${key.name}"
        } else {
            "settings put ${key.namespace.cli} ${key.name} ${shellQuote(value)}"
        }
        return listOfNotNull(write, sideEffectCommand(key, value))
    }

    /** Commands that put every recorded setting back to its original value. */
    fun restoreCommands(originals: Map<SettingKey, String?>): List<String> =
        originals.entries
            .sortedBy { it.key.id }
            .flatMap { (key, original) -> writeCommands(key, restoreTarget(key, original)) }

    /**
     * The value a setting is restored to. Edge back-gesture insets are never restored to the
     * disabled (-1) state: that can only be a leftover from an earlier crashed session.
     */
    fun restoreTarget(key: SettingKey, original: String?): String? =
        if ((key == BACK_GESTURE_INSET_LEFT || key == BACK_GESTURE_INSET_RIGHT) && original == BACK_GESTURE_DISABLED) {
            null
        } else {
            original
        }

    /**
     * Some settings are cached by their system service, so writing the row alone isn't enough.
     */
    private fun sideEffectCommand(key: SettingKey, value: String?): String? = when (key) {
        WIFI_SCAN_ALWAYS_AVAILABLE -> when (value) {
            "1" -> "cmd wifi set-scan-always-available enabled"
            "0" -> "cmd wifi set-scan-always-available disabled"
            else -> null
        }
        LOW_POWER -> when (value) {
            "1" -> "cmd power set-mode 1"
            "0" -> "cmd power set-mode 0"
            else -> null
        }
        else -> null
    }
}
