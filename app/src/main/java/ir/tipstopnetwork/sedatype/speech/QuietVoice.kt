package ir.tipstopnetwork.sedatype.speech

import ir.tipstopnetwork.sedatype.ime.WhisperSetting
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * «حالت نجوا» — quiet-voice (whisper) dictation (v0.9.28).
 *
 * Armin's ask: at night / at home he speaks softly; the keyboard
 * should notice, listen harder and be more accurate. Accuracy
 * here comes from HEARING better, never from correcting more —
 * the v0.9.25 precision-over-coverage lexicon rule is untouched.
 *
 * What this processor does, per 100 ms chunk, BEFORE the samples
 * reach tinyasr (and, via the hybrid chunk tap, Shenava):
 *
 *  1. Measure raw RMS/peak and track the room noise floor.
 *  2. AUTO detection: sustained speech-like chunks whose RMS is
 *     clearly above the noise floor but far below normal speech
 *     level switch whisper mode ON for the rest of the session
 *     (hysteresis — it never flaps off mid-sentence; the gain
 *     itself adapts back down if he raises his voice).
 *  3. AGC: smooth gain (max +18 dB) bringing speech RMS toward
 *     a normal dictation level, with a soft gate so silence and
 *     room noise are NOT amplified, and soft clipping so a
 *     sudden loud word cannot clip.
 *
 * The engines pair this with a more sensitive VAD (lower quiet
 * threshold, longer allowed silence, longer segments) and a
 * wider decode beam while whisper is active.
 *
 * OFF setting: samples pass through byte-identical to before
 * (raw short / 32768), only the level statistics are kept.
 */
class QuietVoiceProcessor(
    private val setting: WhisperSetting,
    private val onActivated: () -> Unit = {}
) {
    @Volatile
    var active: Boolean = setting == WhisperSetting.ON
        private set

    private var noiseFloorRms = 30.0
    private var speechRmsEma = 0.0
    private var gain = 1.0
    private var quietSpeechMs = 0L

    // Session statistics for the device log (whisper=on/off,
    // avgRmsDb over speech chunks, peak gain applied).
    private var speechSumSq = 0.0
    private var speechSamples = 0L
    var maxGain = 1.0
        private set

    /** Raw peak (0..32768) of the last processed chunk. */
    var lastRawPeak = 0
        private set

    /**
     * v0.9.38: was the last chunk speech-like (clearly above the
     * adaptive noise floor)? The tinyasr loop's silence skipper
     * used a fixed peak<650 test, so quiet speech at
     * avgRmsDb≈-50 (peak ~300–600, whisper OFF) counted as
     * silence and, after 1.2 s, was never pushed to the decoder
     * at all — «صدایی تشخیص داده نشد» while he was speaking.
     * Speech-like chunks are now never skipped.
     */
    var lastSpeechLike = false
        private set

    /** Raw RMS (PCM16 scale) of the last processed chunk. */
    var lastRms = 0.0
        private set

    /**
     * Convert [read] PCM16 samples from [shortBuf] into [floatBuf],
     * applying whisper AGC when active. Returns the raw peak.
     */
    fun process(shortBuf: ShortArray, read: Int, floatBuf: FloatArray): Int {
        var peak = 0
        var sumSq = 0.0
        for (i in 0 until read) {
            val v = shortBuf[i].toInt()
            val a = if (v < 0) -v else v
            if (a > peak) peak = a
            sumSq += v.toDouble() * v.toDouble()
        }
        lastRawPeak = peak
        val rms = if (read > 0) sqrt(sumSq / read) else 0.0

        // Noise floor: slow min-tracking on quiet chunks only.
        if (rms < noiseFloorRms * 1.5) {
            noiseFloorRms = noiseFloorRms * 0.92 + rms * 0.08
            if (noiseFloorRms < 8.0) noiseFloorRms = 8.0
        }
        val speechLike = rms >= max(SPEECH_RMS_MIN, noiseFloorRms * 2.2) &&
            peak >= SPEECH_PEAK_MIN
        lastSpeechLike = speechLike
        lastRms = rms
        if (speechLike) {
            speechSumSq += sumSq
            speechSamples += read
            speechRmsEma = if (speechRmsEma <= 0.0) rms
                else speechRmsEma * 0.65 + rms * 0.35
        }

        if (!active && setting == WhisperSetting.AUTO) {
            val quietSpeech = speechLike &&
                rms <= QUIET_RMS_MAX && peak <= QUIET_PEAK_MAX
            if (quietSpeech) {
                quietSpeechMs += read * 1000L / SAMPLE_RATE
                if (quietSpeechMs >= ACTIVATE_AFTER_MS) {
                    active = true
                    onActivated()
                }
            } else if (speechLike && rms > LOUD_RMS) {
                // Normal-volume speech: not a whisper session
                // (yet) — forget the accumulated quiet evidence.
                quietSpeechMs = 0L
            }
        }

        if (!active || setting == WhisperSetting.OFF) {
            for (i in 0 until read) floatBuf[i] = shortBuf[i] / 32768.0f
            return peak
        }

        // AGC toward TARGET_RMS, smoothed; faster attack than
        // release so word onsets are lifted but a loud word
        // does not pump the gain down mid-sentence.
        if (speechLike && speechRmsEma > 0.0) {
            val desired = min(MAX_GAIN, max(1.0, TARGET_RMS / speechRmsEma))
            val k = if (desired > gain) 0.35 else 0.12
            gain += (desired - gain) * k
            if (gain > maxGain) maxGain = gain
        }
        // Soft gate: near-silence keeps (almost) unity gain so
        // room noise is not pumped up between words.
        val gate = max(GATE_RMS_MIN, noiseFloorRms * 1.6)
        val applied = if (rms < gate) 1.0 + (gain - 1.0) * 0.15 else gain
        for (i in 0 until read) {
            var x = shortBuf[i] / 32768.0 * applied
            // Soft knee above 0.9 — no hard clipping.
            if (x > 0.9) x = 0.9 + 0.1 * tanh((x - 0.9) / 0.1)
            else if (x < -0.9) x = -0.9 - 0.1 * tanh((-x - 0.9) / 0.1)
            floatBuf[i] = x.toFloat()
        }
        return peak
    }

    /** Mean speech RMS in dBFS (negative), or -99 when no speech. */
    fun avgSpeechRmsDb(): Int {
        if (speechSamples <= 0L) return -99
        val rms = sqrt(speechSumSq / speechSamples) / 32768.0
        if (rms <= 0.0) return -99
        return (20.0 * log10(rms)).toInt()
    }

    /** One-line session summary fragment for ErrLog. */
    fun logFragment(): String =
        "whisper=${if (active) "on" else "off"} " +
            "avgRmsDb=${avgSpeechRmsDb()} maxGain=${"%.1f".format(maxGain)}"

    companion object {
        const val SAMPLE_RATE = 16000
        // Speech-like chunk: clearly above the room, any volume.
        const val SPEECH_RMS_MIN = 55.0
        const val SPEECH_PEAK_MIN = 220
        // Quiet speech: RMS/peak well below normal dictation.
        const val QUIET_RMS_MAX = 750.0
        const val QUIET_PEAK_MAX = 4500
        const val LOUD_RMS = 1100.0
        const val ACTIVATE_AFTER_MS = 300L
        // AGC: lift speech RMS toward ~-23 dBFS, at most +18 dB.
        const val TARGET_RMS = 2400.0
        const val MAX_GAIN = 8.0
        const val GATE_RMS_MIN = 38.0
    }
}
