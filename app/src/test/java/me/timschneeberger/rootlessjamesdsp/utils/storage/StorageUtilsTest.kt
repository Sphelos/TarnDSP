package me.timschneeberger.rootlessjamesdsp.utils.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StorageUtilsTest {

    @Test
    fun `null empty and blank inputs return null`() {
        assertNull(StorageUtils.sanitizeFileName(null))
        assertNull(StorageUtils.sanitizeFileName(""))
        assertNull(StorageUtils.sanitizeFileName("   "))
        assertNull(StorageUtils.sanitizeFileName("\t\n\r"))
    }

    @Test
    fun `posix path traversal keeps only safe basename`() {
        assertEquals("passwd", StorageUtils.sanitizeFileName("../../etc/passwd"))
        assertEquals("hall.irs", StorageUtils.sanitizeFileName("a/b/c/hall.irs"))
        assertEquals("file.wav", StorageUtils.sanitizeFileName("./file.wav"))
    }

    @Test
    fun `windows backslashes and mixed separators are stripped`() {
        assertEquals("warm.tar", StorageUtils.sanitizeFileName("""C:\Users\demo\Presets\warm.tar"""))
        assertEquals("secret.wav", StorageUtils.sanitizeFileName("""..\..\secret.wav"""))
        assertEquals("room.flac", StorageUtils.sanitizeFileName("""dir/sub\room.flac"""))
    }

    @Test
    fun `traversal only and trailing slashes return null`() {
        assertNull(StorageUtils.sanitizeFileName(".."))
        assertNull(StorageUtils.sanitizeFileName("..."))
        assertNull(StorageUtils.sanitizeFileName("."))
        assertNull(StorageUtils.sanitizeFileName("a/b/.."))
        assertNull(StorageUtils.sanitizeFileName("dir/"))
        assertNull(StorageUtils.sanitizeFileName("""dir\"""))
    }

    @Test
    fun `control and null characters are removed`() {
        assertEquals("badname.wav", StorageUtils.sanitizeFileName("bad\u0000name\n.wav"))
        assertEquals("passwd", StorageUtils.sanitizeFileName("\u0000../../etc/passwd"))
        assertNull(StorageUtils.sanitizeFileName("\u0000\u0007\u001F\u007F"))
    }

    @Test
    fun `hidden dotfiles leading dots spaces and double dots are cleaned`() {
        assertEquals("hidden.irs", StorageUtils.sanitizeFileName(".hidden.irs"))
        assertEquals("spaced.wav", StorageUtils.sanitizeFileName("   ..spaced.wav  "))
        assertEquals("doubledot.flac", StorageUtils.sanitizeFileName("..double..dot.flac"))
    }

    @Test
    fun `normal audio and preset names are preserved`() {
        assertEquals("Hall 48k.irs", StorageUtils.sanitizeFileName("Hall 48k.irs"))
        assertEquals("Studio-IR_v2.wav", StorageUtils.sanitizeFileName("Studio-IR_v2.wav"))
        assertEquals("Church.flac", StorageUtils.sanitizeFileName("Church.flac"))
        assertEquals("room.v2.flac", StorageUtils.sanitizeFileName("room.v2.flac"))
    }

    @Test
    fun `unicode filenames are preserved`() {
        assertEquals("日本語プリセット.tar", StorageUtils.sanitizeFileName("日本語プリセット.tar"))
        assertEquals("Café Hall.wav", StorageUtils.sanitizeFileName("Café Hall.wav"))
    }
}
