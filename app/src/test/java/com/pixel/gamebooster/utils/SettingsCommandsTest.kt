package com.pixel.gamebooster.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsCommandsTest {

    private val dnsMode = SettingKey(SettingsNamespace.GLOBAL, "private_dns_mode")
    private val brightnessMode = SettingKey(SettingsNamespace.SYSTEM, "screen_brightness_mode")

    @Test
    fun readCommandRoundTripsThroughShell() {
        val shell = FakeShell(mutableMapOf("global/private_dns_mode" to "hostname"))
        val keys = listOf(dnsMode, brightnessMode)

        val output = shell.exec(SettingsCommands.readCommand(keys), 10)?.stdout.orEmpty()

        assertEquals(
            mapOf(dnsMode to "hostname", brightnessMode to null),
            SettingsCommands.parseReadOutput(keys, output),
        )
    }

    @Test
    fun parseReadOutputRejectsMissingLines() {
        assertNull(SettingsCommands.parseReadOutput(listOf(dnsMode, brightnessMode), "#off\n"))
    }

    @Test
    fun unsetOriginalIsDeletedAndValuesAreQuoted() {
        val commands = SettingsCommands.restoreCommands(
            mapOf(dnsMode to "it's", brightnessMode to null),
        )

        assertEquals(
            listOf(
                "settings put global private_dns_mode 'it'\\''s'",
                "settings delete system screen_brightness_mode",
            ),
            commands,
        )
    }

    @Test
    fun disabledBackGestureIsNeverRestored() {
        val commands = SettingsCommands.restoreCommands(
            mapOf(SettingsCommands.BACK_GESTURE_INSET_LEFT to "-1"),
        )

        assertEquals(listOf("settings delete secure back_gesture_inset_scale_left"), commands)
    }

    @Test
    fun cachedServiceStateIsPokedAfterWrite() {
        assertEquals(
            listOf(
                "settings put global wifi_scan_always_enabled '0'",
                "cmd wifi set-scan-always-available disabled",
            ),
            SettingsCommands.writeCommands(SettingsCommands.WIFI_SCAN_ALWAYS_AVAILABLE, "0"),
        )
        assertEquals(
            listOf("settings put global low_power '1'", "cmd power set-mode 1"),
            SettingsCommands.writeCommands(SettingsCommands.LOW_POWER, "1"),
        )
    }
}
