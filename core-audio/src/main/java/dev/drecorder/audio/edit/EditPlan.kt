package dev.drecorder.audio.edit

import java.io.File

/**
 * A half-open interval `[startMs, endMs)` of a source recording that the user wants
 * to keep.
 *
 * Half-open because that is what the muxer and every audio API use: two ranges that
 * touch (`0..1000` and `1000..2000`) therefore concatenate with no duplicated sample
 * at the seam, which is exactly what [EditPlanner.normalize] relies on to merge them.
 *
 * The constructor only guarantees **ordering** ([endMs] not before [startMs]), never
 * that the range lies inside the recording. Bounds are [EditPlanner.normalize]'s job:
 * a waveform drag that overshoots the end of the file, or a stale duration after a
 * re-record, must be clamped rather than crash the editor mid-gesture. Keeping the
 * two responsibilities apart is what makes the clamping code reachable at all.
 */
data class KeepRange(
    val startMs: Long,
    val endMs: Long,
    val fade: FadeSpec = FadeSpec.NONE,
    val gainPermille: Int = GainSpec.UNITY_PERMILLE,
) {

    val durationMs: Long get() = endMs - startMs

    init {
        require(endMs >= startMs) { "endMs ($endMs) must not precede startMs ($startMs)" }
    }
}

/**
 * One recording taking part in an edit, plus the ranges of it that survive.
 *
 * [durationMs] is carried alongside the file rather than probed here so the logic in
 * [EditPlanner] stays pure: this whole package is unit-tested without a device.
 */
data class SourceSpan(
    val file: File,
    val durationMs: Long,
    val keep: List<KeepRange>,
)

/**
 * Everything needed to produce one output file.
 *
 * A single source with several [KeepRange]s is a trim; several [SourceSpan]s appended
 * in order is a merge. Both compile to the same thing — one ordered list of clips —
 * which is why the UI does not need two code paths (DESIGN §12.2).
 *
 * Text is deliberately absent: this is the engine's view. The screen owns labels.
 */
data class EditPlan(val sources: List<SourceSpan>) {

    /** Total audio the output will contain, in milliseconds. */
    val keptDurationMs: Long get() = sources.sumOf { span -> span.keep.sumOf { it.durationMs } }

    /** True when the plan would produce a zero-length file, which must never be exported. */
    val isEmpty: Boolean get() = sources.all { it.keep.isEmpty() }

    /**
     * The audio this plan will really produce, in milliseconds.
     *
     * Not [keptDurationMs]: that sums what each keep range *asks for*, and a
     * range may reach past the end of its recording. Fitting happens here so
     * one number answers both "how long is the output" and "how long does the
     * composition player say it is", and the transport cannot show a total the
     * sound never reaches.
     */
    val fittedDurationMs: Long get() = sources.sumOf { span ->
        span.keep.sumOf { range -> keptMs(span, range) }
    }
}

/**
 * The length of [source]'s input timeline, in milliseconds.
 *
 * Normally the probed duration. A source whose duration could not be read
 * arrives as 0; then the furthest keep end is the only honest bound, so the
 * clips still describe a timeline instead of collapsing to nothing.
 */
internal fun inputDurationMs(source: SourceSpan): Long =
    if (source.durationMs > 0L) {
        source.durationMs
    } else {
        source.keep.maxOfOrNull { it.endMs } ?: 0L
    }

/**
 * How much audio [range] contributes once it is fitted to [source].
 *
 * A keep range may reach past the recording on purpose — a stale duration
 * after a re-record, a waveform drag that overshot — and every consumer has to
 * agree on what that becomes. It becomes the end of the file, never more.
 */
internal fun keptMs(source: SourceSpan, range: KeepRange): Long {
    val endMs = range.endMs.coerceAtMost(inputDurationMs(source))
    return (endMs - range.startMs).coerceAtLeast(0L)
}

/**
 * The numbers one keep range hands to media3, computed once so the player,
 * the exporter and the tests cannot disagree about them.
 *
 * [inputDurationUs] is the duration of the **whole input file**, before
 * clipping — not the length of the kept piece. media3 requires exactly that:
 * in `EditedMediaItem.getClippedDuration`
 *
 *     checkArgument(endPositionUs <= durationUs);
 *     return endPositionUs - startPositionUs;
 *
 * [endMs] is an absolute position on the source timeline, so it is compared
 * against the source length. Passing the kept length there threw
 * IllegalArgumentException out of `CompositionPlayer.setComposition` for any
 * clip that starts after zero — the second half of every cut — which the
 * editor reports as "试听失败". A clip starting at zero has end == kept, so
 * whole-track fades appeared to work while cuts broke.
 *
 * [keptMs] is what the fade processor measures against, because the processor
 * only ever sees the clipped stream.
 */
internal data class ClipTiming(
    val startMs: Long,
    val endMs: Long,
    val inputDurationUs: Long,
    val keptMs: Long,
) {
    /** What media3 will report as this clip's presentation duration. */
    val presentationUs: Long get() = (endMs - startMs).coerceAtLeast(0L) * 1_000L
}

internal fun clipTiming(source: SourceSpan, range: KeepRange): ClipTiming {
    val inputMs = inputDurationMs(source)
    val endMs = range.endMs.coerceAtMost(inputMs)
    return ClipTiming(
        startMs = range.startMs,
        endMs = endMs,
        inputDurationUs = inputMs * 1_000L,
        keptMs = (endMs - range.startMs).coerceAtLeast(0L),
    )
}
