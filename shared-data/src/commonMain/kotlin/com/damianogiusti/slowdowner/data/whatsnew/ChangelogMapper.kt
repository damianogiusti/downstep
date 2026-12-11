package com.damianogiusti.slowdowner.data.whatsnew

import com.damianogiusti.slowdowner.data.update.ReleaseNotes
import com.damianogiusti.slowdowner.domain.update.AppVersion
import com.damianogiusti.slowdowner.domain.whatsnew.ChangelogSection

/**
 * desktopApp/CHANGELOG.txt: a header, then a heading "## 1.2.0" per version, each followed by "- " lines.
 * Text before the first heading, and headings that are not a version, are not changes.
 *
 * A version may have a name: a line in bold before its changes, "**The Stem Update**". The heading
 * stays "## 1.5.0" alone: the release workflow and the update dialog of older versions look for it,
 * and they skip a line that is not a change, so they keep working and only this popup shows the name.
 */
object ChangelogMapper {
    private val HEADING = Regex("""^##\s+(\S+)\s*$""")
    private val NAME = Regex("""^\*\*(.+)\*\*$""")

    fun toSections(text: String): List<ChangelogSection> {
        val sections = mutableListOf<ChangelogSection>()
        var version: AppVersion? = null
        var lines = mutableListOf<String>()
        var name: String? = null
        fun close() {
            version?.let { sections += ChangelogSection(it, lines, name) }
            lines = mutableListOf()
            name = null
        }
        text.lines().map { it.trim() }.forEach { line ->
            val heading = HEADING.find(line)
            when {
                heading != null -> {
                    close()
                    version = AppVersion.parse(heading.groupValues[1])
                }
                // Only before the changes, and only the first: bold further down is not a name.
                version != null && name == null && lines.isEmpty() && NAME.matches(line) -> {
                    name = ReleaseNotes.plain(NAME.find(line)?.groupValues?.get(1).orEmpty()).ifEmpty { null }
                }
                version != null && ReleaseNotes.BULLET.containsMatchIn(line) -> {
                    val plain = ReleaseNotes.plain(line.replaceFirst(ReleaseNotes.BULLET, ""))
                    if (plain.isNotEmpty()) lines += plain
                }
            }
        }
        close()
        return sections
    }
}
