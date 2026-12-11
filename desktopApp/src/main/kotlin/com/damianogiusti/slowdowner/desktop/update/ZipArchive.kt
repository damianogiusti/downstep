package com.damianogiusti.slowdowner.desktop.update

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream

/** The Windows release is a zip: the `Downstep` folder, plus the licenses beside it. */
internal object ZipArchive {

    /**
     * Unpacks the entries under [folder]/ into [target]. Throws if there are none. Anything this cannot
     * write on disk (a folder, a file, its bytes) throws [ZipEntryWriteException]; a damaged zip throws
     * what the zip reader throws.
     */
    fun extractFolder(zip: File, folder: String, target: File) {
        val root = target.canonicalFile
        // The copy's own folder first: a refusal there is about the place, not about an entry.
        writing(EntryLabel(FOLDER, 0)) { Files.createDirectories(root.toPath()) }
        var count = 0
        ZipInputStream(zip.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                // Compress-Archive writes backslashes on older PowerShell versions.
                val name = entry.name.replace('\\', '/')
                if (!name.startsWith("$folder/")) continue
                val file = File(root, name.removePrefix("$folder/")).canonicalFile
                // An entry like ../../x must never land outside the target.
                if (!file.path.startsWith(root.path + File.separator) && file != root) throw IOException("Bad entry in the zip")
                if (entry.isDirectory || name.endsWith("/")) {
                    // Not mkdirs(): its false hides why, and the next file would fail as "not found".
                    writing(EntryLabel(FOLDER, count)) { Files.createDirectories(file.toPath()) }
                } else {
                    writing(EntryLabel(FOLDER, count)) { Files.createDirectories(file.parentFile.toPath()) }
                    writeEntry(input, file, EntryLabel(entryKind(name), count))
                    count++
                }
            }
        }
        if (count == 0) throw IOException("No $folder folder in the zip")
    }

    /** Only the writes are wrapped: a read error is a damaged zip, not a file Windows refused. */
    private fun writeEntry(input: InputStream, file: File, label: EntryLabel) {
        // NIO, not FileOutputStream: errors come typed (access denied, not found) instead of as text in
        // the language of Windows.
        val output = writing(label) { Files.newOutputStream(file.toPath()) }
        writing(label) {
            output.use { out ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val read = try {
                        input.read(buffer)
                    } catch (e: IOException) {
                        throw ZipReadException(e)
                    }
                    if (read < 0) break
                    out.write(buffer, 0, read)
                }
            }
        }
    }

    private inline fun <T> writing(label: EntryLabel, block: () -> T): T = try {
        block()
    } catch (e: ZipReadException) {
        throw e.reason
    } catch (e: IOException) {
        throw ZipEntryWriteException(label.kind, label.written, e)
    }

    /** What a failed write reports: the kind of entry, and how many files were written before it. */
    private data class EntryLabel(val kind: String, val written: Int)

    /** Carries a read error past [writing] unchanged. */
    private class ZipReadException(val reason: IOException) : IOException(reason)

    private const val FOLDER = "folder"
    private const val BUFFER_BYTES = 64 * 1024
}

/**
 * Writing an entry of the zip failed: which kind of entry, after how many files were written. The
 * message names only the kind: a count in it would make each report a title of its own.
 */
internal class ZipEntryWriteException(val kind: String, val written: Int, cause: IOException) :
    IOException("Cannot write the update (entry: $kind)", cause)

/** Few values on purpose: they become a log property. A name or a path never does. */
internal fun entryKind(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "exe" -> "exe"
    "dll" -> "dll"
    "jar" -> "jar"
    "cfg" -> "cfg"
    else -> "other"
}
