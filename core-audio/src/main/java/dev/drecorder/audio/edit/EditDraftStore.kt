package dev.drecorder.audio.edit

import java.io.File

/**
 * Persists [EditDraft]s in the app's private storage.
 *
 * One draft per main recording: the file name is derived from the main source's
 * absolute path, so a draft is anchored to the recording the user started from.
 * The draft itself stores every clip with its own file path, which is what lets
 * an insert / merge draft reproduce the whole multi-file track on restore.
 *
 * Drafts are written atomically via a temporary file, so a process killed
 * mid-write cannot leave a corrupt draft that fails to load on the next open.
 * A draft whose main source (or any of its clip files) is gone is retired:
 * restoring clips whose audio vanished would hand the editor broken sources.
 *
 * Wire format (versioned):
 * ```
 * DRDRAFT4
 * M|<main source absolute path>
 * C|<clip file absolute path>|<startMs>|<endMs>|<fadeInMs>|<fadeOutMs>|<joinedFromLeft>|<gainPermille>
 * ...
 * ```
 *
 * Version 3 adds the join flag so a cut point the user erased after deleting
 * the stretch between two pieces stays erased when the draft reopens.
 * Version 4 adds the amplitude gain in permille; version 2 and 3 drafts load
 * with unity gain so edits in progress survive the app update.
 */
class EditDraftStore(private val directory: File) {

    private val draftsDirectory: File get() = File(directory, DIR)

    /** The file a draft anchored at [mainSource] lives in. */
    fun draftFileFor(mainSource: File): File =
        File(draftsDirectory, mainSource.absolutePath.hashCode().toString(16) + SUFFIX)

    /**
     * Saves [draft]. An empty clip list means "nothing to restore", so it removes
     * the draft instead of writing a pointless file.
     */
    fun save(draft: EditDraft): Boolean {
        if (draft.clips.isEmpty()) return remove(draft.mainSourcePath)
        val target = draftFileFor(File(draft.mainSourcePath))
        return runCatching {
            draftsDirectory.mkdirs()
            val temp = File(target.parentFile, target.name + ".tmp")
            temp.writeText(encode(draft))
            // Delete first then rename: some filesystems refuse to rename over
            // an existing target. If the delete fails we keep the old draft.
            if (target.exists() && !target.delete()) return@runCatching false
            temp.renameTo(target) || runCatching {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }.isSuccess
        }.getOrDefault(false)
    }

    /** Loads the draft anchored at [mainSource], or null if missing or unreadable. */
    fun load(mainSource: File): EditDraft? {
        val file = draftFileFor(mainSource)
        if (!file.isFile) return null
        val draft = runCatching { decode(file.readText()) }.getOrNull() ?: return null
        if (File(draft.mainSourcePath).absolutePath != mainSource.absolutePath) return null
        if (!isUsable(draft)) return null
        return draft
    }

    /** Removes the draft anchored at [mainSourcePath]. */
    fun remove(mainSourcePath: String): Boolean =
        runCatching { draftFileFor(File(mainSourcePath)).delete() }.getOrDefault(false)

    /** Every loadable draft whose main source and clip files are still on disk. */
    fun all(): List<EditDraft> {
        val dir = draftsDirectory
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { file -> file.isFile && file.name.endsWith(SUFFIX) }
            .orEmpty()
            .mapNotNull { file -> runCatching { decode(file.readText()) }.getOrNull() }
            .filter { isUsable(it) }
    }

    private fun isUsable(draft: EditDraft): Boolean =
        File(draft.mainSourcePath).isFile && draft.clips.all { File(it.file.absolutePath).isFile }

    internal fun encode(draft: EditDraft): String = buildString {
        append(HEADER).append('\n')
        append('M').append('|').append(draft.mainSourcePath).append('\n')
        draft.clips.forEach { clip ->
            append('C').append('|')
                .append(clip.file.absolutePath).append('|')
                .append(clip.startMs).append('|')
                .append(clip.endMs).append('|')
                .append(clip.fade.fadeInMs).append('|')
                .append(clip.fade.fadeOutMs).append('|')
                .append(if (clip.joinedFromLeft) "1" else "0").append('|')
                .append(clip.gainPermille).append('\n')
        }
    }

    internal fun decode(text: String): EditDraft? {
        val lines = text.lineSequence().filter { it.isNotBlank() }.toList()
        val header = lines.firstOrNull() ?: return null
        // Version 2 has six fields and no erased-seam flag; version 3 has seven
        // fields and no gain; neither should drop an edit in progress.
        if (header != HEADER && header != LEGACY_HEADER_V3 && header != LEGACY_HEADER_V2) return null
        var mainPath: String? = null
        val clips = mutableListOf<EditClip>()
        for (line in lines.drop(1)) {
            val parts = line.split('|')
            when {
                parts.firstOrNull() == "M" && parts.size == 2 -> mainPath = parts[1]
                parts.firstOrNull() == "C" && parts.size in 6..8 -> {
                    val path = parts[1]
                    val values = parts.drop(2).take(4).map { it.toLongOrNull() ?: return null }
                    val (start, end, fadeIn, fadeOut) = values
                    val joined = if (parts.size >= 7) {
                        when (parts[6]) {
                            "1" -> true
                            "0" -> false
                            else -> return null
                        }
                    } else {
                        false
                    }
                    val gain = if (parts.size == 8) {
                        parts[7].toIntOrNull()?.let { GainSpec.clamp(it) } ?: return null
                    } else {
                        GainSpec.UNITY_PERMILLE
                    }
                    if (path.isEmpty() || end < start || fadeIn < 0 || fadeOut < 0) return null
                    clips += EditClip(
                        file = File(path),
                        startMs = start,
                        endMs = end,
                        fade = FadeSpec(fadeIn, fadeOut),
                        joinedFromLeft = joined,
                        gainPermille = gain,
                    )
                }
                else -> return null
            }
        }
        val main = mainPath ?: return null
        if (clips.isEmpty()) return null
        return EditDraft(main, clips)
    }

    private companion object {
        const val DIR = "drafts"
        const val SUFFIX = ".draft"
        const val HEADER = "DRDRAFT4"
        const val LEGACY_HEADER_V3 = "DRDRAFT3"
        const val LEGACY_HEADER_V2 = "DRDRAFT2"
    }
}
