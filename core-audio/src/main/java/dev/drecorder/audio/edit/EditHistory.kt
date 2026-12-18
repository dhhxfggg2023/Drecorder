package dev.drecorder.audio.edit

/**
 * The undo stack of one editing session.
 *
 * Every edit replaces the track with a new immutable list of clips; nothing is
 * mutated in place. Keeping "the track as it was before this edit" is therefore
 * just a reference to that list. A snapshot costs one list header plus whatever
 * clip objects the edit had to create — a few dozen bytes per clip — and never
 * copies audio: every [EditClip] only points at its source file.
 *
 * That is why the stack is not capped. Even a heavily cut track of a hundred
 * clips is a few kilobytes per step, so "go back as many times as I want" costs
 * practically nothing.
 *
 * Immutable: [record] and [undo] return a new history, so the screen can hold it
 * in Compose state and a test can check every intermediate stack.
 */
class EditHistory private constructor(
    /** Snapshots oldest first; the last element is the state one undo goes back to. */
    private val past: List<List<EditClip>>,
) {

    /** True while at least one step can still be taken back. */
    val canUndo: Boolean get() = past.isNotEmpty()

    /** How many steps are on the stack. */
    val depth: Int get() = past.size

    /**
     * Records the state to return to when the next undo is asked for.
     *
     * A call where [before] and [after] are equal is not an edit — some
     * operations hand back an equivalent list when nothing could change — and
     * records nothing, so the user never has to press undo twice for one
     * gesture.
     */
    fun record(before: List<EditClip>, after: List<EditClip>): EditHistory =
        if (before == after) this else EditHistory(past + listOf(before))

    /**
     * Pops one step: the track as it was before the last edit, and the history
     * with that step consumed. Null when there is nothing left to undo.
     */
    fun undo(): UndoStep? {
        val last = past.lastOrNull() ?: return null
        // dropLast copies the list of references, not the clips themselves.
        return UndoStep(clips = last, history = EditHistory(past.dropLast(1)))
    }

    /** One undone step: what the track was, and the stack that remains. */
    data class UndoStep(val clips: List<EditClip>, val history: EditHistory)

    companion object {
        /** No edits yet: nothing to undo. */
        val EMPTY = EditHistory(emptyList())
    }
}
