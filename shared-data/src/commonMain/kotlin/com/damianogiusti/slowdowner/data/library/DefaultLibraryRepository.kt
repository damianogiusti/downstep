package com.damianogiusti.slowdowner.data.library

import com.damianogiusti.slowdowner.data.logging.failure
import com.damianogiusti.slowdowner.domain.export.ExportedFile
import com.damianogiusti.slowdowner.domain.library.ImportProgress
import com.damianogiusti.slowdowner.domain.library.ImportResult
import com.damianogiusti.slowdowner.domain.library.LibraryTrack
import com.damianogiusti.slowdowner.domain.library.LibraryRepository
import com.damianogiusti.slowdowner.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

class DefaultLibraryRepository(
    private val store: LibraryStore,
    private val youTube: YouTubeStreamDataSource,
    private val http: HttpFileDataSource,
    private val documents: DocumentDataSource,
    private val containers: MediaContainerDataSource,
    private val dispatcher: CoroutineDispatcher, // injected (IO); swap in tests
    // The user only sees a generic message: the log keeps the real cause.
    private val logger: Logger,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) : LibraryRepository {

    override fun observeTracks(): Flow<List<LibraryTrack>> =
        store.observe()
            .map { tracks -> tracks.map(LibraryTrackMapper::toDomain).sortedByDescending { it.addedAt } }
            .flowOn(dispatcher)

    override suspend fun remove(id: String) = withContext(dispatcher) { store.remove(id) }

    override fun findImportableUrl(text: String?): String? = youTube.findSupportedUrl(text)

    override suspend fun importFromUrl(
        url: String,
        onProgress: (ImportProgress) -> Unit,
    ): ImportResult = withContext(dispatcher) {
        val attempt = ImportAttempt(source = SOURCE_YOUTUBE, url = url)
        mapErrors(onIoError = ImportResult.NetworkError, attempt = attempt) { importVideoWithRetries(attempt, url, onProgress) }
    }

    /**
     * YouTube refuses the stream URL of about one resolve in three, whatever the video or the format:
     * it serves the first minute and answers 403 to the rest. That URL stays refused, so asking for it
     * again is useless, but each new resolve gets a new URL with the same odds. The refusal comes with
     * the first chunk, so a try costs a second or two and no download. The last refusal goes to mapErrors.
     */
    private suspend fun importVideoWithRetries(
        attempt: ImportAttempt,
        url: String,
        onProgress: (ImportProgress) -> Unit,
    ): LibraryTrackDto {
        while (true) {
            // Resolving is blocking: a cancelled import stops here, not after the next resolve.
            currentCoroutineContext().ensureActive()
            attempt.count++
            try {
                return importVideo(url, onProgress)
            } catch (e: HttpStatusException) {
                if (e.status !in STREAM_REFUSED_STATUSES || attempt.count == MAX_STREAM_ATTEMPTS) throw e
                logger.w(
                    "Import stream refused, resolving again",
                    properties = mapOf("source" to SOURCE_YOUTUBE, "status" to e.status.toString(), "attempt" to attempt.count.toString()),
                )
            }
        }
    }

    private suspend fun importVideo(url: String, onProgress: (ImportProgress) -> Unit): LibraryTrackDto {
        onProgress(ImportProgress.Resolving)
        val audio = youTube.resolve(url)
        val id = "yt_${audio.id}"
        store.find(id)?.let { return it }

        // Stream URLs expire within hours: keep the file, never the URL.
        val target = store.fileFor(id, audio.extension)
        withPlayableFile(target) { download ->
            http.download(audio.streamUrl, download) { done, total ->
                onProgress(ImportProgress.Downloading(audio.title, done, total))
            }
        }
        return LibraryTrackDto(id, audio.title, target.path, url, now()).also { store.add(it) }
    }

    override suspend fun importDocument(contentUri: String): ImportResult = withContext(dispatcher) {
        mapErrors(onIoError = ImportResult.Unavailable, attempt = ImportAttempt(source = SOURCE_FILE, url = null)) {
            val name = documents.displayName(contentUri) ?: DEFAULT_NAME
            val id = "local_${newId()}"
            val target = store.fileFor(id, name.substringAfterLast('.', DEFAULT_EXTENSION))
            withPlayableFile(target) { copy -> documents.copy(contentUri, copy) }
            LibraryTrackDto(id, name.substringBeforeLast('.'), target.path, null, now()).also { store.add(it) }
        }
    }

    override suspend fun addRenderedTrack(file: ExportedFile, title: String): ImportResult = withContext(dispatcher) {
        mapErrors(onIoError = ImportResult.Failure(IOException("Cannot add the track")), attempt = ImportAttempt(source = SOURCE_RENDER, url = null)) {
            val rendered = File(file.path)
            val id = "local_${newId()}"
            val target = store.fileFor(id, rendered.extension.ifEmpty { DEFAULT_EXTENSION })
            // Same volume (both app-private) in practice; a copy covers the case where it is not.
            if (!rendered.renameTo(target)) {
                try {
                    rendered.copyTo(target, overwrite = true)
                } catch (e: IOException) {
                    // A copy cut short by a full disk: nothing may point to it.
                    target.delete()
                    throw e
                }
                rendered.delete()
            }
            val track = LibraryTrackDto(id, title, target.path, null, now())
            try {
                store.add(track)
            } catch (e: Exception) {
                // No row points to the file: it would never be removed.
                target.delete()
                throw e
            }
            track
        }
    }

    /**
     * Writes through [write] into a staging file, then moves it to [target] in a form the
     * engine seeks cleanly. YouTube serves MP4 audio as fragmented (DASH) files; the engine's
     * decoder needs about a second to seek in those, which is heard as a stutter on every seek
     * and loop restart. A plain MP4 with the same samples seeks instantly.
     */
    private inline fun withPlayableFile(target: File, write: (File) -> Unit) {
        val staging = File(target.path + ".staging")
        try {
            write(staging)
            if (target.extension.lowercase() in MP4_EXTENSIONS) {
                runCatching { containers.remuxToProgressiveMp4(staging, target) }
                    // Still playable as-is, only with slower seeks: better than failing the import.
                    .onFailure { error ->
                        logger.w("Remux failed, original kept", error, mapOf("extension" to target.extension.lowercase()))
                        if (!staging.renameTo(target)) throw IOException("Cannot move $staging")
                    }
            } else if (!staging.renameTo(target)) {
                throw IOException("Cannot move $staging to $target")
            }
        } finally {
            staging.delete()
        }
    }

    private inline fun mapErrors(
        onIoError: ImportResult,
        attempt: ImportAttempt,
        block: () -> LibraryTrackDto,
    ): ImportResult = try {
        val track = block()
        logger.i("Import finished", mapOf("source" to attempt.source, "extension" to File(track.filePath).extension.lowercase()))
        ImportResult.Success(LibraryTrackMapper.toDomain(track))
    } catch (e: CancellationException) {
        throw e
    } catch (e: NotSingleVideoException) {
        // The user picked a search page, a channel or a playlist: a wrong link, not a bug of ours.
        val properties = mapOf("source" to attempt.source, "reason" to e.reason) + link(attempt.url)
        logger.w("Import link is not one video", properties = properties)
        ImportResult.NotSingleVideo
    } catch (e: StreamUnavailableException) {
        // Many of these at once usually mean YouTube changed and the extractor needs an update.
        logger.w("Import unavailable", e, mapOf("source" to attempt.source) + link(attempt.url))
        ImportResult.Unavailable
    } catch (e: HttpStatusException) {
        val properties = mapOf(
            "source" to attempt.source,
            "status" to e.status.toString(),
            "attempts" to attempt.count.toString(),
        ) + link(attempt.url)
        if (e.status < HTTP_SERVER_ERROR) {
            // The stream was refused (403, 404), after every try for 403 and 410: usually YouTube
            // changed and the extractor needs an update. It is not a network error for the user.
            logger.e("Import refused by the server", e, properties)
            ImportResult.Unavailable
        } else {
            logger.w("Import server error", e, properties)
            onIoError
        }
    } catch (e: IOException) {
        // Timeouts, dropped connections, a full disk: the user's side.
        logger.w("Import I/O error", e, mapOf("source" to attempt.source) + link(attempt.url))
        onIoError
    } catch (e: Exception) {
        logger.failure("Import failed", e, mapOf("source" to attempt.source) + link(attempt.url))
        ImportResult.Failure(e)
    }

    /** What the logs of one import say about it. [url] is null for a file. */
    private class ImportAttempt(val source: String, val url: String?) {
        /** Times the video was resolved: always 0 for a file. */
        var count = 0
    }

    /**
     * Every failed link import says which video it was, so it can be tried again here. The link is
     * public; a local path never goes out (file imports have no url).
     */
    private fun link(url: String?): Map<String, String> = url?.let { mapOf("url" to videoLink(it)) }.orEmpty()

    /**
     * A pasted link can carry more than the video: a playlist (`list=`), a share token (`si=`). Only
     * the video id is kept.
     */
    private fun videoLink(url: String): String {
        val query = url.substringAfter('?', "").substringBefore('#')
        val video = query.split('&').firstOrNull { it.startsWith("v=") }
        return url.substringBefore('?').substringBefore('#') + (video?.let { "?$it" } ?: "")
    }

    private companion object {
        const val SOURCE_YOUTUBE = "youtube"
        const val SOURCE_FILE = "file"
        const val SOURCE_RENDER = "render"
        const val HTTP_SERVER_ERROR = 500
        /** Forbidden and Gone: what a stream URL that expired or was refused answers. */
        val STREAM_REFUSED_STATUSES = setOf(403, 410)
        /** With one resolve in three refused, five in a row are refused less than once in a hundred imports. */
        const val MAX_STREAM_ATTEMPTS = 5
        const val DEFAULT_NAME = "audio"
        const val DEFAULT_EXTENSION = "bin"
        val MP4_EXTENSIONS = setOf("m4a", "mp4")
    }
}
