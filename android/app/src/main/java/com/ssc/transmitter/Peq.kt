package com.ssc.transmitter

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.*

data class PeqFilter(
    val kind: Kind, val frequencyHz: Double, val gainDb: Double, val q: Double,
    /** 0 = both, 1 = left, 2 = right. */
    val channels: Int = 0
) {
    enum class Kind { PEAK, LOW_SHELF, HIGH_SHELF }
}
data class PeqProfile(val name: String, val preampDb: Double, val filters: List<PeqFilter>)

/** Strict import-only readers. Unsupported filter shapes are rejected, never approximated. */
object PeqParser {
    private const val MAX_FILTERS = 32
    private val apoFilter = Regex(
        """^Filter\s+\d+\s*:\s*(ON|OFF)\s+(\S+)\s+Fc\s+([+-]?(?:\d+(?:\.\d*)?|\.\d+))\s*Hz\s+Gain\s+([+-]?(?:\d+(?:\.\d*)?|\.\d+))\s*dB\s+Q\s+([+-]?(?:\d+(?:\.\d*)?|\.\d+))\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val preampLine = Regex("""^Preamp\s*:\s*([+-]?(?:\d+(?:\.\d*)?|\.\d+))\s*dB\s*$""", RegexOption.IGNORE_CASE)
    private val filterPrefix = Regex("""^Filter\s+\d+\s*:""", RegexOption.IGNORE_CASE)

    fun parse(fileName: String, text: String): List<PeqProfile> =
        when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "json" -> parsePoweramp(text)
            "txt" -> listOf(parseApo(fileName, text))
            else -> throw IllegalArgumentException("Unsupported extension. Choose Poweramp .json or Equalizer APO .txt.")
        }

    private fun parsePoweramp(text: String): List<PeqProfile> {
        val root = try { org.json.JSONTokener(text).nextValue() }
            catch (e: Exception) { throw IllegalArgumentException("Invalid Poweramp JSON: ${e.message}") }
        val presets = when (root) {
            is JSONArray -> root
            is JSONObject -> JSONArray().put(root)
            else -> throw IllegalArgumentException("Poweramp preset must be a JSON object or array.")
        }
        if (presets.length() == 0) throw IllegalArgumentException("The Poweramp JSON contains no presets.")
        val result = ArrayList<PeqProfile>()
        for (i in 0 until presets.length()) {
            val obj = presets.optJSONObject(i) ?: throw IllegalArgumentException("Preset ${i + 1} is not an object.")
            val name = obj.optString("name", "Poweramp preset ${i + 1}").trim().ifBlank { "Poweramp preset ${i + 1}" }
            if (!obj.optBoolean("parametric", false))
                throw IllegalArgumentException("'$name' is not marked as a parametric Poweramp preset.")
            val preamp = readNumber(obj, "preamp", 0.0)
            validatePreamp(preamp)
            val bands = obj.optJSONArray("bands") ?: throw IllegalArgumentException("Preset '$name' has no bands array.")
            if (bands.length() > MAX_FILTERS) throw IllegalArgumentException("Preset '$name' exceeds $MAX_FILTERS filters.")
            val filters = ArrayList<PeqFilter>()
            for (j in 0 until bands.length()) {
                val band = bands.optJSONObject(j) ?: throw IllegalArgumentException("Band ${j + 1} in '$name' is invalid.")
                // Poweramp's enum: 0 LP, 1 HP, 2 BP, 3 peaking, 4 low shelf, 5 high shelf.
                val type = band.optInt("type", -1)
                val gain = readNumber(band, "gain", Double.NaN)
                // Poweramp exports neutral Bass/Treble tone-control placeholders
                // (types 0/1, gain=0). They have no audible effect, so omit them.
                // Non-neutral LP/HP and band-pass filters are rejected rather than
                // approximated as a different filter response.
                if (type == 0 || type == 1) {
                    if (gain == 0.0) continue
                    throw IllegalArgumentException("Band ${j + 1} in '$name' uses a non-neutral Poweramp low-pass/high-pass tone filter, which NSSC cannot reproduce.")
                }
                if (type == 2) {
                    throw IllegalArgumentException("Band ${j + 1} in '$name' uses a Poweramp band-pass filter, which NSSC does not support.")
                }
                val kind = when (type) {
                    3 -> PeqFilter.Kind.PEAK
                    4 -> PeqFilter.Kind.LOW_SHELF
                    5 -> PeqFilter.Kind.HIGH_SHELF
                    else -> throw IllegalArgumentException("Band ${j + 1} in '$name' has an unknown Poweramp filter type.")
                }
                val channels = band.optInt("channels", 0)
                if (channels !in 0..2) throw IllegalArgumentException("Band ${j + 1} in '$name' has unsupported channel routing $channels.")
                filters.add(validate(kind, readNumber(band, "frequency", Double.NaN),
                    gain, readNumber(band, "q", Double.NaN), channels, "Band ${j + 1} in '$name'"))
            }
            result.add(PeqProfile(name, preamp, filters))
        }
        return result
    }

    private fun parseApo(fileName: String, text: String): PeqProfile {
        var preamp = 0.0
        var channel = 0
        val filters = ArrayList<PeqFilter>()
        text.lineSequence().forEachIndexed { index, raw ->
            val line = raw.substringBefore('#').substringBefore(';').trim()
            if (line.isEmpty()) return@forEachIndexed
            if (line.startsWith("Channel:", true)) {
                channel = when (line.substringAfter(':').trim().uppercase(Locale.ROOT)) {
                    "L", "LEFT" -> 1
                    "R", "RIGHT" -> 2
                    "BOTH", "ALL" -> 0
                    else -> throw IllegalArgumentException("Line ${index + 1}: only Channel: L, R or BOTH is supported.")
                }
                return@forEachIndexed
            }
            if (line.startsWith("Preamp:", true)) {
                val match = preampLine.matchEntire(line) ?: throw IllegalArgumentException("Line ${index + 1}: invalid Preamp syntax.")
                preamp = match.groupValues[1].toDouble()
                validatePreamp(preamp)
                return@forEachIndexed
            }
            if (filterPrefix.containsMatchIn(line)) {
                val match = apoFilter.matchEntire(line) ?: throw IllegalArgumentException("Line ${index + 1}: malformed filter. Expected ON/OFF PK, LSC/LS or HSC/HS with Fc, Gain and Q.")
                if (match.groupValues[1].equals("OFF", true)) return@forEachIndexed
                val kind = when (match.groupValues[2].uppercase(Locale.ROOT)) {
                    "PK" -> PeqFilter.Kind.PEAK
                    "LS", "LSC" -> PeqFilter.Kind.LOW_SHELF
                    "HS", "HSC" -> PeqFilter.Kind.HIGH_SHELF
                    else -> throw IllegalArgumentException("Line ${index + 1}: unsupported filter type '${match.groupValues[2]}'.")
                }
                if (filters.size >= MAX_FILTERS) throw IllegalArgumentException("Equalizer APO preset exceeds $MAX_FILTERS active filters.")
                filters.add(validate(kind, match.groupValues[3].toDouble(), match.groupValues[4].toDouble(),
                    match.groupValues[5].toDouble(), channel, "Line ${index + 1}"))
            }
        }
        if (filters.isEmpty()) throw IllegalArgumentException("No supported active filters were found in this Equalizer APO file.")
        return PeqProfile(fileName.substringBeforeLast('.').ifBlank { "Equalizer APO preset" }, preamp, filters)
    }

    private fun readNumber(o: JSONObject, key: String, fallback: Double): Double =
        try { if (o.has(key) && !o.isNull(key)) o.getDouble(key) else fallback } catch (_: Exception) { fallback }

    private fun validatePreamp(value: Double) {
        if (!value.isFinite() || value !in -24.0..12.0) throw IllegalArgumentException("Preamp must be between -24 and +12 dB.")
    }
    private fun validate(kind: PeqFilter.Kind, frequency: Double, gain: Double, q: Double, channels: Int, label: String): PeqFilter {
        if (!frequency.isFinite() || frequency !in 10.0..20000.0) throw IllegalArgumentException("$label: frequency must be 10–20000 Hz.")
        if (!gain.isFinite() || gain !in -24.0..24.0) throw IllegalArgumentException("$label: gain must be -24 to +24 dB.")
        if (!q.isFinite() || q !in 0.1..18.0) throw IllegalArgumentException("$label: Q must be 0.1–18.")
        if (kind != PeqFilter.Kind.PEAK) {
            val a = 10.0.pow(gain / 40.0)
            val shelfTerm = (a + 1.0 / a) * (1.0 / q - 1.0) + 2.0
            if (!shelfTerm.isFinite() || shelfTerm <= 0.0)
                throw IllegalArgumentException("$label: this shelf gain/Q combination is outside the supported stable filter range.")
        }
        return PeqFilter(kind, frequency, gain, q, channels)
    }
}

/** Presets are stored as imported data; this store does not expose band editing. */
object PeqStore {
    private const val PREFS = "nssc_peq"
    fun profiles(context: Context): List<PeqProfile> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("profiles", "[]") ?: "[]"
        val array = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        return (0 until array.length()).mapNotNull { i ->
            try {
                val o = array.getJSONObject(i)
                val bands = o.getJSONArray("filters")
                val filters = (0 until bands.length()).map { j ->
                    val b = bands.getJSONObject(j)
                    PeqFilter(PeqFilter.Kind.valueOf(b.getString("kind")), b.getDouble("frequency"),
                        b.getDouble("gain"), b.getDouble("q"), b.optInt("channels", 0))
                }
                PeqProfile(o.getString("name"), o.optDouble("preamp", 0.0), filters)
            } catch (_: Exception) { null }
        }
    }
    fun saveProfiles(context: Context, profiles: List<PeqProfile>) {
        val array = JSONArray()
        profiles.forEach { p ->
            val filters = JSONArray()
            p.filters.forEach { b ->
                filters.put(JSONObject().put("kind", b.kind.name).put("frequency", b.frequencyHz)
                    .put("gain", b.gainDb).put("q", b.q).put("channels", b.channels))
            }
            array.put(JSONObject().put("name", p.name).put("preamp", p.preampDb).put("filters", filters))
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("profiles", array.toString()).apply()
    }
    fun activeName(context: Context): String? = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("active", null)
    fun enabled(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", true)
    fun setActive(context: Context, name: String?) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("active", name).apply()
    }
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply()
    }
    fun loadActiveProcessor(context: Context, sampleRate: Int): PeqProcessor? {
        if (!enabled(context)) return null
        val name = activeName(context) ?: return null
        val profile = profiles(context).firstOrNull { it.name == name } ?: return null
        return PeqProcessor(profile, sampleRate)
    }
}

/** Standalone stereo RBJ biquad cascade. It allocates no objects in the sample loop. */
class PeqProcessor(profile: PeqProfile, sampleRate: Int) {
    private data class Stage(
        val filter: PeqFilter, val b0: Double, val b1: Double, val b2: Double,
        val a1: Double, val a2: Double
    ) {
        var z1L = 0.0; var z2L = 0.0; var z1R = 0.0; var z2R = 0.0
        fun process(x: Double, right: Boolean): Double {
            var z1 = if (right) z1R else z1L
            var z2 = if (right) z2R else z2L
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            if (right) { z1R = z1; z2R = z2 } else { z1L = z1; z2L = z2 }
            return y
        }
    }
    private val filters = profile.filters.toList()
    private val preamp = 10.0.pow(profile.preampDb / 20.0)
    @Volatile private var rate = 0
    @Volatile private var stages: Array<Stage> = emptyArray()
    init { setSampleRate(sampleRate) }

    fun setSampleRate(sampleRate: Int) {
        val r = sampleRate.coerceIn(8000, 192000)
        if (rate == r) return
        rate = r
        stages = filters.map { buildStage(it, r) }.toTypedArray()
    }

    private fun buildStage(f: PeqFilter, rate: Int): Stage {
        val a = 10.0.pow(f.gainDb / 40.0)
        val w = 2.0 * Math.PI * f.frequencyHz.coerceAtMost(rate * 0.49) / rate
        val c = cos(w); val s = sin(w)
        val alpha = s / (2.0 * f.q)
        val coeff = when (f.kind) {
            PeqFilter.Kind.PEAK -> doubleArrayOf(
                1.0 + alpha*a, -2.0*c, 1.0-alpha*a,
                1.0 + alpha/a, -2.0*c, 1.0-alpha/a
            )
            PeqFilter.Kind.LOW_SHELF, PeqFilter.Kind.HIGH_SHELF -> {
                val slope = f.q
                val sa = s / 2.0 * sqrt((a + 1.0/a) * (1.0/slope - 1.0) + 2.0)
                val beta = 2.0 * sqrt(a) * sa
                if (f.kind == PeqFilter.Kind.LOW_SHELF) doubleArrayOf(
                    a*((a+1.0)-(a-1.0)*c+beta), 2.0*a*((a-1.0)-(a+1.0)*c),
                    a*((a+1.0)-(a-1.0)*c-beta), (a+1.0)+(a-1.0)*c+beta,
                    -2.0*((a-1.0)+(a+1.0)*c), (a+1.0)+(a-1.0)*c-beta
                ) else doubleArrayOf(
                    a*((a+1.0)+(a-1.0)*c+beta), -2.0*a*((a-1.0)+(a+1.0)*c),
                    a*((a+1.0)+(a-1.0)*c-beta), (a+1.0)-(a-1.0)*c+beta,
                    2.0*((a-1.0)-(a+1.0)*c), (a+1.0)-(a-1.0)*c-beta
                )
            }
        }
        val a0 = coeff[3]
        return Stage(f, coeff[0]/a0, coeff[1]/a0, coeff[2]/a0, coeff[4]/a0, coeff[5]/a0)
    }

    /** Clear filter history when a new track starts. */
    fun reset() {
        for (stage in stages) {
            stage.z1L = 0.0; stage.z2L = 0.0
            stage.z1R = 0.0; stage.z2R = 0.0
        }
    }

    fun process(samples: FloatArray, volumePercent: Int, sampleRate: Int) {
        setSampleRate(sampleRate)
        val chain = stages
        val volume = volumePercent.coerceIn(0, 100) / 100.0
        for (i in samples.indices step 2) {
            val ri = i + 1
            var l = samples[i].toDouble() * preamp
            var r = if (ri < samples.size) samples[ri].toDouble() * preamp else 0.0
            for (stage in chain) {
                if (stage.filter.channels != 2) l = stage.process(l, false)
                if (ri < samples.size && stage.filter.channels != 1) r = stage.process(r, true)
            }
            samples[i] = (l*volume).coerceIn(-1.0, 0.9999998807907104).toFloat()
            if (ri < samples.size) samples[ri] = (r*volume).coerceIn(-1.0, 0.9999998807907104).toFloat()
        }
    }

    fun processInt24(samples: IntArray, volumePercent: Int, sampleRate: Int) {
        setSampleRate(sampleRate)
        val chain = stages
        val volume = volumePercent.coerceIn(0, 100) / 100.0
        for (i in samples.indices step 2) {
            val ri = i + 1
            var l = samples[i].toDouble()/8388608.0 * preamp
            var r = if (ri < samples.size) samples[ri].toDouble()/8388608.0 * preamp else 0.0
            for (stage in chain) {
                if (stage.filter.channels != 2) l = stage.process(l, false)
                if (ri < samples.size && stage.filter.channels != 1) r = stage.process(r, true)
            }
            samples[i] = (l*volume*8388608.0).roundToLong().coerceIn(-8388608L, 8388607L).toInt()
            if (ri < samples.size) samples[ri] = (r*volume*8388608.0).roundToLong().coerceIn(-8388608L, 8388607L).toInt()
        }
    }
}
