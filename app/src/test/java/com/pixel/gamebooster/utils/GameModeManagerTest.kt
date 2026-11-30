package com.pixel.gamebooster.utils

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pixel.gamebooster.SettingsRepositoryTest.FakeSharedPreferences
import com.pixel.gamebooster.data.repository.SettingsRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GameModeManagerTest {

    private val gameA = "com.example.game.a"
    private val gameB = "com.example.game.b"

    private lateinit var context: Context
    private lateinit var scheduler: TestCoroutineScheduler
    private lateinit var shell: FakeShell
    private lateinit var repo: SettingsRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        scheduler = TestCoroutineScheduler()
        shell = FakeShell()
        GameModeManager.resetForTesting(shell, StandardTestDispatcher(scheduler))

        repo = SettingsRepository(FakeSharedPreferences())
        repo.addGames(listOf(gameA, gameB))
        repo.setOverlayEnabled(false)
        repo.setGameModeToastEnabled(false)
        repo.setSuspendedServices(emptySet())
    }

    private fun enter(game: String) {
        GameModeManager.onGameForeground(context, game, repo)
        scheduler.advanceUntilIdle()
    }

    private fun endSession() {
        GameModeManager.restoreGameMode(context, GameModeManager.activeGamePackage ?: gameA, repo)
        scheduler.advanceUntilIdle()
    }

    private fun setting(id: String): String? = shell.settings[id]

    @Test
    fun autoBrightnessIsTurnedOffForTheSessionAndBackOnAfter() {
        shell.settings["system/screen_brightness_mode"] = "1"

        enter(gameA)
        assertTrue(GameModeManager.isGameModeActive)
        assertEquals("0", setting("system/screen_brightness_mode"))

        endSession()
        assertFalse(GameModeManager.isGameModeActive)
        assertEquals("1", setting("system/screen_brightness_mode"))
    }

    @Test
    fun manualBrightnessStaysManualAfterSession() {
        shell.settings["system/screen_brightness_mode"] = "0"

        enter(gameA)
        endSession()

        assertEquals("0", setting("system/screen_brightness_mode"))
    }

    @Test
    fun privateDnsSwitchedOffByUserStaysOff() {
        // Android keeps the hostname after the user switches Private DNS off.
        shell.settings["global/private_dns_mode"] = "off"
        shell.settings["global/private_dns_specifier"] = "dns.example.com"

        enter(gameA)
        endSession()

        assertEquals("off", setting("global/private_dns_mode"))
        assertEquals("dns.example.com", setting("global/private_dns_specifier"))
    }

    @Test
    fun privateDnsIsRestoredToTheUsersMode() {
        shell.settings["global/private_dns_mode"] = "opportunistic"

        enter(gameA)
        assertEquals("off", setting("global/private_dns_mode"))

        endSession()
        assertEquals("opportunistic", setting("global/private_dns_mode"))
    }

    @Test
    fun settingsThatWereUnsetAreDeletedAgain() {
        enter(gameA)
        assertEquals("0", setting("global/wifi_power_save"))

        endSession()
        assertNull(setting("global/wifi_power_save"))
        assertNull(setting("global/min_refresh_rate"))
    }

    @Test
    fun refreshRateIsLeftAloneWhenProfileDoesNotLockIt() {
        repo.setLockRefreshRate(false)
        shell.settings["system/peak_refresh_rate"] = "60"

        enter(gameA)
        endSession()

        assertEquals("60", setting("system/peak_refresh_rate"))
        assertTrue(shell.commandsStartingWith("cmd display").isEmpty())
    }

    @Test
    fun refreshRateLockIsUndoneIncludingDisplayMode() {
        shell.settings["system/min_refresh_rate"] = "60"

        enter(gameA)
        val locked = setting("system/min_refresh_rate")
        assertEquals(locked, setting("system/peak_refresh_rate"))
        assertEquals(1, shell.commandsStartingWith("cmd display set-user-preferred-display-mode").size)

        endSession()
        assertEquals("60", setting("system/min_refresh_rate"))
        assertNull(setting("system/peak_refresh_rate"))
        assertEquals(1, shell.commandsStartingWith("cmd display clear-user-preferred-display-mode").size)
    }

    @Test
    fun wifiScanningStaysOffIfItWasOff() {
        shell.settings["global/wifi_scan_always_enabled"] = "0"

        enter(gameA)
        endSession()

        assertEquals("0", setting("global/wifi_scan_always_enabled"))
        assertTrue(shell.commandsStartingWith("cmd wifi set-scan-always-available enabled").isEmpty())
    }

    @Test
    fun wifiScanningIsReenabledIfItWasOn() {
        shell.settings["global/wifi_scan_always_enabled"] = "1"

        enter(gameA)
        assertEquals("0", setting("global/wifi_scan_always_enabled"))

        endSession()
        assertEquals("1", setting("global/wifi_scan_always_enabled"))
        assertEquals(1, shell.commandsStartingWith("cmd wifi set-scan-always-available enabled").size)
    }

    @Test
    fun switchingGamesReleasesWhatTheNewGameDoesNotUse() {
        repo.setSuspendedApps(setOf("com.example.chat", "com.example.music"))
        enter(gameA)

        repo.setSuspendedApps(setOf("com.example.music"))
        repo.setDisablePrivateDns(false)
        shell.commands.clear()
        enter(gameB)

        assertEquals(gameB, GameModeManager.activeGamePackage)
        assertEquals(1, shell.commandsStartingWith("cmd package unsuspend --user 0 'com.example.chat'").size)
        assertTrue(shell.commandsStartingWith("cmd package suspend").isEmpty())
        assertEquals(1, shell.commandsStartingWith("cmd game reset '$gameA'").size)
        assertNull("Private DNS restored for game B", setting("global/private_dns_mode"))
        assertEquals(
            setOf("com.example.music"),
            GameModeManager.journal(context).packages(JournalPackageSet.SUSPENDED_APPS),
        )

        endSession()
        assertEquals(1, shell.commandsStartingWith("cmd package unsuspend --user 0 'com.example.music'").size)
        assertEquals(1, shell.commandsStartingWith("cmd game reset '$gameB'").size)
    }

    @Test
    fun switchingGamesKeepsTheOriginalValues() {
        shell.settings["system/screen_brightness_mode"] = "1"
        shell.settings["global/private_dns_mode"] = "hostname"

        enter(gameA)
        enter(gameB)
        endSession()

        assertEquals("1", setting("system/screen_brightness_mode"))
        assertEquals("hostname", setting("global/private_dns_mode"))
    }

    @Test
    fun reenteringWhileRestoringDoesNotRecordBoostedValuesAsOriginal() {
        shell.settings["global/private_dns_mode"] = "hostname"
        enter(gameA)

        // Leave and come straight back before anything has run.
        GameModeManager.restoreGameMode(context, gameA, repo)
        GameModeManager.onGameForeground(context, gameA, repo)
        scheduler.advanceUntilIdle()
        assertTrue(GameModeManager.isGameModeActive)
        assertEquals("off", setting("global/private_dns_mode"))

        endSession()
        assertEquals("hostname", setting("global/private_dns_mode"))
    }

    @Test
    fun leavingTheGameEndsTheSessionAfterTheExitCheck() {
        shell.settings["global/private_dns_mode"] = "hostname"
        enter(gameA)

        GameModeManager.onGameBackground(context, gameA, "com.example.launcher", repo)
        scheduler.advanceUntilIdle()

        assertFalse(GameModeManager.isGameModeActive)
        assertEquals("hostname", setting("global/private_dns_mode"))
    }

    @Test
    fun returningBeforeTheExitCheckKeepsTheSession() {
        enter(gameA)

        GameModeManager.onGameBackground(context, gameA, "com.example.launcher", repo)
        scheduler.advanceTimeBy(100)
        scheduler.runCurrent()
        GameModeManager.onGameForeground(context, gameA, repo)
        scheduler.advanceUntilIdle()

        assertTrue(GameModeManager.isGameModeActive)
        assertEquals("off", setting("global/private_dns_mode"))
    }

    @Test
    fun leftoverChangesAreRestoredAfterProcessDeath() {
        shell.settings["system/screen_brightness_mode"] = "1"
        repo.setSuspendedApps(setOf("com.example.chat"))
        enter(gameA)

        // The process dies mid-game: in-memory state is gone, the journal on disk is not.
        GameModeManager.resetForTesting(shell, StandardTestDispatcher(scheduler))
        shell.commands.clear()
        GameModeManager.init(context)
        scheduler.advanceUntilIdle()

        assertEquals("1", setting("system/screen_brightness_mode"))
        assertNull(setting("global/private_dns_mode"))
        assertEquals(1, shell.commandsStartingWith("cmd package unsuspend --user 0 'com.example.chat'").size)
        assertEquals(1, shell.commandsStartingWith("cmd game reset '$gameA'").size)
        assertTrue(GameModeManager.journal(context).isEmpty())
    }

    @Test
    fun changesAreKeptForLaterWhenShizukuIsUnavailableAtRestore() {
        shell.settings["global/private_dns_mode"] = "hostname"
        enter(gameA)

        shell.available = false
        endSession()
        assertEquals("off", setting("global/private_dns_mode"))
        assertFalse(GameModeManager.journal(context).isEmpty())

        shell.available = true
        GameModeManager.init(context)
        scheduler.advanceUntilIdle()
        assertEquals("hostname", setting("global/private_dns_mode"))
        assertTrue(GameModeManager.journal(context).isEmpty())
    }

    @Test
    fun nothingIsChangedWhenCurrentValuesCannotBeRead() {
        shell.available = false
        enter(gameA)

        assertTrue(GameModeManager.journal(context).recordedSettings().isEmpty())
    }

    @Test
    fun backGestureLockIsUndoneToTheUsersInsets() {
        shell.settings["secure/back_gesture_inset_scale_left"] = "1.0"

        GameModeManager.setBackGestureLock(context, true)
        scheduler.advanceUntilIdle()
        assertTrue(GameModeManager.isBackGestureLocked)
        assertEquals("-1", setting("secure/back_gesture_inset_scale_left"))
        assertEquals("-1", setting("secure/back_gesture_inset_scale_right"))

        GameModeManager.setBackGestureLock(context, false)
        scheduler.advanceUntilIdle()
        assertFalse(GameModeManager.isBackGestureLocked)
        assertEquals("1.0", setting("secure/back_gesture_inset_scale_left"))
        assertNull(setting("secure/back_gesture_inset_scale_right"))
    }

    @Test
    fun backGestureStuckDisabledByAnOlderVersionIsRecovered() {
        shell.settings["secure/back_gesture_inset_scale_left"] = "-1"
        shell.settings["secure/back_gesture_inset_scale_right"] = "-1"

        GameModeManager.init(context)
        scheduler.advanceUntilIdle()

        assertNull(setting("secure/back_gesture_inset_scale_left"))
        assertNull(setting("secure/back_gesture_inset_scale_right"))
    }

    @Test
    fun legacySnapshotFromOlderVersionIsRestored() {
        shell.settings["system/screen_brightness_mode"] = "0"
        context.getSharedPreferences("pixel_game_booster_system_snapshot", Context.MODE_PRIVATE).edit()
            .putBoolean("auto_brightness_disabled", true)
            .putInt("auto_brightness_prev", 1)
            .putStringSet("suspended_apps_snapshot", setOf("com.example.chat"))
            .commit()

        GameModeManager.init(context)
        scheduler.advanceUntilIdle()

        assertEquals("1", setting("system/screen_brightness_mode"))
        assertEquals(1, shell.commandsStartingWith("cmd package unsuspend --user 0 'com.example.chat'").size)
        assertTrue(
            context.getSharedPreferences("pixel_game_booster_system_snapshot", Context.MODE_PRIVATE).all.isEmpty(),
        )
    }

    @Test
    fun settingsIntelligenceIsNeverDisabled() {
        GameModeManager.setAppSuspensionLive(
            context,
            gameA,
            apps = emptySet(),
            services = setOf("com.google.android.settings.intelligence", "com.google.android.aicore"),
            suspended = true,
        )
        scheduler.advanceUntilIdle()

        assertEquals(1, shell.commandsStartingWith("pm disable-user --user 0 com.google.android.aicore").size)
        assertTrue(shell.commands.none { it.contains("disable-user --user 0 com.google.android.settings.intelligence") })
        assertEquals(
            setOf("com.google.android.aicore"),
            GameModeManager.journal(context).packages(JournalPackageSet.SUSPENDED_SERVICES),
        )
    }

    @Test
    fun settingsIntelligenceLeftDisabledByAnOlderSessionIsReenabled() {
        GameModeManager.journal(context).addPackages(
            JournalPackageSet.SUSPENDED_SERVICES,
            listOf("com.google.android.settings.intelligence"),
        )

        GameModeManager.init(context)
        scheduler.advanceUntilIdle()

        assertEquals(1, shell.commandsStartingWith("pm enable com.google.android.settings.intelligence").size)
        assertTrue(GameModeManager.journal(context).isEmpty())
    }

    @Test
    fun overlayToggleRestoresQuickTapToItsOriginalValue() {
        shell.settings["secure/columbus_enabled"] = "1"
        enter(gameA)
        assertEquals("0", setting("secure/columbus_enabled"))

        GameModeManager.setQuickTapLockLive(context, false)
        scheduler.advanceUntilIdle()
        assertEquals("1", setting("secure/columbus_enabled"))

        GameModeManager.setQuickTapLockLive(context, true)
        scheduler.advanceUntilIdle()
        endSession()
        assertEquals("1", setting("secure/columbus_enabled"))
    }
}
