package com.damianogiusti.slowdowner.desktop.update

import com.damianogiusti.slowdowner.desktop.fake.RecordingLogger
import com.damianogiusti.slowdowner.logging.ConsoleLogger
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// No script runs here: these only check what happens around it, on any computer.
class DesktopUpdateInstallerStateTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val workDir by lazy { folder.newFolder("install") }
    private val now = System.currentTimeMillis()

    @Test
    fun `when the Mac is Apple silicon then the update is the arm64 DMG`() {
        assertEquals("Downstep-mac.dmg", macInstaller("aarch64").assetName)
        assertEquals("Downstep-mac.dmg", macInstaller("arm64").assetName)
    }

    @Test
    fun `when the Mac is Intel then the update is the Intel DMG`() {
        assertEquals("Downstep-mac-intel.dmg", macInstaller("x86_64").assetName)
        assertEquals("Downstep-mac-intel.dmg", macInstaller("amd64").assetName)
    }

    @Test
    fun `when the architecture is unknown then there is no file and the update is a link only`() {
        assertNull(macInstaller("riscv64").assetName)
        assertNull(macInstaller("").assetName)
    }

    @Test
    fun `when the app is on Windows then the architecture does not change the file`() {
        val installer = DesktopUpdateInstaller(
            AppInstallation.WindowsFolder(folder.newFolder("Downstep")), workDir, ConsoleLogger(), architecture = "aarch64",
        )

        assertEquals("Downstep-windows-x64.zip", installer.assetName)
    }

    private fun macInstaller(architecture: String) = DesktopUpdateInstaller(
        AppInstallation.MacBundle(File(folder.root, "Downstep.app")), workDir, ConsoleLogger(), architecture = architecture,
    )

    @Test
    fun `when nothing is prepared then the swap does not start and the app must not quit`() {
        val installer = DesktopUpdateInstaller(AppInstallation.WindowsFolder(folder.newFolder("Downstep")), workDir, ConsoleLogger())

        assertFailsWith<IllegalStateException> { installer.startSwap() }
        assertFalse(File(workDir, "replace-app.log").exists())
    }

    @Test
    fun `when a Windows update was prepared over an hour ago and never swapped then it goes`() {
        val installed = folder.newFolder("Apps", "Downstep")
        val staged = staged(File(installed.parentFile, "Downstep.update"), ageMillis = TWO_HOURS)

        DesktopUpdateInstaller.discardAbandoned(AppInstallation.WindowsFolder(installed), workDir, now)

        assertFalse(staged.exists())
        assertTrue(installed.exists())
        // Renamed before it was deleted: nothing of it is left under either name.
        assertEquals(listOf("Downstep"), installed.parentFile.list()?.toList())
    }

    @Test
    fun `when the Windows update was prepared recently then it stays, a swap may be moving it`() {
        val installed = folder.newFolder("Apps", "Downstep")
        val staged = staged(File(installed.parentFile, "Downstep.update"), ageMillis = TEN_MINUTES)

        DesktopUpdateInstaller.discardAbandoned(AppInstallation.WindowsFolder(installed), workDir, now)

        assertTrue(staged.exists())
    }

    @Test
    fun `on macOS a prepared update stays, there is no lock to rule out a swap`() {
        val bundle = folder.newFolder("Applications", "Downstep.app")
        val staged = staged(File(workDir, "Downstep.app"), ageMillis = TWO_HOURS)

        DesktopUpdateInstaller.discardAbandoned(AppInstallation.MacBundle(bundle), workDir, now)

        assertTrue(staged.exists())
    }

    @Test
    fun `when the Windows copy of an earlier attempt cannot be deleted then it is set aside and the update goes on`() {
        val installed = folder.newFolder("Apps", "Downstep")
        val leftover = staged(File(installed.parentFile, "Downstep.update"), ageMillis = 0)
        // Stands in for a folder Windows will not delete: here a folder whose files cannot be removed.
        val stuck = File(leftover, "app").apply { setWritable(false) }
        assumeTrue(!stuck.canWrite())
        try {
            DesktopUpdateInstaller(AppInstallation.WindowsFolder(installed), workDir, ConsoleLogger()).prepare(windowsZip("1.0.4"), "1.0.4")

            assertTrue("java-options=-Dslowdowner.version=1.0.4" in File(newCopy(installed), "app/Downstep.cfg").readLines())
            val aside = installed.parentFile.listFiles { file -> file.name.startsWith("Downstep.update.discarded-") }.orEmpty()
            assertEquals(1, aside.size)
            assertFalse(leftover.exists())
        } finally {
            installed.parentFile.walk().forEach { it.setWritable(true) }
        }
    }

    @Test
    fun `when an earlier attempt left its copy then the new one never takes that name`() {
        val installed = folder.newFolder("Apps", "Downstep")
        val oldName = staged(File(installed.parentFile, "Downstep.update"), ageMillis = 0)
        val installer = DesktopUpdateInstaller(AppInstallation.WindowsFolder(installed), workDir, ConsoleLogger())

        // Back to back, as fast as a test can: the names must still differ.
        installer.prepare(windowsZip("1.0.4"), "1.0.4")
        val first = newCopy(installed)
        installer.prepare(windowsZip("1.0.4"), "1.0.4")
        val second = newCopy(installed)

        assertFalse(oldName.exists())
        assertFalse(first.exists())
        assertTrue("java-options=-Dslowdowner.version=1.0.4" in File(second, "app/Downstep.cfg").readLines())
    }

    @Test
    fun `what the user keeps next to the app is never taken for an update copy`() {
        val installed = folder.newFolder("Apps", "Downstep")
        val notes = File(installed.parentFile, "Downstep.update-notes").apply { mkdirs() }
        val file = File(installed.parentFile, "Downstep.update-123").apply { writeText("mine") }
        val dash = File(installed.parentFile, "-123").apply { mkdirs() }
        val year = File(installed.parentFile, "Downstep.update-2024").apply { mkdirs() }

        DesktopUpdateInstaller(AppInstallation.WindowsFolder(installed), workDir, ConsoleLogger()).prepare(windowsZip("1.0.4"), "1.0.4")
        DesktopUpdateInstaller.discardAbandoned(AppInstallation.WindowsFolder(installed), workDir, now + TWO_HOURS)

        assertTrue(notes.isDirectory)
        assertEquals("mine", file.readText())
        assertTrue(dash.isDirectory)
        assertTrue(year.isDirectory)
    }

    @Test
    fun `on Windows a copy another program holds open never stops the next attempt`() {
        assumeTrue(isWindows)
        val installed = folder.newFolder("Apps", "Downstep")
        val logger = RecordingLogger()
        val installer = DesktopUpdateInstaller(AppInstallation.WindowsFolder(installed), workDir, logger)
        installer.prepare(windowsZip("1.0.4"), "1.0.4")
        val first = newCopy(installed)
        // DOWNSTEP-J: another program still has a file of the first copy open. RandomAccessFile opens it
        // without sharing delete, so Windows refuses to delete it, every time: the old code then failed.
        RandomAccessFile(File(first, "app/Downstep.cfg"), "r").use { _ ->
            installer.prepare(windowsZip("1.0.4"), "1.0.4")
        }

        val second = installed.parentFile.listFiles { file -> file.name.startsWith("Downstep.update-") && file.name != first.name }
            .orEmpty().single()
        assertTrue("java-options=-Dslowdowner.version=1.0.4" in File(second, "app/Downstep.cfg").readLines())
        assertTrue(logger.lines.any { it.message.startsWith("Earlier update copy") })
    }

    @Test
    fun `when the update is not the expected version then no copy stays next to the app`() {
        val installed = folder.newFolder("Apps", "Downstep")

        assertFailsWith<IOException> {
            DesktopUpdateInstaller(AppInstallation.WindowsFolder(installed), workDir, ConsoleLogger()).prepare(windowsZip("1.0.4"), "1.0.5")
        }

        assertEquals(listOf("Downstep"), installed.parentFile.list()?.toList())
    }

    @Test
    fun `when a file of the update cannot be written then the log says what and the half copy goes`() {
        val installed = folder.newFolder("Desktop", "Downstep")
        val logger = RecordingLogger()
        // A folder where the exe must go: Windows answers access denied, macOS "is a directory".
        val zip = windowsZip("1.0.4", extra = listOf("Downstep/Downstep.exe/"))

        assertFailsWith<ZipEntryWriteException> {
            DesktopUpdateInstaller(AppInstallation.WindowsFolder(installed), workDir, logger).prepare(zip, "1.0.4")
        }

        val line = logger.lines.single { it.message == "Cannot write the update" }
        assertEquals("exe", line.properties["entry"])
        assertEquals("0", line.properties["written"])
        assertEquals(if (isWindows) "accessDenied" else "other", line.properties["reason"])
        assertEquals("desktop", line.properties["folder"])
        assertEquals("none", line.properties["leftovers"])
        assertEquals("deleted", line.properties["partial"])
        assertTrue(line.properties["volume"] in setOf("ntfs", "refs", "exfat", "fat", "apfs", "other", "unknown"))
        // Keys the logger adds itself for the exception would overwrite these.
        assertTrue("error" !in line.properties && "stacktrace" !in line.properties)
        assertTrue(line.properties.values.none { File.separator in it })
        assertTrue(installed.parentFile.list().orEmpty().none { it.startsWith("Downstep.update") })
    }

    @Test
    fun `when an earlier copy cannot go and nothing can be written then the log says so`() {
        val installed = folder.newFolder("Apps", "Downstep")
        staged(File(installed.parentFile, "Downstep.update"), ageMillis = 0)
        // Stands in for a folder that takes no change at all: no delete, no rename, no new folder.
        installed.parentFile.setWritable(false)
        assumeTrue(!installed.parentFile.canWrite())
        val logger = RecordingLogger()
        try {
            assertFailsWith<ZipEntryWriteException> {
                DesktopUpdateInstaller(AppInstallation.WindowsFolder(installed), workDir, logger).prepare(windowsZip("1.0.4"), "1.0.4")
            }
        } finally {
            installed.parentFile.setWritable(true)
        }

        val line = logger.lines.single { it.message == "Cannot write the update" }
        assertEquals("kept", line.properties["leftovers"])
        assertEquals("accessDenied", line.properties["reason"])
        assertEquals("none", line.properties["partial"])
        assertTrue(logger.lines.any { it.message == "Earlier update copy kept, not deleted" })
    }

    @Test
    fun `a Windows update attempt left under the new name is discarded an hour later`() {
        val installed = folder.newFolder("Apps", "Downstep")
        val old = staged(File(installed.parentFile, "Downstep.update-1700000000000"), ageMillis = TWO_HOURS)
        val recent = staged(File(installed.parentFile, "Downstep.update-1800000000000"), ageMillis = TEN_MINUTES)

        DesktopUpdateInstaller.discardAbandoned(AppInstallation.WindowsFolder(installed), workDir, now)

        assertFalse(old.exists())
        assertTrue(recent.exists())
        assertEquals(listOf("Downstep", "Downstep.update-1800000000000"), installed.parentFile.list()?.sorted())
    }

    @Test
    fun `the app folder is told by where it lives, never by its path`() {
        fun kind(path: String) = DesktopUpdateInstaller.folderKind(File(path))

        assertEquals("desktop", kind("C:\\Users\\anna\\Desktop\\Downstep"))
        assertEquals("oneDrive", kind("C:\\Users\\anna\\OneDrive\\Desktop\\Downstep"))
        assertEquals("oneDrive", kind("C:\\Users\\anna\\OneDrive - Contoso\\Downstep"))
        assertEquals("downloads", kind("C:\\Users\\anna\\Downloads\\Downstep-windows-x64\\Downstep"))
        assertEquals("documents", kind("/Users/anna/Documents/Downstep"))
        assertEquals("programFiles", kind("C:\\Program Files\\Downstep"))
        assertEquals("other", kind("D:\\Music\\Downstep"))
    }

    /** The copy the last prepare() made: a "Downstep.update-<time>" folder next to the app. */
    private fun newCopy(installed: File): File =
        installed.parentFile.listFiles { file -> file.name.startsWith("Downstep.update-") }.orEmpty().single()

    /** [extra] entries come first; a name ending in "/" is a folder. */
    private fun windowsZip(version: String, extra: List<String> = emptyList()): File {
        val zip = File(folder.root, "Downstep-windows-x64.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            fun entry(name: String, text: String) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
            extra.forEach { name ->
                out.putNextEntry(ZipEntry(name))
                out.closeEntry()
            }
            entry("Downstep/Downstep.exe", "exe")
            entry(
                "Downstep/app/Downstep.cfg",
                "[Application]\napp.mainclass=com.damianogiusti.slowdowner.desktop.MainKt\n\n" +
                    "[JavaOptions]\njava-options=-Dslowdowner.version=$version\n",
            )
        }
        return zip
    }

    private fun staged(dir: File, ageMillis: Long): File {
        File(dir, "app").mkdirs()
        File(dir, "app/Downstep.cfg").writeText("app.mainclass=x")
        dir.setLastModified(now - ageMillis)
        return dir
    }

    private companion object {
        const val TEN_MINUTES = 10 * 60 * 1000L
        const val TWO_HOURS = 2 * 60 * 60 * 1000L
    }
}

private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows")
