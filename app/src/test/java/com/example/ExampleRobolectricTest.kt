package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Focus Lock", appName)
  }

  @Test
  fun `verify system packages are filtered`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    org.junit.Assert.assertTrue(com.example.util.ScreenTimeHelper.isIgnoredSystemPackage("com.google.android.permissioncontroller", context))
    org.junit.Assert.assertTrue(com.example.util.ScreenTimeHelper.isIgnoredSystemPackage("com.android.launcher", context))
    org.junit.Assert.assertTrue(com.example.util.ScreenTimeHelper.isIgnoredSystemPackage("com.android.launcher3", context))
    org.junit.Assert.assertTrue(com.example.util.ScreenTimeHelper.isIgnoredSystemPackage("com.android.systemui", context))
    org.junit.Assert.assertTrue(com.example.util.ScreenTimeHelper.isIgnoredSystemPackage("android", context))
    org.junit.Assert.assertTrue(com.example.util.ScreenTimeHelper.isIgnoredSystemPackage("com.google.android.inputmethod.latin", context))
    org.junit.Assert.assertTrue(com.example.util.ScreenTimeHelper.isIgnoredSystemPackage("com.example", context))
  }

  @Test
  fun `verify cross version backup json parsing`() {
    val sampleFutureOrLegacyJson = """
        {
          "version": 99,
          "unknownFutureField": { "nested": [1, 2, 3] },
          "blockedPackageNames": ["com.instagram.android", "com.zhiliaoapp.musically"],
          "blockedApps": [
            { "packageName": "com.google.android.youtube", "appName": "YouTube" }
          ],
          "appLimits": [
            { "packageName": "com.instagram.android", "limitMinutes": 30, "sessionMinutes": 10, "cooldownMinutes": 15 }
          ],
          "groups": [
            {
              "id": 1,
              "name": "Deep Work",
              "scheduleEnabled": true,
              "startHour": 22,
              "startMinute": 30,
              "endHour": 6,
              "endMinute": 15,
              "daysOfWeek": [1, 2, 3, 4, 5],
              "memberPackages": ["com.instagram.android"]
            }
          ],
          "websites": ["reddit.com", { "domainOrUrl": "x.com" }],
          "keywords": ["shorts", { "keyword": "spoiler", "caseSensitive": true }],
          "theme": {
            "baseThemeMode": "AMOLED",
            "secondaryPalette": "CYBER_VIOLET"
          }
        }
    """.trimIndent()

    val summary = com.example.data.backup.BackupManager.parseCrossVersionBackupSummary(sampleFutureOrLegacyJson)
    assertEquals(
        listOf("com.instagram.android", "com.zhiliaoapp.musically", "com.google.android.youtube"),
        summary.blockedPackageNames
    )
    assertEquals(1, summary.limitsCount)
    assertEquals(1, summary.groupsCount)
    assertEquals(2, summary.websitesCount)
    assertEquals(2, summary.keywordsCount)
    assertEquals("AMOLED", summary.baseThemeMode)
    assertEquals("CYBER_VIOLET", summary.secondaryPalette)
  }

  @Test
  fun `verify modular user_backups subcollection reconstruction`() {
    val uid = "test_firebase_uid_123"
    val modularDocs = mapOf(
        com.example.data.backup.BackupManager.DOC_BLOCKED_APPS to mapOf(
            "userId" to uid,
            "blockedApps" to listOf(
                mapOf("packageName" to "com.instagram.android", "appName" to "Instagram", "dateAdded" to 1000L)
            ),
            "blockedPackageNames" to listOf("com.instagram.android")
        ),
        com.example.data.backup.BackupManager.DOC_BLOCKED_SITES to mapOf(
            "userId" to uid,
            "blockedWebsites" to listOf(
                mapOf("id" to 1L, "domainOrUrl" to "reddit.com", "dateAdded" to 1000L)
            ),
            "blockedKeywords" to listOf(
                mapOf("id" to 1L, "keyword" to "shorts", "caseSensitive" to false, "dateAdded" to 1000L)
            )
        ),
        com.example.data.backup.BackupManager.DOC_APP_GROUPS to mapOf(
            "userId" to uid,
            "appGroups" to listOf(
                mapOf(
                    "id" to 1L,
                    "name" to "Focus Work",
                    "scheduleEnabled" to true,
                    "scheduleStart" to "09:00",
                    "scheduleEnd" to "17:00",
                    "daysOfWeek" to listOf(1, 2, 3, 4, 5),
                    "memberPackages" to listOf("com.instagram.android")
                )
            )
        ),
        com.example.data.backup.BackupManager.DOC_SCREEN_TIME_LIMITS to mapOf(
            "userId" to uid,
            "screenTimeLimits" to listOf(
                mapOf(
                    "packageName" to "com.instagram.android",
                    "dailyLimitMinutes" to 45,
                    "sessionLimitSeconds" to 600,
                    "cooldownSeconds" to 900
                )
            )
        )
    )

    val reconstructed = com.example.data.backup.BackupManager.reconstructStateMapFromModularDocs(modularDocs)
    @Suppress("UNCHECKED_CAST")
    val focusData = reconstructed["focus_lock_data"] as Map<String, Any?>
    assertEquals(1, (focusData["blockedApps"] as List<*>).size)
    assertEquals(1, (focusData["blockedWebsites"] as List<*>).size)
    assertEquals(1, (focusData["blockedKeywords"] as List<*>).size)
    assertEquals(1, (focusData["appGroups"] as List<*>).size)
    assertEquals(1, (focusData["screenTimeLimits"] as List<*>).size)
  }

  @Test
  fun `verify firebase initialization and default web client id`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val initialized = com.example.util.FirebaseInitializer.ensureInitialized(context)
    org.junit.Assert.assertTrue(initialized)
    val app = com.google.firebase.FirebaseApp.getInstance()
    assertEquals("focus-lock-a0d19", app.options.projectId)
    assertEquals("1:582909401822:android:f5c224c7be71cc455b804f", app.options.applicationId)
    assertEquals("582909401822", app.options.gcmSenderId)
    val webClientId = context.getString(R.string.default_web_client_id)
    org.junit.Assert.assertTrue(webClientId.startsWith("582909401822-"))
  }

  @Test
  fun `verify runtime app signing sha1 helper`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val sha1 = com.example.data.backup.BackupManager.getAppSigningSha1(context)
    org.junit.Assert.assertTrue(sha1.isNotBlank())
  }

  @Test
  fun `clock tamper protection is always enabled and zero false positives when auto time and tz are ON`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val originalTz = java.util.TimeZone.getDefault()
    try {
      var fakeWall = 1_750_000_000_000L
      var fakeElapsed = 10_000L
      com.example.util.TimeIntegrityManager.wallClockProvider = { fakeWall }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { fakeElapsed }

      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME_ZONE, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 10)

      com.example.util.TimeIntegrityManager.init(context)
      com.example.util.TimeIntegrityManager.setProtectionEnabled(false)
      org.junit.Assert.assertTrue(com.example.util.TimeIntegrityManager.isProtectionEnabled())

      // Even if wall clock shifts while AUTO_TIME=1 and AUTO_TIME_ZONE=1, never flag tamper
      fakeWall += 3_600_000L
      fakeElapsed += 5_000L
      val trusted = com.example.util.TimeIntegrityManager.getTrustedCurrentTimeMillis(context)
      assertEquals(fakeWall, trusted)
      org.junit.Assert.assertFalse(com.example.util.TimeIntegrityManager.isClockTampered(context))
    } finally {
      com.example.util.TimeIntegrityManager.wallClockProvider = { System.currentTimeMillis() }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { android.os.SystemClock.elapsedRealtime() }
      java.util.TimeZone.setDefault(originalTz)
    }
  }

  @Test
  fun `clock tamper blocks manual clock forward backward and timezone spoofing`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val originalTz = java.util.TimeZone.getDefault()
    try {
      java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Asia/Kolkata"))
      var fakeWall = 1_750_000_000_000L
      var fakeElapsed = 50_000L
      com.example.util.TimeIntegrityManager.wallClockProvider = { fakeWall }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { fakeElapsed }

      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME_ZONE, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 20)
      com.example.util.TimeIntegrityManager.init(context)
      com.example.util.TimeIntegrityManager.resetTamperFlag(context)

      // 1. User disables AUTO_TIME and sets clock backward by 3 hours
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 0)
      fakeElapsed += 10_000L // true elapsed time is +10s
      val expectedTrueTime = fakeWall + 10_000L
      fakeWall -= 3 * 60 * 60 * 1000L // user moves clock back 3 hours
      com.example.util.TimeIntegrityManager.onTimeChanged(context)

      org.junit.Assert.assertTrue(com.example.util.TimeIntegrityManager.isClockTampered(context))
      assertEquals(expectedTrueTime, com.example.util.TimeIntegrityManager.getTrustedCurrentTimeMillis(context))

      // 2. User disables AUTO_TIME_ZONE and switches timezone (even if AUTO_TIME=1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME_ZONE, 0)
      fakeWall = expectedTrueTime + 5_000L
      fakeElapsed += 5_000L
      java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Pacific/Honolulu"))
      com.example.util.TimeIntegrityManager.onTimeChanged(context)

      org.junit.Assert.assertTrue(com.example.util.TimeIntegrityManager.isClockTampered(context))
      // Frozen timezone remains Asia/Kolkata!
      assertEquals("Asia/Kolkata", com.example.util.TimeIntegrityManager.getTrueTimeZone(context).id)

      // 3. Re-enabling AUTO_TIME & AUTO_TIME_ZONE clears tamper flag automatically
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME_ZONE, 1)
      org.junit.Assert.assertFalse(com.example.util.TimeIntegrityManager.isClockTampered(context))
      assertEquals("Pacific/Honolulu", com.example.util.TimeIntegrityManager.getTrueTimeZone(context).id)
    } finally {
      com.example.util.TimeIntegrityManager.wallClockProvider = { System.currentTimeMillis() }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { android.os.SystemClock.elapsedRealtime() }
      java.util.TimeZone.setDefault(originalTz)
    }
  }

  @Test
  fun `clock tamper blocks turn off auto time plus reboot backward loophole`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val originalTz = java.util.TimeZone.getDefault()
    try {
      java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
      var fakeWall = 1_750_000_000_000L
      var fakeElapsed = 100_000L
      com.example.util.TimeIntegrityManager.wallClockProvider = { fakeWall }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { fakeElapsed }

      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME_ZONE, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 30)
      com.example.util.TimeIntegrityManager.init(context)
      com.example.util.TimeIntegrityManager.resetTamperFlag(context)
      val recordedHighWater = com.example.util.TimeIntegrityManager.getTrustedCurrentTimeMillis(context)

      // User turns OFF Auto-Time, sets clock back 1 day, and reboots phone (BOOT_COUNT increments, elapsed resets)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 0)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 31)
      fakeWall = recordedHighWater - 86_400_000L
      fakeElapsed = 2_000L
      com.example.util.TimeIntegrityManager.onBootCompleted(context)

      org.junit.Assert.assertTrue(com.example.util.TimeIntegrityManager.isClockTampered(context))
      assertEquals(recordedHighWater, com.example.util.TimeIntegrityManager.getTrustedCurrentTimeMillis(context))
    } finally {
      com.example.util.TimeIntegrityManager.wallClockProvider = { System.currentTimeMillis() }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { android.os.SystemClock.elapsedRealtime() }
      java.util.TimeZone.setDefault(originalTz)
    }
  }

  @Test
  fun `killswitch schedules support overnight overlap tamper resistance and 90m break persistence`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val originalTz = java.util.TimeZone.getDefault()
    try {
      java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
      val tz = java.util.TimeZone.getTimeZone("UTC")
      val cal = java.util.Calendar.getInstance(tz).apply {
        set(2026, java.util.Calendar.DECEMBER, 11, 22, 35, 0) // Friday 22:35 UTC
        set(java.util.Calendar.MILLISECOND, 0)
      }
      var fakeWall = cal.timeInMillis
      var fakeElapsed = 50_000L

      com.example.util.TimeIntegrityManager.wallClockProvider = { fakeWall }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { fakeElapsed }
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME_ZONE, 1)
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 40)
      com.example.util.TimeIntegrityManager.init(context)
      com.example.util.TimeIntegrityManager.resetTamperFlag(context)

      // Clear prior Killswitch state
      context.getSharedPreferences(com.example.util.KillswitchManager.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
      com.example.util.KillswitchManager.init(context)

      val nightSchedule = com.example.util.KillswitchSchedule(
        id = 0L,
        name = "Overnight Lockdown",
        startHour = 22,
        startMinute = 30,
        endHour = 6,
        endMinute = 30,
        daysOfWeek = setOf(java.util.Calendar.FRIDAY),
        isEnabled = true
      )

      // Serialization round-trip via real org.json
      val json = com.example.util.KillswitchManager.serializeSchedules(listOf(nightSchedule.copy(id = 77L)))
      val parsed = com.example.util.KillswitchManager.parseSchedules(json)
      assertEquals(1, parsed.size)
      assertEquals("Overnight Lockdown", parsed.first().name)

      // 1. Save overnight schedule -> should immediately engage at Friday 22:35 UTC until Saturday 06:30 UTC
      com.example.util.KillswitchManager.saveSchedule(context, nightSchedule)
      org.junit.Assert.assertTrue(com.example.util.KillswitchManager.isKillswitchActive(context))

      val sat0630 = (cal.clone() as java.util.Calendar).apply {
        add(java.util.Calendar.DAY_OF_YEAR, 1)
        set(java.util.Calendar.HOUR_OF_DAY, 6)
        set(java.util.Calendar.MINUTE, 30)
      }.timeInMillis
      assertEquals(sat0630, com.example.util.KillswitchManager.getKillswitchEndTime())

      // 2. Overlap protection: start manual 30-min Killswitch (ends 23:05 < Sat 06:30) -> must keep LATER end (Sat 06:30)!
      com.example.util.KillswitchManager.startKillswitch(context, 30)
      assertEquals(sat0630, com.example.util.KillswitchManager.getKillswitchEndTime())

      // 3. Take Window 0 break at 22:35 -> starts 10m break, marks Window 0 used
      org.junit.Assert.assertTrue(com.example.util.KillswitchManager.startEmergencyBreak(context))
      org.junit.Assert.assertTrue(com.example.util.KillswitchManager.isEmergencyBreakActive(context))
      val statusDuringBreak = com.example.util.KillswitchManager.getBreakStatus(context)
      assertEquals(6, statusDuringBreak.totalWindows)
      assertEquals(0, statusDuringBreak.currentWindowIndex)
      assertEquals(0, statusDuringBreak.lastUsedWindowIndex)

      // 4. Advance 15 min -> break expired; simulate app restart (init) -> Window 0 remains used!
      fakeWall += 15 * 60_000L
      fakeElapsed += 15 * 60_000L
      com.example.util.KillswitchManager.init(context)
      org.junit.Assert.assertFalse(com.example.util.KillswitchManager.isEmergencyBreakActive(context))
      org.junit.Assert.assertFalse(com.example.util.KillswitchManager.startEmergencyBreak(context))

      // 5. Clock tamper immunity: user disables AUTO_TIME and sets clock back 4 hours to escape schedule -> STILL locked!
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 0)
      fakeElapsed += 5_000L
      fakeWall -= 4 * 60 * 60_000L
      com.example.util.TimeIntegrityManager.onTimeChanged(context)
      org.junit.Assert.assertTrue(com.example.util.KillswitchManager.isKillswitchActive(context))

      // 6. Advance True Time into Window 1 (+85m) -> break becomes eligible again!
      android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.AUTO_TIME, 1)
      fakeWall += (4 * 60 + 85) * 60_000L
      fakeElapsed += 85 * 60_000L
      com.example.util.TimeIntegrityManager.onTimeChanged(context)
      org.junit.Assert.assertTrue(com.example.util.KillswitchManager.isKillswitchActive(context))
      org.junit.Assert.assertTrue(com.example.util.KillswitchManager.startEmergencyBreak(context))
      assertEquals(1, com.example.util.KillswitchManager.getBreakStatus(context).lastUsedWindowIndex)
    } finally {
      com.example.util.TimeIntegrityManager.wallClockProvider = { System.currentTimeMillis() }
      com.example.util.TimeIntegrityManager.elapsedClockProvider = { android.os.SystemClock.elapsedRealtime() }
      java.util.TimeZone.setDefault(originalTz)
    }
  }
}
