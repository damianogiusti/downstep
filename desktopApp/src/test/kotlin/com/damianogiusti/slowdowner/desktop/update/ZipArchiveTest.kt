package com.damianogiusti.slowdowner.desktop.update

import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ZipArchiveTest {

    private val root = Files.createTempDirectory("downstep-zip").toFile()
    private val target = File(root, "Downstep.update")

    @AfterTest
    fun tearDown() {
        root.deleteTree()
    }

    @Test
    fun `when the zip is a release then only the app folder is unpacked`() {
        val zip = zip("Downstep/Downstep.exe" to "exe", "Downstep/app/Downstep.cfg" to "cfg", "licenses/LICENSE.txt" to "gpl")

        ZipArchive.extractFolder(zip, "Downstep", target)

        assertEquals("exe", File(target, "Downstep.exe").readText())
        assertEquals("cfg", File(target, "app/Downstep.cfg").readText())
        assertFalse(File(target, "LICENSE.txt").exists())
    }

    @Test
    fun `when entries use backslashes then they are unpacked as folders`() {
        val zip = zip("Downstep\\app\\Downstep.cfg" to "cfg")

        ZipArchive.extractFolder(zip, "Downstep", target)

        assertEquals("cfg", File(target, "app/Downstep.cfg").readText())
    }

    @Test
    fun `when an entry points outside the folder then nothing escapes`() {
        val zip = zip("Downstep/../../evil.txt" to "evil")

        assertFailsWith<IOException> { ZipArchive.extractFolder(zip, "Downstep", target) }

        assertFalse(File(root, "evil.txt").exists())
        assertFalse(File(root.parentFile, "evil.txt").exists())
    }

    @Test
    fun `when a file cannot be written then the error says which kind and after how many`() {
        val zip = zip("Downstep/app/Downstep.cfg" to "cfg", "Downstep/Downstep.exe" to "exe")
        // A folder where the exe must go: Windows answers access denied, macOS "is a directory".
        File(target, "Downstep.exe").mkdirs()

        val error = assertFailsWith<ZipEntryWriteException> { ZipArchive.extractFolder(zip, "Downstep", target) }

        assertEquals("exe", error.kind)
        assertEquals(1, error.written)
        if (isWindows) assertIs<AccessDeniedException>(error.cause)
    }

    @Test
    fun `when a folder of the zip cannot be made then the error says folder`() {
        val zip = zip("Downstep/app/" to "", "Downstep/app/Downstep.cfg" to "cfg")
        target.mkdirs()
        // A file where the folder must go.
        File(target, "app").writeText("in the way")

        val error = assertFailsWith<ZipEntryWriteException> { ZipArchive.extractFolder(zip, "Downstep", target) }

        assertEquals("folder", error.kind)
        assertEquals(0, error.written)
    }

    @Test
    fun `when the zip itself is damaged then it is not taken for a write error`() {
        val whole = zip("Downstep/Downstep.exe" to "x".repeat(200_000)).readBytes()
        val damaged = File(root, "damaged.zip").apply { writeBytes(whole.copyOf(whole.size / 2)) }

        val error = assertFailsWith<IOException> { ZipArchive.extractFolder(damaged, "Downstep", target) }

        assertFalse(error is ZipEntryWriteException)
    }

    @Test
    fun `an entry is told by its kind of file`() {
        assertEquals(
            listOf("exe", "dll", "jar", "cfg", "other", "other"),
            listOf("Downstep.exe", "app/x.DLL", "app/a.jar", "app/Downstep.cfg", "runtime/lib/modules", "LICENSE.txt").map(::entryKind),
        )
    }

    @Test
    fun `when the zip has no app folder then it fails`() {
        val zip = zip("Other/Other.exe" to "exe")

        assertFailsWith<IOException> { ZipArchive.extractFolder(zip, "Downstep", target) }
    }

    private fun zip(vararg entries: Pair<String, String>): File {
        val file = File(root, "release.zip")
        ZipOutputStream(file.outputStream()).use { out ->
            entries.forEach { (name, text) ->
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
        }
        return file
    }
}

private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")
