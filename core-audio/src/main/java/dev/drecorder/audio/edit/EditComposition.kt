package dev.drecorder.audio.edit

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence

/**
 * Compiles an [EditPlan] into the media3 [Composition] that both the exporter and
 * the preview player consume.
 *
 * One plan is one ordered list of clips, so trimming and merging are the same
 * operation here: a merge is a plan with more than one source, a trim is a plan
 * with one source and a hole in its keep list. The UI therefore never needs two
 * code paths (DESIGN §12.2).
 */
object EditComposition {

    /**
     * Builds the composition for [plan].
     *
     * `setTransmuxAudio(true)` is the switch that keeps this lossless: without it
     * media3 transcodes every track as soon as a composition holds more than one
     * media item, which would cost a generation of audio quality and minutes of
     * CPU on a long recording (DESIGN §12.1).
     */
    fun build(plan: EditPlan): Composition {
        // A keep of zero length is not audio, and it is reachable: a recording
        // whose duration the probe could not read enters the plan as 0..0, and
        // media3 rejects a clip with no content (start == end == 0, duration 0).
        // Dropping such ranges here keeps one such file from failing the whole
        // export of a merged track.
        // The filter has to read the length the clip ends up with, not the one
        // the range asked for: clamping to the source duration can turn a
        // range that looked non-empty into nothing.
        val items = plan.sources.flatMap { source ->
            source.keep
                .map { range -> keptMs(source, range) to range }
                .filter { (keptMs, _) -> keptMs > 0L }
                .map { (_, range) -> clip(source, range) }
        }
        // A processor forces media3 to decode and re-encode, so only clips that
        // actually have a fade or a non-unity gain get one. With neither, the
        // plan keeps the pure transmux path and stays lossless.
        val anyProcessing = plan.sources.any { source ->
            source.keep.any { it.fade.active || it.gainPermille != GainSpec.UNITY_PERMILLE }
        }
        require(items.isNotEmpty()) { "no audio left to export" }
        val sequence = EditedMediaItemSequence.withAudioFrom(items)
        return Composition.Builder(sequence)
            .setTransmuxAudio(!anyProcessing)
            .build()
    }

    private fun clip(source: SourceSpan, range: KeepRange): EditedMediaItem {
        // Every number media3 checks comes from clipTiming; see its docs for
        // why the duration is the whole input file and not the kept length.
        val timing = clipTiming(source, range)
        val clipping = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(timing.startMs)
            // A keep that runs to the end of the source needs no end position at
            // all: leaving it unset is how media3 spells "to the end", and it
            // then measures against what the file actually holds instead of
            // against a duration we only estimated.
            .apply {
                if (timing.endMs < inputDurationMs(source)) setEndPositionMs(timing.endMs)
            }
            .build()
        val mediaItem = MediaItem.Builder()
            .setUri(Uri.fromFile(source.file))
            .setClippingConfiguration(clipping)
            .build()

        return EditedMediaItem.Builder(mediaItem)
            .setDurationUs(timing.inputDurationUs)
            .apply {
                val fade = range.fade.clampedTo(timing.keptMs)
                val gain = GainSpec.clamp(range.gainPermille)
                if (fade.active || gain != GainSpec.UNITY_PERMILLE) {
                    setEffects(
                        Effects(
                            listOf(
                                FadeAudioProcessor(
                                    fade.fadeInMs,
                                    fade.fadeOutMs,
                                    timing.keptMs * 1_000L,
                                    gain,
                                ),
                            ),
                            emptyList(),
                        ),
                    )
                }
            }
            .build()
    }
}
