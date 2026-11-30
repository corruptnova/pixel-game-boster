package com.pixel.gamebooster.utils

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import com.pixel.gamebooster.R
import com.pixel.gamebooster.data.model.GameProfile
import com.pixel.gamebooster.data.repository.SettingsRepository
import com.pixel.gamebooster.interruption.DNDManager
import com.pixel.gamebooster.overlay.GameOverlayManager
import com.pixel.gamebooster.services.AppDetectionService
import com.pixel.gamebooster.services.GameBoosterAccessibilityService
import com.pixel.gamebooster.utils.SettingsCommands.shellQuote
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Applies a game's profile when it comes to the foreground and undoes every change when the
 * session ends.
 *
 * Two rules keep the device from being left in a modified state:
 * - Every change is recorded in a persisted [SystemStateJournal] before it is made, with the
 *   original value. Restoring replays the journal, so it works the same after a game switch,
 *   a crash or a process death (the leftovers are restored by [init] on next start).
 * - All work runs on one single-lane dispatcher and every shell command finishes before the
 *   next one starts, so a restore and a re-apply can never interleave.
 */
object GameModeManager {
    private const val TAG = "PixelGameBooster:Manager"
    private const val JOURNAL_PREFS = "pixel_game_booster_state_journal"
    private const val LEGACY_SNAPSHOT_PREFS = "pixel_game_booster_system_snapshot"
    private const val BATCH_TIMEOUT_SECONDS = 30L
    private const val EXIT_SETTLE_DELAY_MS = 350L
    private const val EXIT_RECHECK_DELAY_MS = 300L
    private const val WAKE_LOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L

    @Volatile
    var isGameModeActive: Boolean = false
        private set

    @Volatile
    var activeGamePackage: String? = null
        private set

    @Volatile
    var isBackGestureLocked: Boolean = false
        private set

    private var shell: PrivilegedShell = ShellUtils
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    @Volatile
    private var journal: SystemStateJournal? = null

    // The fields below are only touched from [scope].
    private var sessionGeneration = 0L
    private var pendingRestoreJob: Job? = null
    private var gameWakeLock: PowerManager.WakeLock? = null
    private var wifiHighPerfLock: WifiManager.WifiLock? = null
    private var wifiLowLatencyLock: WifiManager.WifiLock? = null
    private var batterySaverReceiver: BroadcastReceiver? = null

    @Volatile private var notifiedBattery20 = false
    @Volatile private var notifiedBattery10 = false
    @Volatile private var notifiedBattery5 = false

    // --- Settings Game Mode changes ---

    private val BRIGHTNESS_MODE = SettingKey(SettingsNamespace.SYSTEM, Settings.System.SCREEN_BRIGHTNESS_MODE)
    private val QUICK_TAP = SettingKey(SettingsNamespace.SECURE, "columbus_enabled")
    private val MIN_REFRESH_RATE_SYSTEM = SettingKey(SettingsNamespace.SYSTEM, "min_refresh_rate")
    private val PEAK_REFRESH_RATE_SYSTEM = SettingKey(SettingsNamespace.SYSTEM, "peak_refresh_rate")
    private val MIN_REFRESH_RATE_GLOBAL = SettingKey(SettingsNamespace.GLOBAL, "min_refresh_rate")
    private val PEAK_REFRESH_RATE_GLOBAL = SettingKey(SettingsNamespace.GLOBAL, "peak_refresh_rate")
    private val CACHED_APPS_FREEZER = SettingKey(SettingsNamespace.GLOBAL, "cached_apps_freezer")
    private val WIFI_POWER_SAVE = SettingKey(SettingsNamespace.GLOBAL, "wifi_power_save")
    private val BLE_SCAN_ALWAYS_AVAILABLE = SettingKey(SettingsNamespace.GLOBAL, "ble_scan_always_enabled")
    private val WIFI_SCAN_THROTTLE = SettingKey(SettingsNamespace.GLOBAL, "wifi_scan_throttle_enabled")
    private val WIFI_WAKEUP = SettingKey(SettingsNamespace.GLOBAL, "wifi_wakeup_enabled")
    private val WIFI_NETWORKS_NOTIFICATION = SettingKey(SettingsNamespace.GLOBAL, "wifi_networks_available_notification_on")
    private val ADAPTIVE_CONNECTIVITY = SettingKey(SettingsNamespace.SECURE, "adaptive_connectivity_enabled")
    private val NETWORK_RECOMMENDATIONS = SettingKey(SettingsNamespace.GLOBAL, "network_recommendations_enabled")
    private val NETWORK_AVOID_BAD_WIFI = SettingKey(SettingsNamespace.GLOBAL, "network_avoid_bad_wifi")
    private val PRIVATE_DNS_MODE = SettingKey(SettingsNamespace.GLOBAL, "private_dns_mode")
    private val LOW_POWER_TRIGGER_LEVEL = SettingKey(SettingsNamespace.GLOBAL, "low_power_trigger_level")

    private val AUTO_BRIGHTNESS_OFF = mapOf(BRIGHTNESS_MODE to "0")
    private val QUICK_TAP_OFF = mapOf(QUICK_TAP to "0")
    private val BACK_GESTURE_OFF = mapOf(
        SettingsCommands.BACK_GESTURE_INSET_LEFT to "-1",
        SettingsCommands.BACK_GESTURE_INSET_RIGHT to "-1",
    )
    private val CACHED_FREEZER_ON = mapOf(CACHED_APPS_FREEZER to "enabled")
    private val WIFI_LOW_LATENCY = mapOf(WIFI_POWER_SAVE to "0")
    private val WIFI_SCANS_OFF = mapOf(
        SettingsCommands.WIFI_SCAN_ALWAYS_AVAILABLE to "0",
        BLE_SCAN_ALWAYS_AVAILABLE to "0",
        WIFI_SCAN_THROTTLE to "1",
        WIFI_WAKEUP to "0",
        WIFI_NETWORKS_NOTIFICATION to "0",
    )
    private val WIFI_NETWORK_SWITCHING_OFF = mapOf(
        ADAPTIVE_CONNECTIVITY to "0",
        NETWORK_RECOMMENDATIONS to "0",
        NETWORK_AVOID_BAD_WIFI to "0",
    )
    private val PRIVATE_DNS_OFF = mapOf(PRIVATE_DNS_MODE to "off")
    private val BATTERY_SAVER_OFF = mapOf(
        LOW_POWER_TRIGGER_LEVEL to "0",
        SettingsCommands.LOW_POWER to "0",
    )
    private val REFRESH_RATE_KEYS = listOf(
        MIN_REFRESH_RATE_SYSTEM,
        PEAK_REFRESH_RATE_SYSTEM,
        MIN_REFRESH_RATE_GLOBAL,
        PEAK_REFRESH_RATE_GLOBAL,
    )

    private fun refreshRateLock(rate: Int): Map<SettingKey, String> = REFRESH_RATE_KEYS.associateWith { rate.toString() }

    private const val NETWORK_SELECTION_LOCK_COMMAND = "cmd wifi set-network-selection-config enabled enabled -a 0"

    private val TRANSIENT_FOREGROUND_PACKAGES = setOf("com.google.android.gms", "com.android.vending", "android")

    private data class SystemServiceRule(
        val key: String,
        val suspendCmd: String,
        val restoreCmd: String,
        /** False for services that are only ever restored (left disabled by older versions). */
        val canSuspend: Boolean = true,
    )

    private val systemServiceRules = listOf(
        SystemServiceRule(
            key = "com.google.android.aicore",
            suspendCmd = "pm disable-user --user 0 com.google.android.aicore",
            restoreCmd = "pm enable com.google.android.aicore",
        ),
        SystemServiceRule(
            key = "com.google.android.apps.turbo",
            suspendCmd = "pm disable-user --user 0 com.google.android.apps.turbo && pm disable-user --user 0 com.google.android.turboadapter",
            restoreCmd = "pm enable com.google.android.apps.turbo && pm enable com.google.android.turboadapter",
        ),
        // Never disabled any more: doing so made Pixels lock and ask for PIN/biometrics as soon
        // as Game Mode started. Kept so a copy left disabled by an older version is re-enabled.
        SystemServiceRule(
            key = "com.google.android.settings.intelligence",
            suspendCmd = "pm disable-user --user 0 com.google.android.settings.intelligence",
            restoreCmd = "pm enable com.google.android.settings.intelligence",
            canSuspend = false,
        ),
        SystemServiceRule(
            key = "com.google.android.apps.scone",
            suspendCmd = "pm disable-user --user 0 com.google.android.apps.scone",
            restoreCmd = "pm enable com.google.android.apps.scone",
        ),
        SystemServiceRule(
            key = "com.google.android.apps.carrier.carrierwifi",
            suspendCmd = "cmd package suspend --user 0 com.google.android.apps.carrier.carrierwifi && am force-stop com.google.android.apps.carrier.carrierwifi",
            restoreCmd = "cmd package unsuspend --user 0 com.google.android.apps.carrier.carrierwifi && cmd package unstop --user 0 com.google.android.apps.carrier.carrierwifi",
        ),
        SystemServiceRule(
            key = "com.google.android.projection.gearhead",
            suspendCmd = "cmd package suspend --user 0 com.google.android.projection.gearhead && am force-stop com.google.android.projection.gearhead",
            restoreCmd = "cmd package unsuspend --user 0 com.google.android.projection.gearhead && cmd package unstop --user 0 com.google.android.projection.gearhead",
        ),
        SystemServiceRule(
            key = "com.google.android.as",
            suspendCmd = "cmd package suspend --user 0 com.google.android.as && am force-stop com.google.android.as",
            restoreCmd = "cmd package unsuspend --user 0 com.google.android.as && cmd package unstop --user 0 com.google.android.as",
        ),
    )

    private fun buildSystemServiceCommands(services: Set<String>, suspend: Boolean): List<String> =
        systemServiceRules.mapNotNull { rule ->
            if (services.contains(rule.key) && (!suspend || rule.canSuspend)) {
                if (suspend) rule.suspendCmd else rule.restoreCmd
            } else {
                null
            }
        }

    private fun gameInterventionCommand(packageName: String, mode: Int, fps: Int): String {
        val modeName = when (mode) {
            1 -> "standard"
            3 -> "battery"
            else -> "performance"
        }
        val qPkg = shellQuote(packageName)
        val fpsArg = if (fps > 0) "--fps $fps " else ""
        return "cmd game set --downscale disable $fpsArg--mode $mode $qPkg && cmd game mode $modeName $qPkg"
    }

    // --- Lifecycle ---

    @VisibleForTesting
    internal fun resetForTesting(shell: PrivilegedShell, dispatcher: CoroutineDispatcher) {
        scope.cancel()
        this.shell = shell
        scope = CoroutineScope(SupervisorJob() + dispatcher)
        journal = null
        isGameModeActive = false
        activeGamePackage = null
        isBackGestureLocked = false
        sessionGeneration = 0L
        pendingRestoreJob = null
        gameWakeLock = null
        wifiHighPerfLock = null
        wifiLowLatencyLock = null
        batterySaverReceiver = null
    }

    @VisibleForTesting
    internal fun journal(context: Context): SystemStateJournal =
        journal ?: synchronized(this) {
            journal ?: SystemStateJournal(
                context.applicationContext.getSharedPreferences(JOURNAL_PREFS, Context.MODE_PRIVATE),
            ).also { journal = it }
        }

    /**
     * Undoes changes left behind by a session that never ended cleanly (crash, process death,
     * or Shizuku being unavailable at the time). Safe to call repeatedly.
     */
    fun init(context: Context) {
        DNDManager.recoverLeakedDndState(context)
        val appContext = context.applicationContext
        scope.launch { recoverLeftoverState(appContext) }
    }

    private fun recoverLeftoverState(context: Context) {
        if (isGameModeActive) return
        migrateLegacySnapshot(context)
        val journal = journal(context)

        // A disabled edge back gesture (-1) that the journal doesn't know about can only be a
        // leftover from an older version of the app; never leave the user without back gestures.
        readSettings(BACK_GESTURE_OFF.keys)?.forEach { (key, value) ->
            if (value == "-1") journal.recordOriginalIfAbsent(key, null)
        }

        if (journal.isEmpty()) return
        Log.w(TAG, "Found system changes left over from an interrupted game session. Restoring...")
        restoreEverything(context, includeInterruptionPolicy = false)
    }

    /** Converts the snapshot format used before the journal existed, so upgrades still recover. */
    @SuppressLint("ApplySharedPref") // Clear only once the journal holds everything, synchronously.
    private fun migrateLegacySnapshot(context: Context) {
        val legacy = context.getSharedPreferences(LEGACY_SNAPSHOT_PREFS, Context.MODE_PRIVATE)
        if (legacy.all.isEmpty()) return
        val journal = journal(context)
        fun legacyValue(value: String?) = value?.takeUnless { it == "UNSET" }

        if (legacy.getBoolean("back_gesture_locked", false)) {
            journal.recordOriginalIfAbsent(SettingsCommands.BACK_GESTURE_INSET_LEFT, legacyValue(legacy.getString("back_scale_left", null)))
            journal.recordOriginalIfAbsent(SettingsCommands.BACK_GESTURE_INSET_RIGHT, legacyValue(legacy.getString("back_scale_right", null)))
        }
        if (legacy.getBoolean("battery_saver_suppressed", false)) {
            journal.recordOriginalIfAbsent(SettingsCommands.LOW_POWER, legacy.getInt("low_power_prev", 0).toString())
            journal.recordOriginalIfAbsent(LOW_POWER_TRIGGER_LEVEL, legacy.getInt("low_power_trigger_prev", 0).toString())
        }
        if (legacy.getBoolean("display_mode_locked", false)) {
            journal.setFlag(JournalFlag.DISPLAY_MODE_LOCKED, true)
        }
        if (legacy.getBoolean("private_dns_bypassed", false)) {
            legacy.getString("private_dns_mode_prev", null)?.let { journal.recordOriginalIfAbsent(PRIVATE_DNS_MODE, it) }
        }
        if (legacy.getBoolean("auto_brightness_disabled", false)) {
            val previous = legacy.getInt("auto_brightness_prev", Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
            journal.recordOriginalIfAbsent(BRIGHTNESS_MODE, previous.toString())
        }
        journal.addPackages(JournalPackageSet.SUSPENDED_APPS, legacy.getStringSet("suspended_apps_snapshot", emptySet()).orEmpty())
        journal.addPackages(JournalPackageSet.SUSPENDED_SERVICES, legacy.getStringSet("suspended_services_snapshot", emptySet()).orEmpty())
        legacy.edit().clear().commit()
        Log.i(TAG, "Migrated legacy system snapshot into the state journal")
    }

    fun onGameForeground(context: Context, packageName: String, repo: SettingsRepository) {
        if (!repo.isBoosterEnabled.value) return
        if (!GameDetectionUtils.isGame(context, packageName, repo.gameApps.value)) return

        if (repo.isOverlayEnabled.value && PermissionHelper.hasOverlayPermission(context)) {
            ContextCompat.getMainExecutor(context).execute {
                GameOverlayManager.show(context, packageName, repo)
            }
        }

        val appContext = context.applicationContext
        scope.launch { handleGameForeground(appContext, packageName, repo) }
    }

    private suspend fun handleGameForeground(context: Context, packageName: String, repo: SettingsRepository) {
        val generation = ++sessionGeneration
        pendingRestoreJob?.cancel()
        pendingRestoreJob = null

        if (isGameModeActive && activeGamePackage == packageName) return

        val profile = try {
            repo.getEffectiveProfile(packageName)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load effective profile for $packageName", e)
            repo.createDefaultEffectiveProfile(packageName)
        }
        // A newer foreground event arrived while the profile was loading; let that one win.
        if (generation != sessionGeneration) return

        activeGamePackage = packageName
        isGameModeActive = true
        Log.d(TAG, "Entering Game Mode for $packageName")

        acquireWakeLock(context)
        applyProfile(context, packageName, profile, repo.suspendedServices.value)

        if (repo.isGameModeToastEnabled.value) {
            showToast(context, R.string.game_mode_toast_activated)
        }
    }

    /**
     * Brings the device in line with [profile]. Anything a previous game in this session
     * changed that this profile doesn't want is restored, so switching games directly is the
     * same as leaving one and entering the other.
     */
    private fun applyProfile(context: Context, packageName: String, profile: GameProfile, services: Set<String>) {
        // 0. Interruption policy (DND)
        try {
            if (profile.interruptionMode != 0) {
                DNDManager.applyInterruptionPolicy(context, true)
            } else if (DNDManager.hasActiveSnapshot(context)) {
                DNDManager.restoreInterruptionPolicy(context)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to apply interruption policy for $packageName", e)
        }

        // 1. System settings
        val wifi = profile.stabilizeWifi
        val refreshRate = RefreshRateUtils.highestRefreshRate(context)
        val tweaks = listOf(
            profile.disableAutoBrightness to AUTO_BRIGHTNESS_OFF,
            profile.disableQuickTap to QUICK_TAP_OFF,
            profile.lockBackGesture to BACK_GESTURE_OFF,
            profile.lockRefreshRate to refreshRateLock(refreshRate),
            profile.cachedFreezer to CACHED_FREEZER_ON,
            (wifi && profile.wifiLowLatency) to WIFI_LOW_LATENCY,
            (wifi && profile.wifiSuppressScans) to WIFI_SCANS_OFF,
            (wifi && profile.wifiLockSufficiency) to WIFI_NETWORK_SWITCHING_OFF,
            profile.disablePrivateDns to PRIVATE_DNS_OFF,
            profile.blockBatterySaver to BATTERY_SAVER_OFF,
        )
        val unwanted = tweaks.filterNot { it.first }.flatMap { it.second.keys }
        val desired = tweaks.filter { it.first }.fold(emptyMap<SettingKey, String>()) { acc, tweak -> acc + tweak.second }
        val extraCommands = if (wifi && profile.wifiLockSufficiency) listOf(NETWORK_SELECTION_LOCK_COMMAND) else emptyList()
        restoreSettings(context, unwanted)
        applySettings(context, desired, extraCommands)
        isBackGestureLocked = profile.lockBackGesture
        setDisplayModeLock(context, profile.lockRefreshRate, refreshRate)

        // 2. Memory purge
        if (profile.boostRam) {
            runBatch(listOf("am kill-all"))
        }

        // 3. Background apps and system services
        syncSuspendedApps(context, profile.suspendedApps - packageName)
        syncSuspendedServices(context, services)

        // 4. Game Manager intervention (reset any game this session switched away from)
        resetGameInterventions(context, except = packageName)
        applyGameInterventionNow(context, packageName, profile.interventionMode, profile.fpsOverride)

        // 5. Wi-Fi locks and ARP disconnects
        setWifiLocksHeld(context, wifi && profile.wifiLowLatency)
        setIpReachDisconnectDisabled(context, wifi && profile.wifiPreventArp)

        // 6. Battery saver guard and auto-sync
        setBatteryGuardRegistered(context, profile.blockBatterySaver)
        setAutoSyncPaused(context, profile.pauseAutoSync)
    }

    fun onGameBackground(
        context: Context,
        oldPackage: String?,
        newPackage: String?,
        repo: SettingsRepository,
    ) {
        val appContext = context.applicationContext
        scope.launch { handleGameBackground(appContext, oldPackage, newPackage, repo) }
    }

    private fun handleGameBackground(
        context: Context,
        oldPackage: String?,
        newPackage: String?,
        repo: SettingsRepository,
    ) {
        Log.d(TAG, "onGameBackground: old=$oldPackage, new=$newPackage, active=$isGameModeActive, activePkg=$activeGamePackage")
        if (!isGameModeActive) return
        if (newPackage == context.packageName) return
        if (newPackage in TRANSIENT_FOREGROUND_PACKAGES || newPackage?.startsWith("android.service.games") == true) return

        val gameApps = repo.gameApps.value
        if (newPackage != null && GameDetectionUtils.isGame(context, newPackage, gameApps)) {
            // Switched directly between two games; onGameForeground handles the new one.
            return
        }
        if (pendingRestoreJob?.isActive == true) return

        val generation = sessionGeneration
        pendingRestoreJob = scope.launch {
            // Let the window exit transition settle before asking the shell what's on top.
            delay(EXIT_SETTLE_DELAY_MS)
            val gamePackage = activeGamePackage ?: oldPackage ?: return@launch
            if (isGameStillInFront(context, gamePackage, gameApps)) {
                Log.d(TAG, "Restore aborted: $gamePackage is still in the foreground")
                return@launch
            }
            // No other task can run between this check and endSession(): the dispatcher is
            // single-lane and nothing below suspends.
            if (generation != sessionGeneration || !isGameModeActive) return@launch
            endSession(context, repo)
        }
    }

    private suspend fun isGameStillInFront(context: Context, gamePackage: String, gameApps: Set<String>): Boolean {
        fun mentionsGame(output: String?) =
            !output.isNullOrBlank() && (output.contains(gamePackage) || gameApps.any { output.contains(it) })

        fun topResumed() = shell.exec("dumpsys activity activities | grep topResumedActivity", ShellUtils.COMMAND_TIMEOUT_SECONDS)?.stdout
        fun currentFocus() = shell.exec("dumpsys window | grep mCurrentFocus", ShellUtils.COMMAND_TIMEOUT_SECONDS)?.stdout

        var resumed = topResumed()
        var focus = if (mentionsGame(resumed)) null else currentFocus()
        if (mentionsGame(resumed) || mentionsGame(focus)) {
            // The window transition may still be finishing; look once more.
            delay(EXIT_RECHECK_DELAY_MS)
            resumed = topResumed()
            focus = currentFocus()
        }
        if (mentionsGame(resumed) || mentionsGame(focus)) return true
        return isAppInForeground(context, gamePackage)
    }

    private fun isAppInForeground(context: Context, packageName: String): Boolean {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val processes = am?.runningAppProcesses ?: return false
            processes.any {
                it.processName == packageName &&
                    it.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check process importance for $packageName", e)
            false
        }
    }

    fun restoreGameMode(context: Context, gamePackage: String, repo: SettingsRepository) {
        val appContext = context.applicationContext
        scope.launch {
            if (!isGameModeActive) return@launch
            Log.d(TAG, "Restore requested for $gamePackage")
            endSession(appContext, repo)
        }
    }

    private fun endSession(context: Context, repo: SettingsRepository) {
        Log.d(TAG, "Exiting Game Mode for $activeGamePackage")
        isGameModeActive = false
        activeGamePackage = null
        pendingRestoreJob = null
        GameBoosterAccessibilityService.instance?.resetLastPackage()
        AppDetectionService.instance?.resetLastPackage()

        releaseWakeLock()
        ContextCompat.getMainExecutor(context).execute {
            GameOverlayManager.hide()
        }

        restoreEverything(context, includeInterruptionPolicy = true)

        if (repo.isGameModeToastEnabled.value) {
            showToast(context, R.string.game_mode_toast_deactivated)
        }
    }

    /** Undoes every change recorded in the journal. Entries stay recorded if the shell is unavailable. */
    private fun restoreEverything(context: Context, includeInterruptionPolicy: Boolean) {
        if (includeInterruptionPolicy && DNDManager.hasActiveSnapshot(context)) {
            try {
                DNDManager.restoreInterruptionPolicy(context)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restore DND interruption policy", e)
            }
        }
        setWifiLocksHeld(context, false)
        setBatteryGuardRegistered(context, false)
        resetGameInterventions(context, except = null)
        syncSuspendedApps(context, emptySet())
        syncSuspendedServices(context, emptySet())
        setDisplayModeLock(context, locked = false, rate = 0)
        setIpReachDisconnectDisabled(context, false)
        setAutoSyncPaused(context, false)
        restoreSettings(context, keys = null)
        isBackGestureLocked = false
    }

    // --- Journaled building blocks (call only from [scope]) ---

    private fun runBatch(commands: List<String>, timeoutSeconds: Long = BATCH_TIMEOUT_SECONDS): Boolean {
        if (commands.isEmpty()) return true
        return shell.exec(commands.joinToString("; "), timeoutSeconds) != null
    }

    /** Current values of [keys] (null = unset), or null if they couldn't be read. */
    private fun readSettings(keys: Collection<SettingKey>): Map<SettingKey, String?>? {
        val ordered = keys.distinct()
        if (ordered.isEmpty()) return emptyMap()
        val result = shell.exec(SettingsCommands.readCommand(ordered), ShellUtils.COMMAND_TIMEOUT_SECONDS) ?: return null
        return SettingsCommands.parseReadOutput(ordered, result.stdout)
    }

    /**
     * Sets [desired] values, journaling each setting's original value before it is first
     * changed. Nothing is changed if the current values can't be read.
     */
    private fun applySettings(
        context: Context,
        desired: Map<SettingKey, String>,
        extraCommands: List<String> = emptyList(),
    ) {
        if (desired.isEmpty() && extraCommands.isEmpty()) return
        val current = readSettings(desired.keys)
        if (current == null) {
            Log.w(TAG, "Could not read current settings; leaving ${desired.keys} unchanged")
            return
        }
        val journal = journal(context)
        val changes = desired.filter { (key, value) -> current[key] != value }
        changes.keys.forEach { key -> journal.recordOriginalIfAbsent(key, current[key]) }
        runBatch(changes.flatMap { (key, value) -> SettingsCommands.writeCommands(key, value) } + extraCommands)
    }

    /** Puts back the original value of each of [keys] Game Mode changed (all of them when null). */
    private fun restoreSettings(context: Context, keys: Collection<SettingKey>?) {
        val journal = journal(context)
        val recorded = journal.recordedSettings()
        val originals = if (keys == null) recorded else recorded.filterKeys { it in keys }
        if (originals.isEmpty()) return
        if (runBatch(SettingsCommands.restoreCommands(originals))) {
            journal.forgetSettings(originals.keys)
        } else {
            Log.w(TAG, "Could not restore ${originals.keys}; will retry on next start")
        }
    }

    private fun setTweak(context: Context, enabled: Boolean, values: Map<SettingKey, String>) {
        if (enabled) applySettings(context, values) else restoreSettings(context, values.keys)
    }

    private fun setRefreshRateLock(context: Context, locked: Boolean) {
        val rate = RefreshRateUtils.highestRefreshRate(context)
        setTweak(context, locked, refreshRateLock(rate))
        setDisplayModeLock(context, locked, rate)
    }

    private fun setDisplayModeLock(context: Context, locked: Boolean, rate: Int) {
        val journal = journal(context)
        if (locked) {
            journal.setFlag(JournalFlag.DISPLAY_MODE_LOCKED, true)
            runBatch(listOf(RefreshRateUtils.lockPreferredDisplayModeCommand(context, rate)))
        } else if (journal.isFlagSet(JournalFlag.DISPLAY_MODE_LOCKED)) {
            if (runBatch(listOf(RefreshRateUtils.CLEAR_PREFERRED_DISPLAY_MODE_COMMAND))) {
                journal.setFlag(JournalFlag.DISPLAY_MODE_LOCKED, false)
            }
        }
    }

    private fun suspendAppCommand(packageName: String): String {
        val q = shellQuote(packageName)
        return "cmd package suspend --user 0 $q && am force-stop $q"
    }

    private fun unsuspendAppCommand(packageName: String): String {
        val q = shellQuote(packageName)
        return "cmd package unsuspend --user 0 $q && cmd package unstop --user 0 $q"
    }

    /** Makes the set of apps Game Mode has suspended exactly [wanted]. */
    private fun syncSuspendedApps(context: Context, wanted: Set<String>) {
        val journal = journal(context)
        val suspended = journal.packages(JournalPackageSet.SUSPENDED_APPS)
        val toRelease = suspended - wanted
        val toSuspend = wanted - suspended
        if (toRelease.isNotEmpty() && runBatch(toRelease.map(::unsuspendAppCommand))) {
            journal.removePackages(JournalPackageSet.SUSPENDED_APPS, toRelease)
        }
        if (toSuspend.isNotEmpty()) {
            journal.addPackages(JournalPackageSet.SUSPENDED_APPS, toSuspend)
            runBatch(toSuspend.map(::suspendAppCommand))
            Log.d(TAG, "Suspended ${toSuspend.size} user background apps: $toSuspend")
        }
    }

    private val suspendableServices = systemServiceRules.filter { it.canSuspend }.map { it.key }.toSet()

    /** Makes the set of system services Game Mode has disabled exactly [requested] (suspendable ones only). */
    private fun syncSuspendedServices(context: Context, requested: Set<String>) {
        val wanted = requested intersect suspendableServices
        val journal = journal(context)
        val suspended = journal.packages(JournalPackageSet.SUSPENDED_SERVICES)
        val toRelease = suspended - wanted
        val toSuspend = wanted - suspended
        if (toRelease.isNotEmpty() && runBatch(buildSystemServiceCommands(toRelease, suspend = false))) {
            journal.removePackages(JournalPackageSet.SUSPENDED_SERVICES, toRelease)
        }
        if (toSuspend.isNotEmpty()) {
            journal.addPackages(JournalPackageSet.SUSPENDED_SERVICES, toSuspend)
            runBatch(buildSystemServiceCommands(toSuspend, suspend = true))
        }
    }

    private fun applyGameInterventionNow(context: Context, packageName: String, mode: Int, fps: Int) {
        journal(context).addPackages(JournalPackageSet.GAME_INTERVENTIONS, listOf(packageName))
        runBatch(listOf(gameInterventionCommand(packageName, mode, fps)))
    }

    private fun resetGameInterventions(context: Context, except: String?) {
        val journal = journal(context)
        val packages = journal.packages(JournalPackageSet.GAME_INTERVENTIONS) - setOfNotNull(except)
        if (packages.isEmpty()) return
        val commands = packages.map { pkg ->
            val q = shellQuote(pkg)
            "cmd game reset $q && cmd game mode standard $q"
        }
        if (runBatch(commands)) {
            journal.removePackages(JournalPackageSet.GAME_INTERVENTIONS, packages)
        }
    }

    private fun setIpReachDisconnectDisabled(context: Context, disabled: Boolean) {
        val journal = journal(context)
        if (disabled) {
            journal.setFlag(JournalFlag.IP_REACH_DISCONNECT_DISABLED, true)
            runBatch(listOf("cmd wifi set-ipreach-disconnect disabled"))
        } else if (journal.isFlagSet(JournalFlag.IP_REACH_DISCONNECT_DISABLED)) {
            if (runBatch(listOf("cmd wifi set-ipreach-disconnect enabled"))) {
                journal.setFlag(JournalFlag.IP_REACH_DISCONNECT_DISABLED, false)
            }
        }
    }

    private fun setAutoSyncPaused(context: Context, paused: Boolean) {
        val journal = journal(context)
        if (paused) {
            val syncEnabled = runCatching { ContentResolver.getMasterSyncAutomatically() }.getOrDefault(false)
            if (syncEnabled) {
                journal.setFlag(JournalFlag.AUTO_SYNC_PAUSED, true)
                runCatching { ContentResolver.setMasterSyncAutomatically(false) }
                    .onFailure { Log.w(TAG, "Failed to pause auto-sync", it) }
            }
        } else if (journal.isFlagSet(JournalFlag.AUTO_SYNC_PAUSED)) {
            runCatching { ContentResolver.setMasterSyncAutomatically(true) }
                .onSuccess {
                    journal.setFlag(JournalFlag.AUTO_SYNC_PAUSED, false)
                    Log.d(TAG, "Master auto-sync restored")
                }
                .onFailure { Log.w(TAG, "Failed to restore auto-sync", it) }
        }
    }

    // --- In-memory resources (released automatically if the process dies) ---

    private fun acquireWakeLock(context: Context) {
        if (gameWakeLock != null) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        runCatching {
            @Suppress("DEPRECATION")
            gameWakeLock = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                "pixelgamebooster:game_mode_wake_lock",
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            Log.d(TAG, "Acquired game mode screen wake lock")
        }
    }

    private fun releaseWakeLock() {
        gameWakeLock?.let { lock ->
            runCatching {
                if (lock.isHeld) {
                    lock.release()
                    Log.d(TAG, "Released game mode screen wake lock")
                }
            }
        }
        gameWakeLock = null
    }

    private fun setWifiLocksHeld(context: Context, held: Boolean) {
        if (held) {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            runCatching {
                if (wifiHighPerfLock == null) {
                    @Suppress("DEPRECATION")
                    wifiHighPerfLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PixelGameBooster:HighPerf").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
                if (wifiLowLatencyLock == null) {
                    wifiLowLatencyLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PixelGameBooster:LowLatency").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }
            }.onFailure { Log.e(TAG, "Failed to acquire Wi-Fi locks", it) }
        } else {
            listOfNotNull(wifiHighPerfLock, wifiLowLatencyLock).forEach { lock ->
                runCatching { if (lock.isHeld) lock.release() }
            }
            wifiHighPerfLock = null
            wifiLowLatencyLock = null
        }
    }

    /** Keeps Battery Saver off for the session and warns when the battery runs low. */
    private fun setBatteryGuardRegistered(context: Context, registered: Boolean) {
        if (!registered) {
            batterySaverReceiver?.let { receiver ->
                runCatching { context.unregisterReceiver(receiver) }
            }
            batterySaverReceiver = null
            return
        }
        if (batterySaverReceiver != null) return

        notifiedBattery20 = false
        notifiedBattery10 = false
        notifiedBattery5 = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (!isGameModeActive) return
                when (intent?.action) {
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        if (pm?.isPowerSaveMode == true) {
                            scope.launch {
                                runBatch(SettingsCommands.writeCommands(SettingsCommands.LOW_POWER, "0"))
                            }
                        }
                    }
                    Intent.ACTION_BATTERY_CHANGED -> onBatteryChanged(context, intent)
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        runCatching {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            batterySaverReceiver = receiver
        }.onFailure { Log.e(TAG, "Failed to register battery saver guard", it) }
    }

    private fun onBatteryChanged(context: Context, intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        if (isCharging) {
            notifiedBattery20 = false
            notifiedBattery10 = false
            notifiedBattery5 = false
            return
        }
        if (level < 0 || scale <= 0) return
        val pct = (level * 100) / scale
        when {
            pct > 20 -> {
                notifiedBattery20 = false
                notifiedBattery10 = false
                notifiedBattery5 = false
            }
            pct in 11..20 && !notifiedBattery20 -> {
                notifiedBattery20 = true
                showToast(context, R.string.game_mode_battery_low_20)
            }
            pct in 6..10 && !notifiedBattery10 -> {
                notifiedBattery10 = true
                showToast(context, R.string.game_mode_battery_low_10)
            }
            pct in 1..5 && !notifiedBattery5 -> {
                notifiedBattery5 = true
                showToast(context, R.string.game_mode_battery_low_5)
            }
        }
    }

    private fun showToast(context: Context, @StringRes text: Int) {
        ContextCompat.getMainExecutor(context).execute {
            Toast.makeText(context, context.getString(text), Toast.LENGTH_SHORT).show()
        }
    }

    // --- Live controls (in-game overlay and settings screens) ---

    private fun launchWithAppContext(context: Context, block: (Context) -> Unit) {
        val appContext = context.applicationContext
        scope.launch { block(appContext) }
    }

    fun isBackGestureSystemLocked(context: Context): Boolean {
        if (isBackGestureLocked) return true
        val left = runCatching {
            Settings.Secure.getString(context.contentResolver, SettingsCommands.BACK_GESTURE_INSET_LEFT.name)
        }.getOrNull()
        val right = runCatching {
            Settings.Secure.getString(context.contentResolver, SettingsCommands.BACK_GESTURE_INSET_RIGHT.name)
        }.getOrNull()
        return left == "-1" || right == "-1"
    }

    fun setBackGestureLock(context: Context, locked: Boolean) {
        isBackGestureLocked = locked
        launchWithAppContext(context) { setTweak(it, locked, BACK_GESTURE_OFF) }
    }

    fun setRefreshRateLockLive(context: Context, locked: Boolean) =
        launchWithAppContext(context) { setRefreshRateLock(it, locked) }

    fun setQuickTapLockLive(context: Context, locked: Boolean) =
        launchWithAppContext(context) { setTweak(it, locked, QUICK_TAP_OFF) }

    fun setAutoBrightnessLockLive(context: Context, locked: Boolean) =
        launchWithAppContext(context) { setTweak(it, locked, AUTO_BRIGHTNESS_OFF) }

    /**
     * Records the brightness mode before the in-game slider switches it to manual, so the
     * user's auto-brightness preference comes back when the session ends.
     */
    fun recordBrightnessModeBeforeOverride(context: Context) {
        if (!isGameModeActive) return
        val journal = journal(context)
        if (journal.hasSetting(BRIGHTNESS_MODE)) return
        val current = runCatching {
            Settings.System.getString(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        }.getOrElse { return }
        journal.recordOriginalIfAbsent(BRIGHTNESS_MODE, current)
    }

    fun applyGameIntervention(context: Context, packageName: String, mode: Int, fps: Int = 0) =
        launchWithAppContext(context) { applyGameInterventionNow(it, packageName, mode, fps) }

    fun purgeRamNow(context: Context) {
        launchWithAppContext(context) { runBatch(listOf("am kill-all")) }
        showToast(context.applicationContext, R.string.overlay_tile_boost_ram_toast)
    }

    fun setCachedFreezerLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) { setTweak(it, enabled, CACHED_FREEZER_ON) }

    fun setWifiLowLatencyLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) {
            setWifiLocksHeld(it, enabled)
            setTweak(it, enabled, WIFI_LOW_LATENCY)
        }

    fun setWifiSuppressScansLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) { setTweak(it, enabled, WIFI_SCANS_OFF) }

    fun setWifiLockSufficiencyLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) {
            if (enabled) {
                applySettings(it, WIFI_NETWORK_SWITCHING_OFF, listOf(NETWORK_SELECTION_LOCK_COMMAND))
            } else {
                restoreSettings(it, WIFI_NETWORK_SWITCHING_OFF.keys)
            }
        }

    fun setWifiPreventArpLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) { setIpReachDisconnectDisabled(it, enabled) }

    fun setPrivateDnsBypassLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) { setTweak(it, enabled, PRIVATE_DNS_OFF) }

    fun setPauseAutoSyncLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) { setAutoSyncPaused(it, enabled) }

    fun setBlockBatterySaverLive(context: Context, enabled: Boolean) =
        launchWithAppContext(context) {
            setTweak(it, enabled, BATTERY_SAVER_OFF)
            setBatteryGuardRegistered(it, enabled)
        }

    fun setAppSuspensionLive(
        context: Context,
        gamePackage: String,
        apps: Set<String>,
        services: Set<String>,
        suspended: Boolean,
    ) = launchWithAppContext(context) {
        if (suspended) {
            syncSuspendedApps(it, apps - gamePackage)
            syncSuspendedServices(it, services)
        } else {
            syncSuspendedApps(it, emptySet())
            syncSuspendedServices(it, emptySet())
        }
    }
}
