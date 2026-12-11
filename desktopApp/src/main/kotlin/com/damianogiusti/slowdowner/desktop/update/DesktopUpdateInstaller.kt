package com.damianogiusti.slowdowner.desktop.update

import com.damianogiusti.slowdowner.data.update.UpdateInstaller
import com.damianogiusti.slowdowner.logging.Logger
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileStore
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The app downloads its update itself, and that is what keeps macOS and Windows quiet: a browser
 * marks downloaded files (quarantine on macOS, "Mark of the Web" on Windows), and a marked app asks
 * for approval again. A file written by the app carries no mark, so the new version opens like the
 * old one did.
 *
 * The swap happens in a small script after the app quits: a running app cannot replace its own
 * files safely (Windows locks them, macOS caches code signatures by file). The script never deletes
 * the old app: it goes to the Trash or the Recycle Bin, where the user can still get it back.
 * [trashDir] stands in for those in tests.
 *
 * [prepare] only stages and checks; [startSwap] starts the script, once the user has read that the app
 * closes and opens again by itself. The script waits a limited time for the app to quit.
 */
class DesktopUpdateInstaller(
    private val installation: AppInstallation?,
    private val workDir: File,
    private val logger: Logger,
    private val processId: Long = ProcessHandle.current().pid(),
    private val trashDir: File? = null,
    private val architecture: String = System.getProperty("os.arch").orEmpty(),
) : UpdateInstaller {

    // The command of the last prepare(): set on the IO thread, read when the user confirms.
    @Volatile
    private var pendingSwap: List<String>? = null

    override val assetName: String? = when (installation) {
        is AppInstallation.MacBundle -> macAsset(architecture)
        is AppInstallation.WindowsFolder -> WINDOWS_ASSET
        null -> null
    }

    override fun prepare(download: File, version: String) {
        pendingSwap = null
        workDir.mkdirs()
        when (installation) {
            is AppInstallation.MacBundle -> prepareMac(installation.bundle, download, version)
            is AppInstallation.WindowsFolder -> prepareWindows(installation.folder, download, version)
            null -> error("This app cannot replace itself")
        }
    }

    private fun prepareMac(bundle: File, dmg: File, version: String) {
        val staged = stagedCopy(AppInstallation.MacBundle(bundle), workDir)
        staged.deleteTree()
        DiskImage.copyApp(dmg, staged, logger)
        checkApp(File(staged, "Contents/app"), version)
        // Checks the whole bundle against its signature: a damaged copy would not open.
        run("codesign", "--verify", "--deep", "--strict", staged.path)
        val script = script("replace-app.sh")
        pendingSwap = listOf("/bin/sh", script.path, processId.toString(), staged.path, bundle.path) + listOfNotNull(trashDir?.path)
    }

    private fun prepareWindows(folder: File, zip: File, version: String) {
        val base = stagedCopy(AppInstallation.WindowsFolder(folder), workDir)
        val leftovers = clearEarlierCopies(base)
        // A new folder each time, never the name an earlier attempt used. DOWNSTEP-J: a second Install,
        // a minute after the first, deleted the first copy without an error, then got "access denied"
        // writing in its place. Most likely another program (Explorer, the search indexer, an antivirus
        // scanning the new exe and DLLs) still had the old folder open: Windows keeps such a folder
        // "delete pending", and its name cannot be used again until that program lets go.
        val staged = File(base.parentFile, base.name + "-" + nextStamp())
        // Before the copy: once it is complete, nothing may fail and leave a runnable app behind.
        val script = script("replace-app.ps1")
        try {
            // The zip has a Downstep folder, whatever name the user gave to theirs.
            ZipArchive.extractFolder(zip, APP_NAME, staged)
            checkApp(File(staged, "app"), version)
            if (!File(staged, "$APP_NAME.exe").isFile) throw IOException("No $APP_NAME.exe in the update")
        } catch (e: Exception) {
            // A half-written copy must not stay next to the user's app, with an exe someone could open.
            val partial = removePartial(staged)
            if (e is ZipEntryWriteException) {
                // No path: which entry, how far it got, why, where the app lives, what was there before.
                // Not "error": the logger already uses that key for the exception itself.
                logger.w(
                    "Cannot write the update",
                    e,
                    mapOf(
                        "entry" to e.kind,
                        "written" to writtenBucket(e.written),
                        "reason" to reasonKind(e.cause),
                        "folder" to folderKind(folder),
                        "volume" to volumeKind(folder),
                        "leftovers" to leftovers.value,
                        "partial" to partial,
                    ),
                )
            }
            throw e
        }
        pendingSwap = listOf(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass",
            "-File", script.path, "-ProcessId", processId.toString(), "-NewApp", staged.path, "-Target", folder.path,
        ) + (trashDir?.let { listOf("-TrashDir", it.path) } ?: emptyList())
    }

    /**
     * Copies left by earlier attempts go if they can. One that holds something Windows will not
     * delete now (a file another program has open) is set aside under the discarded name, which
     * [discardAbandoned] deletes at a later start; if even that fails, it stays for that cleanup. The
     * new copy takes a name of its own, so none of this can stop the update.
     * Returns how it went, for the log: the worst outcome over all the copies.
     */
    private fun clearEarlierCopies(base: File): Leftovers {
        val parent = base.parentFile ?: return Leftovers.NONE
        val earlier = parent.listFiles { file -> isStagedCopy(base, file) }.orEmpty()
        return earlier.map { copy ->
            try {
                copy.deleteTree()
                Leftovers.DELETED
            } catch (e: IOException) {
                // Gone meanwhile: the discard-update thread of this start took it first.
                if (!copy.exists()) return@map Leftovers.DELETED
                if (copy.renameTo(File(parent, base.name + DISCARDED + nextStamp()))) {
                    logger.w("Earlier update copy set aside, not deleted", e)
                    Leftovers.SET_ASIDE
                } else {
                    logger.w("Earlier update copy kept, not deleted", e)
                    Leftovers.KEPT
                }
            }
        }.maxOrNull() ?: Leftovers.NONE
    }

    /** What became of the copies of earlier attempts, from best to worst: the order compares them. */
    private enum class Leftovers(val value: String) {
        NONE("none"),
        DELETED("deleted"),
        SET_ASIDE("setAside"),
        KEPT("kept"),
    }

    /** Removes what a failed attempt wrote, if it can: deleted, kept, or none if nothing was written. */
    private fun removePartial(staged: File): String {
        if (!staged.exists()) return "none"
        return try {
            staged.deleteTree()
            "deleted"
        } catch (_: IOException) {
            // Left for the next Install or for discardAbandoned, an hour later.
            "kept"
        }
    }

    override fun startSwap() {
        val process = start(pendingSwap ?: error("No update prepared"))
        pendingSwap = null
        // The app quits right after this: on Windows the lock must already be held by then, or a copy
        // opened at once would not see it. A slow PowerShell gets a few seconds; past them, it goes on.
        if (installation is AppInstallation.WindowsFolder) waitForLock(process)
    }

    private fun waitForLock(process: Process) {
        repeat(LOCK_WAIT_STEPS) {
            if (UpdateSwapFiles.isSwapRunning(workDir)) return
            if (!process.isAlive) throw IOException("The swap script ended (${process.exitValue()})")
            Thread.sleep(LOCK_WAIT_STEP_MS)
        }
    }

    /** The launcher settings name our main class and the expected version: the right app, the right release. */
    private fun checkApp(appDir: File, version: String) {
        val config = appDir.listFiles { file -> file.extension == "cfg" }?.firstOrNull()
            ?: throw IOException("No launcher settings in the update")
        val lines = config.readLines()
        if ("app.mainclass=$MAIN_CLASS" !in lines) throw IOException("The update is not Downstep")
        if (lines.none { it == "java-options=-D$VERSION_PROPERTY=$version" }) throw IOException("The update is not version $version")
    }

    private fun script(name: String): File {
        val target = File(workDir, name)
        val source = javaClass.getResourceAsStream("/update/$name") ?: error("Missing script $name")
        source.use { input -> target.outputStream().use { input.copyTo(it) } }
        return target
    }

    /**
     * Runs on after the app quits. Its output goes to a log next to it. It starts in [workDir]: started
     * in the app's folder, as it inherited from an app opened in Explorer, Windows would refuse to
     * rename that folder. A script that ends at once (blocked by a policy or an antivirus) throws:
     * the app must not quit for an update that will not come.
     */
    private fun start(command: List<String>): Process {
        val log = File(workDir, "replace-app.log")
        val process = ProcessBuilder(command)
            .directory(workDir)
            .redirectErrorStream(true)
            .redirectOutput(log)
            .redirectInput(ProcessBuilder.Redirect.from(nullDevice()))
            .start()
        // A working script is still waiting for the app to quit. Its output stays in the log: it names
        // the user's folders, which never go to the crash reports.
        if (process.waitFor(SCRIPT_ALIVE_CHECK_MS, TimeUnit.MILLISECONDS)) {
            throw IOException("The swap script ended at once (${process.exitValue()})")
        }
        return process
    }

    private fun nullDevice() = File(if (File.separatorChar == '\\') "NUL" else "/dev/null")

    companion object {
        const val APP_NAME = "Downstep"
        const val MAC_ASSET = "Downstep-mac.dmg"
        const val MAC_INTEL_ASSET = "Downstep-mac-intel.dmg"
        const val WINDOWS_ASSET = "Downstep-windows-x64.zip"
        const val VERSION_PROPERTY = "slowdowner.version"
        private const val MAIN_CLASS = "com.damianogiusti.slowdowner.desktop.MainKt"
        private const val SCRIPT_ALIVE_CHECK_MS = 1_000L
        private const val LOCK_WAIT_STEPS = 25
        private const val LOCK_WAIT_STEP_MS = 200L

        /**
         * An unknown architecture gets no file: the update is offered as a link to the release page, and
         * the same goes for a release with no file of this name (older releases have no Intel DMG).
         */
        internal fun macAsset(architecture: String): String? = when (architecture.lowercase()) {
            "aarch64", "arm64" -> MAC_ASSET
            "x86_64", "amd64" -> MAC_INTEL_ASSET
            else -> null
        }

        /**
         * Where [prepare] puts the new app. Next to the installed folder on Windows: on the same disk, the
         * swap is two renames. There it is the base of the name: each attempt adds "-<time>" to it.
         */
        internal fun stagedCopy(installation: AppInstallation, workDir: File): File = when (installation) {
            is AppInstallation.MacBundle -> File(workDir, installation.bundle.name)
            is AppInstallation.WindowsFolder -> File(installation.folder.parentFile, installation.folder.name + ".update")
        }

        /**
         * A copy prepared and never swapped in ("Later", then a normal quit) would stay forever next to
         * the user's folder, and run if someone opened it. Windows only, where the update lock rules out
         * a swap running now (call it after that check), and only an hour after it was prepared, so it
         * is never the copy a swap is moving. On macOS it stays in the cache until the next update.
         */
        fun discardAbandoned(installation: AppInstallation?, workDir: File, nowMillis: Long = System.currentTimeMillis()) {
            if (installation !is AppInstallation.WindowsFolder) return
            val base = stagedCopy(installation, workDir)
            val parent = base.parentFile ?: return
            parent.listFiles { file -> isStagedCopy(base, file) }.orEmpty()
                .filter { nowMillis - it.lastModified() >= ABANDONED_AFTER_MS }
                .forEachIndexed { index, staged ->
                    // Renamed first, in one step: this never deletes a file of a copy an Install is writing.
                    staged.renameTo(File(parent, base.name + DISCARDED + nowMillis + "-" + index))
                }
            parent.listFiles { file -> file.name.startsWith(base.name + DISCARDED, ignoreCase = true) }
                ?.forEach { runCatching { it.deleteTree() } }
        }

        /**
         * A folder of an update attempt: "Downstep.update" (1.4.0 and earlier) or "Downstep.update-<time>".
         * Never a discarded one, never a file, never anything else the user keeps next to the app. Windows
         * names ignore case, and the app may have been started through a path cased differently.
         */
        private fun isStagedCopy(base: File, file: File): Boolean {
            if (!file.isDirectory || !file.name.startsWith(base.name, ignoreCase = true)) return false
            val rest = file.name.substring(base.name.length)
            return rest.isEmpty() || STAMPED.matches(rest)
        }

        // The milliseconds of nextStamp(), 13 digits until the year 2286: a folder of the user's like
        // "Downstep.update-2024" is never taken for a copy.
        private val STAMPED = Regex("-\\d{13}")

        // Unique within the process even for two attempts in the same millisecond.
        private val lastStamp = AtomicLong()

        private fun nextStamp(): Long = lastStamp.updateAndGet { maxOf(it + 1, System.currentTimeMillis()) }

        private fun writtenBucket(count: Int): String = when {
            count == 0 -> "0"
            count <= 10 -> "1-10"
            else -> "over10"
        }

        /** The Windows error, typed by NIO. A sharing violation has no type of its own: it is "other". */
        private fun reasonKind(error: Throwable?): String = when (error) {
            is AccessDeniedException -> "accessDenied"
            is NoSuchFileException -> "notFound"
            is FileAlreadyExistsException -> "exists"
            else -> "other"
        }

        /**
         * The file system the app folder is on, or "removable" for a USB stick or a card. A network
         * drive reports the file system of the server, so it is not told apart.
         */
        private fun volumeKind(folder: File): String = try {
            val store = Files.getFileStore(folder.toPath())
            if (isRemovable(store)) return "removable"
            when (store.type().lowercase()) {
                "ntfs" -> "ntfs"
                "refs" -> "refs"
                "exfat" -> "exfat"
                "fat", "fat32", "vfat", "msdos" -> "fat"
                "apfs", "hfs" -> "apfs"
                else -> "other"
            }
        } catch (_: IOException) {
            "unknown"
        }

        // Windows only: other systems do not know the attribute.
        private fun isRemovable(store: FileStore): Boolean = try {
            store.getAttribute("volume:isRemovable") == true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }

        /**
         * Where the app folder lives, as a word: the user's own folders are where an antivirus or
         * Controlled folder access may get in the way, OneDrive where files sync while they are written,
         * Program Files where the user cannot write. The known folders keep English names on disk whatever
         * the language of Windows; OneDrive's own folders may not, so OneDrive is told apart first.
         */
        internal fun folderKind(folder: File): String {
            val parts = folder.path.split('\\', '/').map { it.lowercase() }
            return when {
                parts.any { it == "program files" || it == "program files (x86)" } -> "programFiles"
                parts.any { it == "onedrive" || it.startsWith("onedrive - ") } -> "oneDrive"
                "desktop" in parts -> "desktop"
                "downloads" in parts -> "downloads"
                "documents" in parts -> "documents"
                else -> "other"
            }
        }

        private const val DISCARDED = ".discarded-"

        private const val ABANDONED_AFTER_MS = 60 * 60 * 1000L

        /** Runs a command to the end; throws with its output if it fails or hangs. */
        internal fun run(vararg command: String): String {
            // Output to a file, not a pipe: reading a pipe would wait for the end and skip the timeout.
            val output = File.createTempFile("downstep-command", ".txt")
            try {
                val process = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(output).start()
                if (!process.waitFor(COMMAND_TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
                    process.destroyForcibly()
                    throw IOException("${command.first()} did not finish")
                }
                val text = output.readText()
                if (process.exitValue() != 0) throw IOException("${command.first()} failed (${process.exitValue()}): ${text.trim()}")
                return text
            } finally {
                output.delete()
            }
        }

        private const val COMMAND_TIMEOUT_MINUTES = 5L
    }
}
