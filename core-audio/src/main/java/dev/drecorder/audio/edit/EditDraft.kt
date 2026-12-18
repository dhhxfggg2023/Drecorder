package dev.drecorder.audio.edit

/**
 * A saved, unsent editing session, anchored to one main recording.
 *
 * A draft holds only the *instructions* (the clips) and the path of the main
 * recording it belongs to. It never copies or moves audio: every clip points at
 * its own source file on disk, so a draft that inserts another recording nearby
 * still plays that recording — the originals stay put and remain what the player
 * and the editor decode. The draft is a pointer with an edit plan attached, not
 * another audio file.
 *
 * Because every [EditClip] carries its own file, restoring a draft reproduces the
 * whole track: trims, cuts, inserts, merges, repeats, deletes and fades alike.
 *
 * Immutable and Android-free so the whole format is unit-testable off-device.
 */
data class EditDraft(
    /** Absolute path of the main recording this draft is anchored to. */
    val mainSourcePath: String,
    /** The whole edited track, in play order; each clip may name a different file. */
    val clips: List<EditClip>,
) {
    /** Length of the edited track, in ms. */
    val durationMs: Long get() = EditTrack.totalMs(clips)
}