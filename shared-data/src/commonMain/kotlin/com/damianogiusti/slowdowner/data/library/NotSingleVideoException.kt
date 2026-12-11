package com.damianogiusti.slowdowner.data.library

/**
 * The link is from YouTube but is not one video: a search page, a channel, a playlist without a
 * video. The user picked the wrong link; nothing on our side to fix. [reason] is a log value.
 */
class NotSingleVideoException(val reason: String) : Exception("The link is not one video")
