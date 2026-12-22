package me.timschneeberger.rootlessjamesdsp

import android.content.Context
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.timschneeberger.rootlessjamesdsp.backup.BackupManager
import me.timschneeberger.rootlessjamesdsp.model.preset.Preset
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.storage.SharedPrefsXmlImporter
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import okio.buffer
import okio.gzip
import okio.sink
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class PresetBackupInstrumentedTest : KoinComponent {

    private lateinit var ctx: Context
    private lateinit var tempRoot: File
    private lateinit var preTestSnapshot: Map<String, Map<String, Any>>
    private var preTestProfilesEnabled: Boolean = false
    private val preferences: Preferences.App by inject()

    @Before
    fun setUp() {
        ctx = InstrumentationRegistry.getInstrumentation().targetContext
        tempRoot = File(ctx.cacheDir, "art_preset_test_${System.nanoTime()}").apply { mkdirs() }
        preTestSnapshot = SharedPrefsXmlImporter.snapshotDspPrefs(ctx)
        preTestProfilesEnabled = preferences.get(R.string.key_device_profiles_enable)
    }

    @After
    fun tearDown() {
        try {
            SharedPrefsXmlImporter.replaceDspPrefsTransactionally(
                ctx,
                preTestSnapshot,
                clearMissingNamespaces = true,
            )
            preferences.set(R.string.key_device_profiles_enable, preTestProfilesEnabled)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun xmlParserRejectsDoctypeXxeOnArt() {
        val xxeUtf8 = """
            <?xml version="1.0"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <map><string name="a">&xxe;</string></map>
        """.trimIndent()

        try {
            SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(xxeUtf8.toByteArray(Charsets.UTF_8)))
            fail("Expected DOCTYPE XXE payload to be rejected on ART")
        } catch (_: IOException) {
            // Expected
        }

        val bomUtf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            xxeUtf8.toByteArray(Charsets.UTF_16LE)
        try {
            SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(bomUtf16Le))
            fail("Expected UTF-16LE DOCTYPE XXE payload to be rejected on ART")
        } catch (_: IOException) {
            // Expected
        }

        val validXml = """
            <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map>
                <boolean name="flag" value="true" />
                <int name="count" value="42" />
                <long name="timestamp" value="1797874000000" />
                <float name="gain" value="-3.25" />
                <string name="label">Bruel &amp; Kjaer &lt;5128&gt; &quot;Ref&quot; &apos;v1&apos; &lt;!DOCTYPE</string>
                <set name="tags">
                    <string>alpha</string>
                    <string>beta</string>
                </set>
            </map>
        """.trimIndent()

        val parsed = SharedPrefsXmlImporter.parseXml(ByteArrayInputStream(validXml.toByteArray(Charsets.UTF_8)))
        assertEquals(true, parsed["flag"])
        assertEquals(42, parsed["count"])
        assertEquals(1797874000000L, parsed["timestamp"])
        assertEquals(-3.25f, parsed["gain"])
        assertEquals("""Bruel & Kjaer <5128> "Ref" 'v1' <!DOCTYPE""", parsed["label"])
        assertEquals(setOf("alpha", "beta"), parsed["tags"])
    }

    @Test
    fun presetSaveOverwriteAndLoadRoundTrip() {
        val presetDir = File(tempRoot, "Presets").apply { mkdirs() }
        SharedPrefsXmlImporter.clearDspPrefs(ctx)

        // Initial save written via .apply() (real SharedPreferencesImpl async disk flush)
        ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE).edit()
            .putBoolean("bass_enable", true)
            .putInt("bass_virtual_strength", 35)
            .apply()
        ctx.getSharedPreferences(Constants.PREF_EAR_SAFETY, Context.MODE_PRIVATE).edit()
            .putBoolean("earsafety_enable", true)
            .apply()

        val preset = Preset("ArtRoundTrip.tar", presetDir)
        assertTrue("Initial preset save failed", preset.save())

        // Overwrite with different values via .apply()
        ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE).edit()
            .putBoolean("bass_enable", true)
            .putInt("bass_virtual_strength", 82)
            .apply()
        ctx.getSharedPreferences(Constants.PREF_OUTPUT, Context.MODE_PRIVATE).edit()
            .putFloat("output_postgain", -4.5f)
            .apply()
        ctx.getSharedPreferences(Constants.PREF_CONVOLVER, Context.MODE_PRIVATE).edit()
            .putString("convolver_file", "Convolver/A & B <Ref>.wav")
            .putStringSet("test_tags", setOf("iem", "warm"))
            .apply()
        ctx.getSharedPreferences(Constants.PREF_EAR_SAFETY, Context.MODE_PRIVATE).edit()
            .putBoolean("earsafety_enable", false)
            .apply()

        assertTrue("Preset overwrite failed", preset.save())

        // Wipe live prefs and verify memory is empty before loading
        SharedPrefsXmlImporter.clearDspPrefs(ctx)
        assertFalse(ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE).contains("bass_virtual_strength"))

        // Load overwritten preset and confirm every value matches in memory
        preset.load()

        val bass = ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE)
        assertEquals(true, bass.getBoolean("bass_enable", false))
        assertEquals(82, bass.getInt("bass_virtual_strength", -1))

        val output = ctx.getSharedPreferences(Constants.PREF_OUTPUT, Context.MODE_PRIVATE)
        assertEquals(-4.5f, output.getFloat("output_postgain", 0f))

        val conv = ctx.getSharedPreferences(Constants.PREF_CONVOLVER, Context.MODE_PRIVATE)
        assertEquals("Convolver/A & B <Ref>.wav", conv.getString("convolver_file", null))
        assertEquals(setOf("iem", "warm"), conv.getStringSet("test_tags", emptySet()))

        val earSafety = ctx.getSharedPreferences(Constants.PREF_EAR_SAFETY, Context.MODE_PRIVATE)
        assertEquals(false, earSafety.getBoolean("earsafety_enable", true))
    }

    @Test
    fun legacyPresetClearsStaleNewerEffects() {
        val presetDir = File(tempRoot, "Presets").apply { mkdirs() }
        SharedPrefsXmlImporter.clearDspPrefs(ctx)

        // Enable newer effects beforehand
        ctx.getSharedPreferences(Constants.PREF_EAR_SAFETY, Context.MODE_PRIVATE).edit()
            .putBoolean("earsafety_enable", true)
            .apply()
        ctx.getSharedPreferences(Constants.PREF_LOUDNESS, Context.MODE_PRIVATE).edit()
            .putBoolean("loudness_enable", true)
            .apply()

        // Create legacy v1.6.x-style preset containing only dsp_bass.xml and dsp_output_control.xml
        val srcDir = File(tempRoot, "legacy_src").apply { mkdirs() }
        val bassXml = File(srcDir, "${Constants.PREF_BASS}.xml").apply {
            writeText(
                """
                <?xml version='1.0' encoding='utf-8'?>
                <map>
                    <boolean name="bass_enable" value="true" />
                    <int name="bass_maxgain" value="65" />
                </map>
                """.trimIndent()
            )
        }
        val outputXml = File(srcDir, "${Constants.PREF_OUTPUT}.xml").apply {
            writeText(
                """
                <?xml version='1.0' encoding='utf-8'?>
                <map>
                    <float name="output_postgain" value="-2.5" />
                </map>
                """.trimIndent()
            )
        }

        val legacyTar = File(presetDir, "LegacyV16.tar")
        Tar.Composer(legacyTar, cacheDir = tempRoot).use { c ->
            c.metadata = mutableMapOf(
                Preset.META_VERSION to "2",
                Preset.META_LIVEPROG_INCLUDED to "false",
            )
            assertTrue(c.add(bassXml))
            assertTrue(c.add(outputXml))
        }

        Preset("LegacyV16.tar", presetDir).load()

        val bass = ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE)
        assertEquals(true, bass.getBoolean("bass_enable", false))
        assertEquals(65, bass.getInt("bass_maxgain", -1))

        val output = ctx.getSharedPreferences(Constants.PREF_OUTPUT, Context.MODE_PRIVATE)
        assertEquals(-2.5f, output.getFloat("output_postgain", 0f))

        val earSafety = ctx.getSharedPreferences(Constants.PREF_EAR_SAFETY, Context.MODE_PRIVATE)
        assertFalse(earSafety.contains("earsafety_enable"))
        assertFalse(earSafety.getBoolean("earsafety_enable", false))

        val loudness = ctx.getSharedPreferences(Constants.PREF_LOUDNESS, Context.MODE_PRIVATE)
        assertFalse(loudness.contains("loudness_enable"))
        assertFalse(loudness.getBoolean("loudness_enable", false))
    }

    @Test
    fun corruptOrPartialXmlPresetPreservesExistingPrefs() {
        val presetDir = File(tempRoot, "Presets").apply { mkdirs() }
        SharedPrefsXmlImporter.clearDspPrefs(ctx)

        // Seed active DSP state
        ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE).edit()
            .putBoolean("bass_enable", true)
            .putInt("bass_maxgain", 77)
            .apply()
        ctx.getSharedPreferences(Constants.PREF_LOUDNESS, Context.MODE_PRIVATE).edit()
            .putBoolean("loudness_enable", true)
            .apply()
        ctx.getSharedPreferences(Constants.PREF_CONVOLVER, Context.MODE_PRIVATE).edit()
            .putString("convolver_file", "Convolver/KeepMe.wav")
            .apply()

        val srcDir = File(tempRoot, "corrupt_src").apply { mkdirs() }
        val validBass = File(srcDir, "${Constants.PREF_BASS}.xml").apply {
            writeText("""<?xml version='1.0' encoding='utf-8'?><map><boolean name="bass_enable" value="false" /><int name="bass_maxgain" value="10" /></map>""")
        }
        val malformedConvolver = File(srcDir, "${Constants.PREF_CONVOLVER}.xml").apply {
            writeText("""<?xml version='1.0' encoding='utf-8'?><map><string name="convolver_file">unclosed""")
        }

        val corruptTar = File(presetDir, "CorruptPartial.tar")
        Tar.Composer(corruptTar, cacheDir = tempRoot).use { c ->
            c.metadata = mutableMapOf(
                Preset.META_VERSION to Preset.PRESET_VERSION,
                Preset.META_LIVEPROG_INCLUDED to "false",
            )
            assertTrue(c.add(validBass))
            assertTrue(c.add(malformedConvolver))
        }

        try {
            Preset("CorruptPartial.tar", presetDir).load()
            fail("Expected corrupt partial preset to throw")
        } catch (_: Exception) {
            // Expected
        }

        val bass = ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE)
        val loudness = ctx.getSharedPreferences(Constants.PREF_LOUDNESS, Context.MODE_PRIVATE)
        val conv = ctx.getSharedPreferences(Constants.PREF_CONVOLVER, Context.MODE_PRIVATE)
        assertEquals(true, bass.getBoolean("bass_enable", false))
        assertEquals(77, bass.getInt("bass_maxgain", -1))
        assertEquals(true, loudness.getBoolean("loudness_enable", false))
        assertEquals("Convolver/KeepMe.wav", conv.getString("convolver_file", null))

        // Also ensure an XXE payload in one XML preserves existing prefs identically
        val xxeConvolver = File(srcDir, "${Constants.PREF_CONVOLVER}.xml").apply {
            writeText("""<!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]><map><string name="convolver_file">&xxe;</string></map>""")
        }
        val xxeTar = File(presetDir, "XxePartial.tar")
        Tar.Composer(xxeTar, cacheDir = tempRoot).use { c ->
            c.metadata = mutableMapOf(
                Preset.META_VERSION to Preset.PRESET_VERSION,
                Preset.META_LIVEPROG_INCLUDED to "false",
            )
            assertTrue(c.add(validBass))
            assertTrue(c.add(xxeConvolver))
        }

        try {
            Preset("XxePartial.tar", presetDir).load()
            fail("Expected XXE partial preset to throw")
        } catch (_: Exception) {
            // Expected
        }

        assertEquals(true, bass.getBoolean("bass_enable", false))
        assertEquals(77, bass.getInt("bass_maxgain", -1))
        assertEquals(true, loudness.getBoolean("loudness_enable", false))
        assertEquals("Convolver/KeepMe.wav", conv.getString("convolver_file", null))
    }

    @Test
    fun backupCreateAndRestoreRoundTrip() {
        val profilesDir = File(ctx.applicationInfo.dataDir, "files/profiles")
        val profilesBackup = File(tempRoot, "orig_profiles")
        if (profilesDir.exists()) {
            profilesDir.copyRecursively(profilesBackup, overwrite = true)
        }
        val extDir = ctx.getExternalFilesDir(null)
        val extBackup = File(tempRoot, "orig_ext")
        if (extDir != null && extDir.exists()) {
            extDir.copyRecursively(extBackup, overwrite = true)
        }

        try {
            SharedPrefsXmlImporter.clearDspPrefs(ctx)
            ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE).edit()
                .putBoolean("bass_enable", true)
                .putInt("bass_maxgain", 60)
                .apply()
            ctx.getSharedPreferences(Constants.PREF_OUTPUT, Context.MODE_PRIVATE).edit()
                .putFloat("output_postgain", -1.75f)
                .putLong("backup_saved_at", 1797874000123L)
                .apply()
            ctx.getSharedPreferences(Constants.PREF_CONVOLVER, Context.MODE_PRIVATE).edit()
                .putString("convolver_file", "Convolver/Test & Ref.wav")
                .putStringSet("backup_tags", setOf("open", "neutral"))
                .apply()

            val backupFile = File(tempRoot, "test_backup.tar.gz").apply { createNewFile() }
            val backupUri = Uri.fromFile(backupFile)
            val manager = BackupManager(ctx)
            manager.createBackup(backupUri, isAutoBackup = false)
            assertTrue("Backup archive was not created", backupFile.isFile && backupFile.length() > 0L)

            // Wipe live prefs completely
            SharedPrefsXmlImporter.clearDspPrefs(ctx)
            assertFalse(ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE).contains("bass_maxgain"))

            // Clean restore via BackupManager
            manager.restoreBackup(backupUri, dirty = false)

            val bass = ctx.getSharedPreferences(Constants.PREF_BASS, Context.MODE_PRIVATE)
            assertEquals(true, bass.getBoolean("bass_enable", false))
            assertEquals(60, bass.getInt("bass_maxgain", -1))

            val output = ctx.getSharedPreferences(Constants.PREF_OUTPUT, Context.MODE_PRIVATE)
            assertEquals(-1.75f, output.getFloat("output_postgain", 0f))
            assertEquals(1797874000123L, output.getLong("backup_saved_at", -1L))

            val conv = ctx.getSharedPreferences(Constants.PREF_CONVOLVER, Context.MODE_PRIVATE)
            assertEquals("Convolver/Test & Ref.wav", conv.getString("convolver_file", null))
            assertEquals(setOf("open", "neutral"), conv.getStringSet("backup_tags", emptySet()))

            // Confirm corrupt backup XML never wipes existing DSP settings on clean restore
            val srcDir = File(tempRoot, "bad_backup_src").apply { mkdirs() }
            val validBass = File(srcDir, "${Constants.PREF_BASS}.xml").apply {
                writeText("""<?xml version='1.0' encoding='utf-8'?><map><int name="bass_maxgain" value="5" /></map>""")
            }
            val badConv = File(srcDir, "${Constants.PREF_CONVOLVER}.xml").apply {
                writeText("""<map><string name="convolver_file">broken""")
            }
            val badBackupFile = File(tempRoot, "bad_backup.tar.gz")
            Tar.Composer(badBackupFile.sink().gzip().buffer().outputStream(), cacheDir = tempRoot).use { c ->
                c.metadata = mutableMapOf(
                    BackupManager.META_IS_BACKUP to "true",
                    "min_version_code" to "1",
                )
                assertTrue(c.add(validBass, "shared_prefs/${validBass.name}"))
                assertTrue(c.add(badConv, "shared_prefs/${badConv.name}"))
            }

            try {
                manager.restoreBackup(Uri.fromFile(badBackupFile), dirty = false)
                fail("Expected corrupt backup restore to throw")
            } catch (_: Exception) {
                // Expected
            }

            assertEquals(true, bass.getBoolean("bass_enable", false))
            assertEquals(60, bass.getInt("bass_maxgain", -1))
            assertEquals("Convolver/Test & Ref.wav", conv.getString("convolver_file", null))
        } finally {
            profilesDir.deleteRecursively()
            if (profilesBackup.exists()) {
                profilesBackup.copyRecursively(profilesDir, overwrite = true)
            }
            if (extDir != null) {
                extDir.listFiles()?.forEach { it.deleteRecursively() }
                if (extBackup.exists()) {
                    extBackup.copyRecursively(extDir, overwrite = true)
                }
            }
        }
    }

    @Test
    fun releaseCacheUriResolvesThroughContentProvider() {
        val fileName = "TarnDSP-test-update.apk"
        val releaseFile = me.timschneeberger.rootlessjamesdsp.utils.storage.Cache.getReleaseFile(ctx, fileName)
        try {
            val payload = "PK\u0003\u0004tarndsp-test-apk".toByteArray()
            releaseFile.writeBytes(payload)

            val uri = me.timschneeberger.rootlessjamesdsp.utils.storage.Cache.getReleaseUri(ctx, fileName)
            assertEquals("content", uri.scheme)
            assertEquals("releases", uri.pathSegments.firstOrNull())
            assertEquals(fileName, uri.pathSegments.lastOrNull())

            ctx.contentResolver.openInputStream(uri).use { stream ->
                org.junit.Assert.assertNotNull("ContentProvider failed to open release APK URI: $uri", stream)
                assertTrue(payload.contentEquals(stream!!.readBytes()))
            }
        } finally {
            releaseFile.delete()
        }
    }
}
