package dev.drecorder.audio.edit

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Applies the track's first and last fade during **preview playback**.
 *
 * media3's CompositionPlayer ignores item-level audio processors, so the
 * exporter's [dev.drecorder.audio.edit.FadeAudioProcessor] is never heard when
 * previewing. This processor is installed on the ExoPlayer audio sink instead.
 *
 * It applies only the *track-level* fades: the fade-in on the first clip and
 * the fade-out on the last clip, measured against the whole track. Fades on
 * clips in the middle of a merged track are still exported correctly, but are
 * not reproduced here — ExoPlayer's sink sees one continuous PCM stream with
 * no reliable item boundary to attach per-clip ramps to.
 *
 * [startOffsetMs] is read on every flush. The player updates it before play
 * and seek so the ramp is measured against the track's absolute timeline:
 * starting playback at 8 s of a 10 s track still fades out the last 2 s, and
 * a fade-in that was skipped over is simply not replayed.
 */
class PreviewFadeProcessor(
    private val fadeInMs: Long,
    private val fadeOutMs: Long,
    private val trackDurationMs: Long,
    private val startOffsetMs: () -> Long,
) : BaseAudioProcessor() {

    private var processedFrames = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return if (fadeInMs > 0L || fadeOutMs > 0L) inputAudioFormat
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
        val totalFrames = trackDurationMs * sampleRate / 1_000L
        val fadeInFrames = (fadeInMs * sampleRate / 1_000L).coerceAtMost(totalFrames)
        val fadeOutFrames = (fadeOutMs * sampleRate / 1_000L)
            .coerceAtMost(max(0L, totalFrames - fadeInFrames))
        val fadeOutStart = max(0L, totalFrames - fadeOutFrames)

        repeat(frames) { frame ->
            val gain = gainAt(processedFrames + frame, fadeInFrames, fadeOutStart, totalFrames)
            repeat(channels) {
                val low = inputBuffer.get().toInt() and 0xFF
                val high = inputBuffer.get().toInt() and 0xFF
                val sample = (low or (high shl 8)).toShort().toInt()
                val faded = (sample * gain).toInt().toShort().toInt()
                out.put((faded and 0xFF).toByte())
                out.put(((faded shr 8) and 0xFF).toByte())
            }
        }
        processedFrames += frames
        out.flip()
    }

    private fun gainAt(frame: Long, fadeInFrames: Long, fadeOutStart: Long, totalFrames: Long): Float {
        var gain = 1f
        if (fadeInFrames > 0L && frame < fadeInFrames) {
            gain = min(gain, frame.toFloat() / fadeInFrames.toFloat())
        }
        if (fadeOutStart < totalFrames && frame >= fadeOutStart) {
            val remaining = max(0L, totalFrames - frame)
            gain = min(gain, remaining.toFloat() / (totalFrames - fadeOutStart).toFloat())
        }
        return gain.coerceIn(0f, 1f)
    }

    override fun onFlush(streamMetadata: StreamMetadata) {
        // The player sets startOffsetMs before play/seek, and ExoPlayer flushes
        // the sink at exactly those moments. Re-derive the frame cursor from the
        // track's absolute time so the ramp lines up with what the user hears.
        processedFrames = startOffsetMs().coerceAtLeast(0L) *
            outputAudioFormat.sampleRate / 1_000L
    }

    override fun onReset() {
        processedFrames = 0L
    }
}
