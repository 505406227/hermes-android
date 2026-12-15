package app.hermes.android

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit

private const val UUID_NAME = "[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
internal val speechRecordingName = Regex("stt_$UUID_NAME[.]m4a")
internal val speechPlaybackName = Regex("tts_$UUID_NAME[.](?:mp3|mpeg|wav|ogg|m4a|mp4|aac|webm)")

/** Activity results can survive a process restart. Only an unpublished .part can expire by age. */
internal enum class TemporaryArea(
    val label: String,
) {
    Audio("语音临时文件"),
    Imports("未完成的附件导入"),
    Exports("未完成的导出"),
}

/** Recorder, retry, player and unpublished writes keep ownership until release or discard. */
internal object TemporaryUse {
    private val active = mutableSetOf<File>()

    @Synchronized
    fun reserve(file: File) {
        check(active.add(file))
    }

    @Synchronized
    fun release(file: File) {
        active.remove(file)
    }

    @Synchronized
    fun discard(file: File?) {
        if (file != null) {
            runCatching { file.delete() }
            active.remove(file)
        }
    }

    @Synchronized
    fun idle(file: File): Boolean = file !in active
}

/** Complete the private copy before giving a content URI or file name to another activity. */
internal fun writeStagedDocument(
    target: File,
    bytes: ByteArray,
) = writeStagedDocument(target) { it.writeBytes(bytes) }

internal fun writeStagedDocument(
    target: File,
    write: (File) -> Unit,
) {
    val pending = File(target.parentFile, target.nameWithoutExtension + ".part")
    TemporaryUse.reserve(pending)
    var created = false
    try {
        created = pending.createNewFile()
        check(created)
        write(pending)
        if (!pending.renameTo(target)) throw IOException("无法保存导出副本")
    } finally {
        if (created) TemporaryUse.discard(pending) else TemporaryUse.release(pending)
    }
}

internal class ReviewedTemp(
    val file: File,
    val area: TemporaryArea,
    val size: Long,
    val modified: Long,
    val key: Any?,
) {
    fun matches(other: ReviewedTemp?) =
        other != null &&
            file == other.file &&
            area == other.area &&
            size == other.size &&
            modified == other.modified &&
            key == other.key
}

internal class TemporaryGroup(
    val area: TemporaryArea,
    val files: List<ReviewedTemp>,
) {
    val bytes = files.sumOf { it.size }
}

internal class TemporaryReview(
    val groups: List<TemporaryGroup>,
    val incomplete: Boolean,
) {
    val bytes = groups.sumOf { it.bytes }
}

internal class TemporaryRemoval(
    val removed: Long,
    val skipped: Int,
)

internal class TemporaryFiles(
    cache: File,
    files: File,
) {
    private class Directory(
        val path: File,
        val area: TemporaryArea,
        val name: Regex,
    ) {
        fun accessible(): Boolean = path.isDirectory && !Files.isSymbolicLink(path.toPath())

        fun read(
            file: File,
            before: Long,
        ): ReviewedTemp? {
            if (file.parentFile != path || !name.matches(file.name) || !TemporaryUse.idle(file)) return null
            val attr = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val modified = attr.lastModifiedTime().toMillis()
            if (!attr.isRegularFile || modified <= 0 || modified >= before || attr.size() <= 0L) return null
            return ReviewedTemp(file, area, attr.size(), modified, attr.fileKey())
        }
    }

    private val directories =
        listOf(
            Directory(File(cache, "voice_dictation"), TemporaryArea.Audio, speechRecordingName),
            Directory(
                File(cache, "listening_tts"),
                TemporaryArea.Audio,
                speechPlaybackName,
            ),
            Directory(File(cache, "voice_tts_tmp"), TemporaryArea.Audio, Regex("tts-$UUID_NAME[.](?:mp3|wav|ogg|m4a|aac|webm)")),
            Directory(File(files, "composer-attachments"), TemporaryArea.Imports, Regex("import-[0-9-]+[.]part")),
            Directory(File(cache, "group-downloads"), TemporaryArea.Exports, Regex("save-$UUID_NAME[.]part")),
            Directory(File(cache, "transcript-shares"), TemporaryArea.Exports, Regex("excerpt-$UUID_NAME[.]part")),
            Directory(File(cache, "transcript-previews"), TemporaryArea.Exports, Regex("preview-$UUID_NAME[.]part")),
        )

    private fun cutoff() = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)

    fun inspect(): TemporaryReview {
        val eligible = mutableListOf<ReviewedTemp>()
        val before = cutoff()
        var unavailable = false
        for (directory in directories) {
            if (!directory.path.exists()) continue
            val children = if (directory.accessible()) directory.path.listFiles() else null
            if (children == null) {
                unavailable = true
                continue
            }
            for (file in children) {
                try {
                    directory.read(file, before)?.let(eligible::add)
                } catch (_: IOException) {
                    unavailable = true
                }
            }
        }
        val groups =
            eligible
                .groupBy { it.area }
                .map { (area, items) -> TemporaryGroup(area, items) }
                .sortedByDescending { it.bytes }
        return TemporaryReview(groups, unavailable)
    }

    fun remove(
        reviewed: TemporaryReview,
        selected: Set<TemporaryArea>,
        current: () -> Boolean,
    ): TemporaryRemoval {
        var removed = 0L
        var skipped = 0
        for (group in reviewed.groups) {
            if (group.area !in selected) continue
            for (item in group.files) {
                val directory = directories.singleOrNull { it.path == item.file.parentFile && it.area == item.area }
                val deleted =
                    runCatching {
                        synchronized(TemporaryUse) {
                            directory != null &&
                                directory.accessible() &&
                                item.matches(directory.read(item.file, cutoff())) &&
                                current() &&
                                item.file.delete()
                        }
                    }.getOrDefault(false)
                if (deleted) removed += item.size else skipped++
            }
        }
        return TemporaryRemoval(removed, skipped)
    }
}
