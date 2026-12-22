package me.timschneeberger.rootlessjamesdsp.model.preset

import me.timschneeberger.rootlessjamesdsp.backup.BackupManager
import me.timschneeberger.rootlessjamesdsp.utils.storage.SharedPrefsXmlImporter
import me.timschneeberger.rootlessjamesdsp.utils.storage.Tar
import okio.buffer
import okio.gzip
import okio.sink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kamranzafar.jtar.TarEntry
import org.kamranzafar.jtar.TarHeader
import org.kamranzafar.jtar.TarOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PresetTest {

    @Test
    fun replaceFileAtomically_createsNewTargetFile() {
        val dir = Files.createTempDirectory("preset_test_new_").toFile()
        try {
            val tmp = File(dir, "Hexa.tar.tmp").apply { writeText("new-tar-payload") }
            val target = File(dir, "Hexa.tar")

            assertTrue(Preset.replaceFileAtomically(tmp, target))
            assertTrue(target.isFile)
            assertEquals("new-tar-payload", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceFileAtomically_overwritesExistingTargetCleanly() {
        val dir = Files.createTempDirectory("preset_test_overwrite_").toFile()
        try {
            val target = File(dir, "Hexa.tar").apply { writeText("old-preset-contents") }
            val tmp = File(dir, "Hexa.tar.tmp").apply { writeText("updated-preset-contents-v2") }

            assertTrue(Preset.replaceFileAtomically(tmp, target))
            assertEquals("updated-preset-contents-v2", target.readText())

            // Overwrite repeatedly to verify no stale lock or leftover state blocks subsequent saves.
            for (i in 1..5) {
                val nextTmp = File(dir, "Hexa.tar.tmp").apply { writeText("revision-$i") }
                assertTrue(Preset.replaceFileAtomically(nextTmp, target))
                assertEquals("revision-$i", target.readText())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun replaceFileAtomically_emptyOrMissingTempPreservesExistingTarget() {
        val dir = Files.createTempDirectory("preset_test_preserve_").toFile()
        try {
            val target = File(dir, "UltimaNew.tar").apply { writeText("original-good-bytes") }
            val emptyTmp = File(dir, "UltimaNew.tar.tmp").apply { createNewFile() }

            assertFalse(Preset.replaceFileAtomically(emptyTmp, target))
            assertEquals("original-good-bytes", target.readText())

            val missingTmp = File(dir, "does_not_exist.tmp")
            assertFalse(Preset.replaceFileAtomically(missingTmp, target))
            assertEquals("original-good-bytes", target.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun createUniqueTempDir_isolatesSequentialAndConcurrentExtractions() {
        val cacheDir = Files.createTempDirectory("preset_test_cache_").toFile()
        val createdDirs = Collections.synchronizedSet(mutableSetOf<String>())
        val executor = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(16)
        try {
            val d1 = Preset.createUniqueTempDir(cacheDir, "preset_")
            val d2 = Preset.createUniqueTempDir(cacheDir, "preset_")
            assertTrue(d1.isDirectory)
            assertTrue(d2.isDirectory)
            assertNotEquals(d1.absolutePath, d2.absolutePath)

            // Simulate concurrent rapid taps across threads and confirm every extraction dir is unique.
            repeat(16) { idx ->
                executor.submit {
                    try {
                        val dir = Preset.createUniqueTempDir(cacheDir, "preset_")
                        val marker = File(dir, "marker.txt")
                        marker.writeText("load-$idx")
                        assertEquals("load-$idx", marker.readText())
                        createdDirs.add(dir.absolutePath)
                        dir.deleteRecursively()
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue("Timed out waiting for temp dir workers", latch.await(10, TimeUnit.SECONDS))
            assertEquals(16, createdDirs.size)
        } finally {
            executor.shutdownNow()
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun tarComposerReader_roundTripModernPresetWithMetadataAndLiveprog() {
        val root = Files.createTempDirectory("preset_roundtrip_").toFile()
        try {
            val src = File(root, "src").apply { mkdirs() }
            val cache = File(root, "cache").apply { mkdirs() }
            val extractDir = File(root, "extract")
            val archive = File(root, "ModernV07.tar")

            val longGraphicEq = buildString {
                append("GraphicEQ: ")
                for (i in 1..220) {
                    if (i > 1) append("; ")
                    val freq = 20 + i * 85
                    val gain = ((i % 9) - 4) * 0.5
                    append("$freq $gain")
                }
            }
            assertTrue(longGraphicEq.length > 2048)

            val xmlFiles = mapOf(
                "dsp_loudness.xml" to """
                    <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
                    <map>
                        <boolean name="loudness_enable" value="true" />
                    </map>
                """.trimIndent(),
                "dsp_ear_safety.xml" to """
                    <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
                    <map>
                        <boolean name="earsafety_enable" value="true" />
                        <float name="earsafety_ceiling" value="82.0" />
                    </map>
                """.trimIndent(),
                "dsp_parametriceq.xml" to """
                    <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
                    <map>
                        <boolean name="peq_enable" value="true" />
                        <boolean name="hearing_match_enable" value="true" />
                    </map>
                """.trimIndent(),
                "dsp_bass.xml" to """
                    <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
                    <map>
                        <boolean name="bass_enable" value="true" />
                        <boolean name="bass_virtual_enable" value="true" />
                        <int name="bass_virtual_strength" value="45" />
                        <int name="bass_virtual_cutoff" value="110" />
                    </map>
                """.trimIndent(),
                "dsp_convolver.xml" to """
                    <?xml version='1.0' encoding='utf-8' standalone='yes' ?>
                    <map>
                        <boolean name="convolver_enable" value="true" />
                        <string name="convolver_sample_rate_files">{&quot;48000&quot;:&quot;Convolver/Truthear &amp; Crinacle.wav&quot;}</string>
                        <string name="convolver_autoeq_last_profile">$longGraphicEq</string>
                    </map>
                """.trimIndent(),
            )
            val liveprogBody = "desc: Test Warmth\n// tags: warmth bass\ngain:3.0<0,6,0.5>Gain (dB)\n"

            Tar.Composer(archive, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(
                    Preset.META_VERSION to Preset.PRESET_VERSION,
                    Preset.META_APP_VERSION to "0.7.1",
                    Preset.META_APP_FLAVOR to "rootlessFdroid",
                    Preset.META_LIVEPROG_INCLUDED to "true",
                    Preset.META_MIN_VERSION_CODE to Preset.MIN_VERSION_CODE,
                )
                xmlFiles.forEach { (name, content) ->
                    val f = File(src, name).apply { writeText(content) }
                    assertTrue(c.add(f))
                }
                val lp = File(src, "test.eel").apply { writeText(liveprogBody) }
                assertTrue(c.add(lp, Preset.FILE_LIVEPROG))
            }

            assertTrue(FileInputStream(archive).use { Preset.validate(it) })

            val meta = FileInputStream(archive).use {
                Tar.Reader(it, Preset::isKnownEntry).extract(extractDir)
            }
            assertNotNull(meta)
            assertEquals("3", meta!![Preset.META_VERSION])
            assertEquals("0.7.1", meta[Preset.META_APP_VERSION])
            assertEquals("rootlessFdroid", meta[Preset.META_APP_FLAVOR])
            assertEquals("true", meta[Preset.META_LIVEPROG_INCLUDED])
            assertEquals(Preset.MIN_VERSION_CODE, meta[Preset.META_MIN_VERSION_CODE])

            xmlFiles.forEach { (name, expectedContent) ->
                val extracted = File(extractDir, name)
                assertTrue("Missing extracted $name", extracted.isFile)
                assertEquals(expectedContent, extracted.readText())
            }
            assertEquals(liveprogBody, File(extractDir, Preset.FILE_LIVEPROG).readText())

            val bassPrefs = File(extractDir, "dsp_bass.xml").inputStream().use(SharedPrefsXmlImporter::parseXml)
            assertEquals(true, bassPrefs["bass_virtual_enable"])
            assertEquals(45, bassPrefs["bass_virtual_strength"])
            assertEquals(110, bassPrefs["bass_virtual_cutoff"])

            val convPrefs = File(extractDir, "dsp_convolver.xml").inputStream().use(SharedPrefsXmlImporter::parseXml)
            assertEquals(
                """{"48000":"Convolver/Truthear & Crinacle.wav"}""",
                convPrefs["convolver_sample_rate_files"],
            )
            assertEquals(longGraphicEq, convPrefs["convolver_autoeq_last_profile"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun tarComposerReader_overwritePresetArchiveReplacesOldContent() {
        val root = Files.createTempDirectory("preset_overwrite_tar_").toFile()
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val src = File(root, "src").apply { mkdirs() }
            val target = File(root, "Daily.tar")
            val tmp = File(root, "Daily.tar.tmp")

            val bassV1 = File(src, "dsp_bass.xml").apply {
                writeText("""<?xml version='1.0' encoding='utf-8'?><map><int name="bass_virtual_strength" value="30" /></map>""")
            }
            val loudV1 = File(src, "dsp_loudness.xml").apply {
                writeText("""<?xml version='1.0' encoding='utf-8'?><map><boolean name="loudness_enable" value="true" /></map>""")
            }

            Tar.Composer(target, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(Preset.META_VERSION to "3", Preset.META_APP_VERSION to "0.7.0")
                assertTrue(c.add(bassV1))
                assertTrue(c.add(loudV1))
            }

            val bassV2 = File(src, "dsp_bass.xml").apply {
                writeText("""<?xml version='1.0' encoding='utf-8'?><map><int name="bass_virtual_strength" value="85" /></map>""")
            }
            Tar.Composer(tmp, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(Preset.META_VERSION to "3", Preset.META_APP_VERSION to "0.7.1")
                assertTrue(c.add(bassV2))
            }

            assertTrue(Preset.replaceFileAtomically(tmp, target))
            assertTrue(FileInputStream(target).use { Preset.validate(it) })

            val extractDir = File(root, "out")
            val meta = FileInputStream(target).use {
                Tar.Reader(it, Preset::isKnownEntry).extract(extractDir)
            }
            assertNotNull(meta)
            assertEquals("0.7.1", meta!![Preset.META_APP_VERSION])
            assertFalse("Stale dsp_loudness.xml should not survive overwrite", File(extractDir, "dsp_loudness.xml").exists())
            val bassPrefs = File(extractDir, "dsp_bass.xml").inputStream().use(SharedPrefsXmlImporter::parseXml)
            assertEquals(85, bassPrefs["bass_virtual_strength"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun tarComposerReader_legacyPresetMissingNewerXmlAndEmptyLiveprogFile() {
        val root = Files.createTempDirectory("preset_legacy_").toFile()
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val src = File(root, "src").apply { mkdirs() }
            val archive = File(root, "LegacyV16.tar")
            val extractDir = File(root, "out")

            val bassXml = File(src, "dsp_bass.xml").apply {
                writeText("""<?xml version='1.0' encoding='utf-8'?><map><boolean name="bass_enable" value="true" /></map>""")
            }
            val liveprogXml = File(src, "dsp_liveprog.xml").apply {
                writeText("""<?xml version='1.0' encoding='utf-8'?><map><boolean name="liveprog_enable" value="false" /><string name="liveprog_file" /></map>""")
            }
            val embeddedScript = File(src, "liveprog").apply {
                writeText("desc: Legacy Embedded Script\n")
            }

            Tar.Composer(archive, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(
                    Preset.META_VERSION to "2",
                    Preset.META_LIVEPROG_INCLUDED to "true",
                )
                assertTrue(c.add(bassXml))
                assertTrue(c.add(liveprogXml))
                assertTrue(c.add(embeddedScript, Preset.FILE_LIVEPROG))
            }

            assertTrue(FileInputStream(archive).use { Preset.validate(it) })
            val meta = FileInputStream(archive).use {
                Tar.Reader(it, Preset::isKnownEntry).extract(extractDir)
            }
            assertNotNull(meta)
            assertEquals("2", meta!![Preset.META_VERSION])
            assertEquals("true", meta[Preset.META_LIVEPROG_INCLUDED])
            assertTrue(File(extractDir, "dsp_bass.xml").isFile)
            assertTrue(File(extractDir, Preset.FILE_LIVEPROG).isFile)
            assertFalse(File(extractDir, "dsp_loudness.xml").exists())
            assertFalse(File(extractDir, "dsp_ear_safety.xml").exists())
            assertFalse(File(extractDir, "dsp_parametriceq.xml").exists())

            val lpPrefs = File(extractDir, "dsp_liveprog.xml").inputStream().use(SharedPrefsXmlImporter::parseXml)
            assertEquals("", lpPrefs["liveprog_file"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun presetValidate_rejectsBackupArchiveMetadataOnlyNonDotXmlAndGzip() {
        val root = Files.createTempDirectory("preset_reject_").toFile()
        try {
            val cache = File(root, "cache").apply { mkdirs() }
            val src = File(root, "src").apply { mkdirs() }

            // 1) Backup tar (with is_backup=true and shared_prefs/dsp_bass.xml)
            val backupTar = File(root, "backup.tar")
            val bass = File(src, "dsp_bass.xml").apply { writeText("<map />") }
            Tar.Composer(backupTar, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(BackupManager.META_IS_BACKUP to "true")
                c.add(bass, "shared_prefs/dsp_bass.xml")
            }
            assertFalse(FileInputStream(backupTar).use { Preset.validate(it) })

            // 2) Backup-flagged tar even if it contains root-level dsp_bass.xml
            val disguisedBackup = File(root, "disguised_backup.tar")
            Tar.Composer(disguisedBackup, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(BackupManager.META_IS_BACKUP to "true")
                c.add(bass, "dsp_bass.xml")
            }
            assertFalse(FileInputStream(disguisedBackup).use { Preset.validate(it) })

            // 3) Metadata-only tar (no dsp_*.xml or liveprog)
            val metaOnly = File(root, "meta_only.tar")
            Tar.Composer(metaOnly, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(Preset.META_VERSION to "3")
            }
            assertFalse(FileInputStream(metaOnly).use { Preset.validate(it) })

            // 4) Entry missing dot before xml (dsp_bass_xml)
            val badExt = File(root, "bad_ext.tar")
            Tar.Composer(badExt, cacheDir = cache).use { c ->
                c.metadata = mutableMapOf(Preset.META_VERSION to "3")
                c.add(bass, "dsp_bass_xml")
            }
            assertFalse(Preset.isKnownEntry("dsp_bass_xml"))
            assertFalse(FileInputStream(badExt).use { Preset.validate(it) })

            // 5) Gzip-compressed .tar.gz fed directly to Preset.validate
            val gzBytes = ByteArrayOutputStream()
            gzBytes.sink().gzip().buffer().outputStream().use { gzOut ->
                backupTar.inputStream().use { it.copyTo(gzOut) }
            }
            assertFalse(Preset.validate(ByteArrayInputStream(gzBytes.toByteArray())))

            // 6) Corrupt bytes
            assertFalse(Preset.validate(ByteArrayInputStream("not a tar archive".toByteArray())))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun tarReader_rejectsPathTraversalAndArchiveBombs() {
        val root = Files.createTempDirectory("tar_security_").toFile()
        try {
            val payload = "<map />".toByteArray()

            // Path traversal entries
            listOf("../evil.xml", "dsp_../../evil.xml", "/etc/dsp_bass.xml", "sub\\dsp_bass.xml").forEach { badName ->
                assertFalse("Expected isKnownEntry to reject $badName", Preset.isKnownEntry(badName))
            }

            val traversalBytes = buildRawTar(listOf("../evil.xml" to payload, "metadata" to "version=3\n".toByteArray()))
            assertFalse(Preset.validate(ByteArrayInputStream(traversalBytes)))

            val traversalOut = File(root, "trav_out")
            val traversalMeta = Tar.Reader(ByteArrayInputStream(traversalBytes)).extract(traversalOut)
            assertNull("Expected Tar.Reader.extract to reject ../evil.xml", traversalMeta)
            assertFalse(File(root, "evil.xml").exists())

            // Entry-count bomb exceeding real default MAX_ENTRIES (5,000)
            val manyEntries = (1..5_001).map { "dsp_$it.xml" to ByteArray(0) }
            val entryBombBytes = buildRawTar(manyEntries)
            assertFalse(Tar.Reader(ByteArrayInputStream(entryBombBytes)).validate())
            val bombOut = File(root, "bomb_entries_out")
            assertNull(Tar.Reader(ByteArrayInputStream(entryBombBytes)).extract(bombOut))

            // Total extracted bytes bomb
            val sizeBombBytes = buildRawTar(listOf("dsp_big.xml" to ByteArray(4096) { 'a'.code.toByte() }))
            val sizeOut = File(root, "bomb_size_out")
            val sizeReader = Tar.Reader(ByteArrayInputStream(sizeBombBytes)).apply {
                maxTotalBytes = 1024L
            }
            assertNull(sizeReader.extract(sizeOut))
            assertFalse("Target folder should be cleaned up on size limit failure", sizeOut.exists())

            // Metadata size bomb
            val metaBombBytes = buildRawTar(
                listOf(
                    "dsp_ok.xml" to payload,
                    "metadata" to ("k=" + "x".repeat(2048)).toByteArray(),
                )
            )
            assertFalse(
                Tar.Reader(ByteArrayInputStream(metaBombBytes)).apply {
                    maxMetadataBytes = 512L
                }.validate()
            )
            val metaBombOut = File(root, "bomb_meta_out")
            assertNull(
                Tar.Reader(ByteArrayInputStream(metaBombBytes)).apply {
                    maxMetadataBytes = 512L
                }.extract(metaBombOut)
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun tarReader_skipsDirectoryEntriesAndDecodesUtf8MetadataWithEquals() {
        val root = Files.createTempDirectory("tar_dir_utf8_").toFile()
        try {
            val baos = ByteArrayOutputStream()
            TarOutputStream(baos).use { tos ->
                val dirHeader = TarHeader.createHeader("profiles/", 0L, System.currentTimeMillis() / 1000, true, 0x1ed)
                tos.putNextEntry(TarEntry(dirHeader))

                val profileJson = """{"name":"Headphones","id":"bt1","group":"BLUETOOTH"}""".toByteArray(Charsets.UTF_8)
                val fileHeader = TarHeader.createHeader("profiles/bt1/profile.json", profileJson.size.toLong(), 0L, false, 0x1a4)
                tos.putNextEntry(TarEntry(fileHeader))
                tos.write(profileJson)

                val meta = "note=a=b · HiFi\nis_backup=true\n".toByteArray(Charsets.UTF_8)
                val metaHeader = TarHeader.createHeader("metadata", meta.size.toLong(), 0L, false, 0x1a4)
                tos.putNextEntry(TarEntry(metaHeader))
                tos.write(meta)
                tos.flush()
            }

            val outDir = File(root, "extract")
            val meta = Tar.Reader(ByteArrayInputStream(baos.toByteArray()), BackupManager::isKnownFile).extract(outDir)
            assertNotNull(meta)
            assertEquals("a=b · HiFi", meta!!["note"])
            assertEquals("true", meta[BackupManager.META_IS_BACKUP])
            assertTrue(File(outDir, "profiles/bt1/profile.json").isFile)
            assertFalse(BackupManager.isKnownFile("profiles/../../evil.json"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun backupIsKnownFile_enforcesStrictFolderPrefixAndCaseInsensitiveExt() {
        assertTrue(BackupManager.isKnownFile("shared_prefs/dsp_bass.xml"))
        assertTrue(BackupManager.isKnownFile("profiles/bt1/profile.json"))
        assertTrue(BackupManager.isKnownFile("Convolver/Room.wav"))
        assertTrue(BackupManager.isKnownFile("Convolver/Room.WAV"))
        assertTrue(BackupManager.isKnownFile("Presets/Daily.TAR"))
        assertTrue(BackupManager.isKnownFile("DDC/Headphone.vdc"))
        assertTrue(BackupManager.isKnownFile("Liveprog/Warm.eel"))

        assertFalse(BackupManager.isKnownFile("evil_Convolver/Room.wav"))
        assertFalse(BackupManager.isKnownFile("other/Convolver/Room.wav"))
        assertFalse(BackupManager.isKnownFile("../Convolver/Room.wav"))
        assertFalse(BackupManager.isKnownFile("shared_prefs/application.xml"))
    }

    @Test
    fun tarReaderExtract_catchesRuntimeExceptionAndCleansTargetDir() {
        val root = Files.createTempDirectory("tar_runtime_err_").toFile()
        try {
            val outDir = File(root, "extract")
            val throwingStream = object : java.io.InputStream() {
                override fun read(): Int {
                    throw IllegalStateException("Simulated malformed jtar header crash")
                }
            }
            val result = Tar.Reader(throwingStream).extract(outDir)
            assertNull(result)
            assertFalse("Target folder should be cleaned up on RuntimeException", outDir.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun buildRawTar(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        TarOutputStream(baos).use { tos ->
            entries.forEach { (name, bytes) ->
                val header = TarHeader.createHeader(name, bytes.size.toLong(), 0L, false, 0x1a4)
                tos.putNextEntry(TarEntry(header))
                if (bytes.isNotEmpty()) {
                    tos.write(bytes)
                }
            }
            tos.flush()
        }
        return baos.toByteArray()
    }
}
