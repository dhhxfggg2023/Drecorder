package dev.drecorder.audio.edit

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Applies the whole track's fades and gains during preview playback.
 *
 * ExoPlayer's audio sink sees one continuous PCM stream with no reliable item
 * boundaries, so the exporter's clip-level processors cannot be used here.
 * Instead every clip's effect is flattened onto the track timeline and evaluated
 * at each frame's absolute track time. [startOffsetMs] is written before play
 * and seek, and read again on every flush so the cursor lines up with playback.
 *
 * [effects] is replaced atomically while playing: dragging the gain slider
 * updates the sound without restarting the player. A short one-pole smoothing
 * on the amplitude change prevents clicks when the gain jumps.
 */
class PreviewFadeProcessor(
    startOffsetMs: () -> Long,
    effects: List<TrackEffect> = emptyList(),
) : BaseAudioProcessor() {

    @Volatile
    private var activeEffects: List<TrackEffect> = effects
    private val startOffsetMs: () -> Long = startOffsetMs
    private var processedFrames = 0L
    private var smoothedGain = GainSpec.UNITY_PERMILLE / 1000f

    /** Replaces the effect snapshot for subsequent buffers. */
    fun updateEffects(updated: List<TrackEffect>) {
        activeEffects = updated
    }

    fun hasActiveEffect(): Boolean = activeEffects.hasActiveEffect()

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return if (hasActiveEffect()) inputAudioFormat
        else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) return
        val format = outputAudioFormat
        val bytesPerFrame = format.bytesPerFrame
        val frames = inputBuffer.remaining() / bytesPerFrame
        if (frames == 0) return
        val out = replaceOutputBuffer(frames * bytesPerFrame)
        val sampleRate = format.sampleRate
        val channels = format.channelCount
        val effects = activeEffects
        // ~10 ms transition for a step change in gain, while fade envelopes
        // (which are already gradual) are followed exactly.
        val smoothing = (1f - kotlin.math.exp(-1f / (sampleRate * 0.003f))).coerceIn(0f, 1f)

        repeat(frames) { frame ->
            val timeMs = (processedFrames + frame) * 1_000L / sampleRate
            // The fade envelope is exact; only gain steps are smoothed so a
            // slider drag cannot produce a click, and a fade-out still reaches
            // silence on its last frame.
            val gain = effects.envelopeAt(timeMs) * smoothedGain
            val targetGain = effects.gainAt(timeMs)
            smoothedGain += (targetGain - smoothedGain) * smoothing
            repeat(channels) {
                val low = inputBuffer.get().toInt() and 0xFF
                val high = inputBuffer.get().toInt() and 0xFF
                val sample = (low or (high shl 8)).toShort().toInt()
                val scaled = (sample * gain).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort().toInt()
                out.put((scaled and 0xFF).toByte())
                out.put(((scaled shr 8) and 0xFF).toByte())
            }
        }
        processedFrames += frames
        out.flip()
    }

    override fun onFlush(streamMetadata: StreamMetadata) {
        processedFrames = startOffsetMs().coerceAtLeast(0L) *
            outputAudioFormat.sampleRate / 1_000L
        smoothedGain = activeEffects.gainAt(startOffsetMs().coerceAtLeast(0L))
    }

    override fun onReset() {
        processedFrames = 0L
        smoothedGain = GainSpec.UNITY_PERMILLE / 1000f
    }
}
