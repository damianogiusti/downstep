package com.damianogiusti.slowdowner.data.library

/**
 * Why a YouTube link is not one video. NewPipe imports only a video: a search page, a channel or a
 * playlist without a video reached it and failed as "URL not accepted".
 */
internal enum class NotSingleVideoReason {
    SEARCH,
    PLAYLIST,
    CHANNEL,
    OTHER,
    ;

    /** The `reason` property of the log. */
    val logValue: String get() = name.lowercase()
}

/**
 * Null when [url] names one video: `watch?v=` (also on `m.` and `music.`, also with a playlist),
 * `youtu.be/<id>`, `shorts/<id>`, `live/<id>`, `embed/<id>`, `v/<id>`. NewPipe checks the id itself,
 * so only its presence is checked here.
 */
internal fun notSingleVideoReason(url: String): NotSingleVideoReason? {
    val match = LINK.find(url) ?: return NotSingleVideoReason.OTHER
    val (host, path, query) = match.destructured
    val segments = path.split('/').filter { it.isNotEmpty() }
    val parameters = query.split('&')
    val first = segments.firstOrNull()
    return when {
        host == "youtu.be" -> if (first.isVideoId()) null else NotSingleVideoReason.OTHER
        first == "watch" -> when {
            parameters.any { it.startsWith("v=") && it.removePrefix("v=").isVideoId() } -> null
            parameters.any { it.startsWith("list=") } -> NotSingleVideoReason.PLAYLIST
            else -> NotSingleVideoReason.OTHER
        }
        first in VIDEO_PATHS -> if (segments.getOrNull(1).isVideoId()) null else NotSingleVideoReason.OTHER
        first == "results" -> NotSingleVideoReason.SEARCH
        first == "playlist" -> NotSingleVideoReason.PLAYLIST
        first in CHANNEL_PATHS || first?.startsWith("@") == true -> NotSingleVideoReason.CHANNEL
        else -> NotSingleVideoReason.OTHER
    }
}

private fun String?.isVideoId(): Boolean = this != null && VIDEO_ID.matches(this)

private val LINK = Regex("""^https?://(?:(?:www|m|music)\.)?(youtube\.com|youtu\.be)(/[^?#]*)?(?:\?([^#]*))?""")
private val VIDEO_ID = Regex("""[A-Za-z0-9_-]+""")
private val VIDEO_PATHS = setOf("shorts", "live", "embed", "v")
private val CHANNEL_PATHS = setOf("channel", "c", "user")
