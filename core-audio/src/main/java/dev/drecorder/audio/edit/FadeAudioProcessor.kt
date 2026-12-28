package dev.drecorder.audio.edit

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Applies a linear amplitude ramp to the first and last frames of one clip.
 *
 * Frames are counted from the start of the stream the processor sees, which
 * is the clipped media item: a clip starting ten minutes into a recording
 * still fades at its own beginning. The clip length ([durationUs]) places the
 * fade-out; media3 calls configure, then flush, then queueInput in that order.
 */
class FadeAudioProcessor(
    private val fadeInMs: Long,
    private val fadeOutMs: Long,
    /** Total length of the clip in microseconds, needed to place the fade-out. */
    private val durationUs: Long,
    private val gainPermille: Int = GainSpec.UNITY_PERMILLE,
) : BaseAudioProcessor() {

    private var processedFrames = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat):
        AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        // NOT_SET leaves the processor inactive for a clip with no fade and no
        // gain, so the Transformer keeps the lossless transmux path.
        return if (fadeInMs > 0L || fadeOutMs > 0L || gainPermille != GainSpec.UNITY_PERMILLE) {
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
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
        val totalFrames = durationUs * sampleRate / 1_000_000L
        // Even though the model keeps fade-in + fade-out <= clip length, clamp
        // here too: a stale or hand-built FadeSpec must not drive the gain to a
        // permanent mid-clip dip. Same rule as the model: fade-in keeps its
        // length, fade-out is capped to whatever is still free.
        val fadeInFrames = (fadeInMs * sampleRate / 1_000L).coerceAtMost(totalFrames)
        val fadeOutFrames = (fadeOutMs * sampleRate / 1_000L)
            .coerceAtMost(max(0L, totalFrames - fadeInFrames))
        val fadeOutStart = max(0L, totalFrames - fadeOutFrames)
        val gain = GainSpec.linear(gainPermille)

        repeat(frames) { frame ->
            val envelope = gainAt(processedFrames + frame, fadeInFrames, fadeOutStart, totalFrames)
            repeat(channels) {
                // PCM16 in media3 is little endian; ByteBuffer's default is big.
                val low = inputBuffer.get().toInt() and 0xFF
                val high = inputBuffer.get().toInt() and 0xFF
                val sample = (low or (high shl 8)).toShort().toInt()
                // Clamp before narrowing: a positive gain on a near-full-scale
                // sample would otherwise wrap around to a loud opposite sign.
                val faded = (sample * envelope * gain).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort().toInt()
                out.put((faded and 0xFF).toByte())
                out.put(((faded shr 8) and 0xFF).toByte())
            }
        }
        processedFrames += frames
        out.flip()
    }

    /** Linear gain for one frame, 0..1, with the quieter fade winning on overlap. */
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

    @Suppress("DEPRECATION")
    override fun onFlush() {
        // A seek restarts the item's audio from its beginning, so the ramp
        // has to start over with it.
        processedFrames = 0L
    }

    override fun onReset() {
        processedFrames = 0L
    }
}
