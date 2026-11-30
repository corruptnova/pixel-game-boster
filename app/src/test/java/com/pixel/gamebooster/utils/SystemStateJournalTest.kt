package com.pixel.gamebooster.utils

import com.pixel.gamebooster.SettingsRepositoryTest.FakeSharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SystemStateJournalTest {

    private val dnsMode = SettingKey(SettingsNamespace.GLOBAL, "private_dns_mode")
    private val wifiPowerSave = SettingKey(SettingsNamespace.GLOBAL, "wifi_power_save")

    private lateinit var prefs: FakeSharedPreferences
    private lateinit var journal: SystemStateJournal

    @Before
    fun setUp() {
        prefs = FakeSharedPreferences()
        journal = SystemStateJournal(prefs)
    }

    @Test
    fun firstRecordedOriginalWins() {
        assertTrue(journal.recordOriginalIfAbsent(dnsMode, "hostname"))
        assertFalse(journal.recordOriginalIfAbsent(dnsMode, "off"))

        assertEquals(mapOf(dnsMode to "hostname"), journal.recordedSettings())
    }

    @Test
    fun unsetOriginalIsDistinguishedFromEmptyValue() {
        journal.recordOriginalIfAbsent(dnsMode, null)
        journal.recordOriginalIfAbsent(wifiPowerSave, "")

        assertEquals(mapOf(dnsMode to null, wifiPowerSave to ""), journal.recordedSettings())
    }

    @Test
    fun survivesBeingReopened() {
        journal.recordOriginalIfAbsent(dnsMode, "opportunistic")
        journal.addPackages(JournalPackageSet.SUSPENDED_APPS, listOf("com.example.chat"))
        journal.setFlag(JournalFlag.AUTO_SYNC_PAUSED, true)

        val reopened = SystemStateJournal(prefs)

        assertEquals(mapOf(dnsMode to "opportunistic"), reopened.recordedSettings())
        assertEquals(setOf("com.example.chat"), reopened.packages(JournalPackageSet.SUSPENDED_APPS))
        assertTrue(reopened.isFlagSet(JournalFlag.AUTO_SYNC_PAUSED))
    }

    @Test
    fun forgettingEverythingLeavesJournalEmpty() {
        journal.recordOriginalIfAbsent(dnsMode, "hostname")
        journal.addPackages(JournalPackageSet.GAME_INTERVENTIONS, listOf("com.example.game"))
        journal.setFlag(JournalFlag.DISPLAY_MODE_LOCKED, true)
        assertFalse(journal.isEmpty())

        journal.forgetSettings(listOf(dnsMode))
        journal.removePackages(JournalPackageSet.GAME_INTERVENTIONS, listOf("com.example.game"))
        journal.setFlag(JournalFlag.DISPLAY_MODE_LOCKED, false)

        assertTrue(journal.isEmpty())
    }
}
