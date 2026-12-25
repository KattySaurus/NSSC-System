package com.ssc.transmitter

import android.content.Context
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.PI

/**
 * Lightweight, stateful stereo DSP stage. This is deliberately separate from
 * the HRTF virtual-speaker renderer below.
 */
data class AudioDspPreset(
    val id: String,
    val title: String,
    val description: String,
    val crossfeed: Float,
    val width: Float,
    val bass: Float
)

object AudioDspPresets {
    val all = listOf(
        AudioDspPreset("off", "Off", "Unprocessed stereo; exact DSP bypass.", 0f, 1f, 0f),
        AudioDspPreset("natural", "Natural", "Bauer BS2B Default crossfeed (700 Hz / 4.5 dB).", 0.10f, 1.0f, 0f),
        AudioDspPreset("wide", "Wide", "Moderate mid/side expansion; mono content remains centred.", 0f, 1.16f, 0f),
        AudioDspPreset("cinema", "Cinema", "Jan Meier-style BS2B crossfeed (650 Hz / 9.5 dB) with restrained width.", 0.16f, 1.04f, 0f),
        AudioDspPreset("gaming", "Gaming", "Controlled width and low crossfeed to retain positional cues.", 0.025f, 1.08f, 0f),
        AudioDspPreset("bass", "Bass Boost", "A +6 dB low-shelf with automatic 6 dB headroom.", 0.025f, 1f, 6.0f),
        AudioDspPreset("crossfeed", "Chu Moy Crossfeed", "Bauer BS2B Chu Moy profile (700 Hz / 6 dB).", 0.22f, 1f, 0f)
    )
    fun find(id: String?): AudioDspPreset = all.firstOrNull { it.id == id } ?: all[0]
}

object AudioDspStore {
    private const val PREFS = "nssc_audio_dsp"
    fun activeId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("preset", "off") ?: "off"
    fun setActive(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("preset", AudioDspPresets.find(id).id).apply()
    }
    fun load(context: Context, sampleRate: Int): AudioDspProcessor? {
        val preset = AudioDspPresets.find(activeId(context))
        return if (preset.id == "off") null else AudioDspProcessor(preset, sampleRate)
    }
}

/**
 * Stateful DSP stage. Crossfeed uses the Bauer BS2B two-filter topology and
 * published Default / Chu Moy / Jan Meier coefficient presets. Bass and width
 * are kept as separate optional stages.
 */
class AudioDspProcessor(preset: AudioDspPreset, sampleRate: Int) {
    @Volatile private var preset = preset
    @Volatile private var sampleRate = sampleRate.coerceAtLeast(8000)

    private var loL = 0.0
    private var loR = 0.0
    private var hiL = 0.0
    private var hiR = 0.0
    private var previousL = 0.0
    private var previousR = 0.0
    private var bassL = 0.0
    private var bassR = 0.0

    private var crossCoefficients = makeCrossfeedCoefficients(preset.id, this.sampleRate)
    private var bassAlpha = coefficient(120.0, this.sampleRate)

    private data class CrossfeedCoefficients(
        val a0Lo: Double, val b1Lo: Double,
        val a0Hi: Double, val a1Hi: Double, val b1Hi: Double,
        val gain: Double
    )

    val requiredPregainDb: Float
        get() = maxOf(0f, preset.bass) +
            (20.0 * kotlin.math.log10(maxOf(1.0, preset.width.toDouble()))).toFloat()

    private fun coefficient(cutoff: Double, rate: Int): Double {
        val x = 2.0 * PI * cutoff / rate.coerceAtLeast(8000)
        return (x / (1.0 + x)).coerceIn(0.0, 1.0)
    }

    private fun makeCrossfeedCoefficients(id: String, rate: Int): CrossfeedCoefficients {
        val (cutoff, feedDb) = when (id) {
            "crossfeed" -> 700.0 to 6.0       // Chu Moy
            "cinema" -> 650.0 to 9.5          // Jan Meier
            "natural" -> 700.0 to 4.5         // BS2B default
            else -> 700.0 to 4.5
        }
        val gbLo = feedDb * -5.0 / 6.0 - 3.0
        val gbHi = feedDb / 6.0 - 3.0
        val gLo = Math.pow(10.0, gbLo / 20.0)
        val gHi = 1.0 - Math.pow(10.0, gbHi / 20.0)
        val fcHi = cutoff * Math.pow(2.0, (gbLo - 20.0 * kotlin.math.log10(gHi)) / 12.0)
        val xLo = exp(-2.0 * PI * cutoff / rate)
        val xHi = exp(-2.0 * PI * fcHi / rate)
        return CrossfeedCoefficients(
            a0Lo = gLo * (1.0 - xLo),
            b1Lo = xLo,
            a0Hi = 1.0 - gHi * (1.0 - xHi),
            a1Hi = -xHi,
            b1Hi = xHi,
            gain = 1.0 / (1.0 - gHi + gLo)
        )
    }

    fun reset() {
        loL = 0.0; loR = 0.0
        hiL = 0.0; hiR = 0.0
        previousL = 0.0; previousR = 0.0
        bassL = 0.0; bassR = 0.0
    }

    fun process(samples: FloatArray, rate: Int) {
        if (rate != sampleRate) {
            sampleRate = rate.coerceAtLeast(8000)
            crossCoefficients = makeCrossfeedCoefficients(preset.id, sampleRate)
            bassAlpha = coefficient(120.0, sampleRate)
            reset()
        }
        val p = preset
        val width = p.width.toDouble().coerceIn(0.7, 1.4)
        val bassDb = p.bass.toDouble().coerceIn(0.0, 9.0)
        val bassBoost = Math.pow(10.0, bassDb / 20.0) - 1.0
        val crossfeedEnabled = p.crossfeed > 0f && p.id != "off"
        val c = crossCoefficients
        var i = 0
        while (i + 1 < samples.size) {
            val l = samples[i].toDouble()
            val r = samples[i + 1].toDouble()

            var outL = l
            var outR = r
            if (crossfeedEnabled) {
                val loLeft = c.a0Lo * l + c.b1Lo * loL
                val loRight = c.a0Lo * r + c.b1Lo * loR
                val hiLeft = c.a0Hi * l + c.a1Hi * previousL + c.b1Hi * hiL
                val hiRight = c.a0Hi * r + c.a1Hi * previousR + c.b1Hi * hiR
                previousL = l; previousR = r
                loL = loLeft; loR = loRight
                hiL = hiLeft; hiR = hiRight
                outL = (hiLeft + loRight) * c.gain
                outR = (hiRight + loLeft) * c.gain
            }

            if (width != 1.0) {
                val mid = (outL + outR) * 0.5
                val side = (outL - outR) * 0.5 * width
                outL = mid + side
                outR = mid - side
            }
            if (bassBoost > 0.0) {
                bassL += bassAlpha * (l - bassL)
                bassR += bassAlpha * (r - bassR)
                outL += bassL * bassBoost
                outR += bassR * bassBoost
            }
            samples[i] = if (outL.isFinite()) outL.toFloat() else 0f
            samples[i + 1] = if (outR.isFinite()) outR.toFloat() else 0f
            i += 2
        }
    }
}

/**
 * Generic HRTF-style binaural virtual-speaker renderer.
 *
 * This first implementation uses a compact analytical head model (interaural
 * delay, far-ear head shadow and pinna-like spectral notches). It is not a
 * measured/personalised HRTF dataset. Stereo channels are placed at symmetric
 * virtual-speaker angles and convolved to both ears. Head tracking is not used.
 */
data class HrtfPreset(
    val id: String,
    val title: String,
    val description: String,
    val speakerAngleDegrees: Float
)

object HrtfPresets {
    val all = listOf(
        HrtfPreset("off", "Off", "Bit-transparent HRTF bypass.", 0f),
        HrtfPreset("studio", "Studio speakers", "Subtle virtual speakers at ±25°.", 25f),
        HrtfPreset("natural", "Natural", "Balanced virtual speakers at ±35°.", 35f),
        HrtfPreset("cinema", "Cinema", "Wide virtual speakers at ±45°.", 45f),
        HrtfPreset("gaming", "Gaming", "More separated virtual speakers at ±55°.", 55f)
    )
    fun find(id: String?): HrtfPreset = all.firstOrNull { it.id == id } ?: all[0]
}

object HrtfStore {
    private const val PREFS = "nssc_hrtf"
    fun activeId(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("preset", "off") ?: "off"
    fun setActive(context: Context, id: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString("preset", HrtfPresets.find(id).id).apply()
    }
    fun load(context: Context, sampleRate: Int): HrtfProcessor? {
        val preset = HrtfPresets.find(activeId(context))
        return if (preset.id == "off") null else HrtfProcessor(preset.speakerAngleDegrees, sampleRate)
    }
}

/**
 * Allocation-free 64-tap stereo FIR convolution. Four HRIR paths are rendered:
 * left speaker→left/right ear and right speaker→left/right ear.
 */
class HrtfProcessor(angleDegrees: Float, sampleRate: Int) {
    companion object { private const val TAPS = 64 }

    private val angle = angleDegrees.coerceIn(10f, 75f)
    val requiredPregainDb: Float = 3.0f
    @Volatile private var rate = sampleRate.coerceAtLeast(8000)
    private val historyL = FloatArray(TAPS)
    private val historyR = FloatArray(TAPS)
    private var writeIndex = 0

    // Left virtual speaker (-angle) and right virtual speaker (+angle).
    private var leftToLeft = buildHrir(-angle, -1, rate)
    private var leftToRight = buildHrir(-angle, 1, rate)
    private var rightToLeft = buildHrir(angle, -1, rate)
    private var rightToRight = buildHrir(angle, 1, rate)

    private fun buildHrir(sourceAngle: Float, earSide: Int, sampleRate: Int): FloatArray {
        val taps = FloatArray(TAPS)
        val sourceSide = if (sourceAngle < 0f) -1 else 1
        val farEar = sourceSide != earSide
        val lateral = sin(Math.toRadians(abs(sourceAngle).toDouble())).coerceIn(0.0, 1.0)
        val itdSamples = if (farEar) 0.00065 * sampleRate * lateral else 0.0
        val integerDelay = floor(itdSamples).toInt().coerceIn(0, TAPS - 12)
        val fraction = itdSamples - integerDelay

        // A one-pole head-shadow response attenuates the far ear's upper spectrum.
        val cutoff = if (farEar) 15000.0 - 12500.0 * lateral else 17500.0
        val alpha = (1.0 - exp(-2.0 * PI * cutoff / sampleRate)).coerceIn(0.05, 0.98)
        val lowPass = FloatArray(TAPS)
        var previous = 0.0
        for (i in 0 until TAPS) {
            val value = alpha * (if (i == 0) 1.0 else 0.0) + (1.0 - alpha) * previous
            lowPass[i] = value.toFloat()
            previous = value
        }

        // Compact pinna-like reflection/notch pattern; intentionally conservative.
        val pinna = floatArrayOf(1.0f, 0f, 0f, -0.16f, 0f, -0.10f, 0f, 0.06f)
        val pinnaSum = pinna.sum().toDouble()
        for (i in lowPass.indices) {
            var value = 0.0
            for (k in pinna.indices) {
                val source = i - k
                if (source >= 0) value += lowPass[source] * pinna[k]
            }
            val delayed = i + integerDelay
            if (delayed < TAPS) taps[delayed] += (value * (1.0 - fraction) / pinnaSum).toFloat()
            if (fraction > 0.0001 && delayed + 1 < TAPS)
                taps[delayed + 1] += (value * fraction / pinnaSum).toFloat()
        }
        return taps
    }

    fun reset() {
        historyL.fill(0f)
        historyR.fill(0f)
        writeIndex = 0
    }

    private fun convolve(history: FloatArray, impulse: FloatArray): Float {
        var sum = 0.0
        var index = writeIndex
        for (tap in 0 until TAPS) {
            sum += history[index] * impulse[tap]
            index--
            if (index < 0) index = TAPS - 1
        }
        return sum.toFloat()
    }

    fun process(samples: FloatArray, sampleRate: Int) {
        if (sampleRate != rate) {
            rate = sampleRate.coerceAtLeast(8000)
            leftToLeft = buildHrir(-angle, -1, rate)
            leftToRight = buildHrir(-angle, 1, rate)
            rightToLeft = buildHrir(angle, -1, rate)
            rightToRight = buildHrir(angle, 1, rate)
            reset()
        }
        var i = 0
        while (i + 1 < samples.size) {
            val left = samples[i]
            val right = samples[i + 1]
            historyL[writeIndex] = if (left.isFinite()) left else 0f
            historyR[writeIndex] = if (right.isFinite()) right else 0f

            // Two virtual speakers are summed with 6 dB headroom.
            val outL = (convolve(historyL, leftToLeft) + convolve(historyR, rightToLeft)) * 0.5f
            val outR = (convolve(historyL, leftToRight) + convolve(historyR, rightToRight)) * 0.5f
            samples[i] = outL.coerceIn(-1f, 0.999999f)
            samples[i + 1] = outR.coerceIn(-1f, 0.999999f)

            writeIndex++
            if (writeIndex == TAPS) writeIndex = 0
            i += 2
        }
    }
}
