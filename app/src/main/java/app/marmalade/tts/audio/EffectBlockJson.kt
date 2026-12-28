package app.marmalade.tts.audio

import org.json.JSONArray
import org.json.JSONObject

// -----------------------------------------------------------------------------
// Wire format for effect chains. A user effect is stored as one JSON string
// (the `effect.blocksJson` column): a JSON array of block objects, each tagged
// with a "type" discriminator plus its params (mirroring the sox effect args).
// Plain org.json rather than kotlinx.serialization — matches the project's
// existing precedent (PocketBundle).
//
//   [ {"type":"reverb","reverberance":80.0},
//     {"type":"echo","gainIn":0.6,"gainOut":0.6,"delayMs":120.0,"decay":0.3} ]
//
// decode() skips unknown block types rather than throwing, so a chain saved by
// a newer build that adds a block type still loads (minus the unknown block) on
// an older one.
// -----------------------------------------------------------------------------

object EffectBlockJson {

    fun encode(blocks: List<EffectBlock>): String {
        val arr = JSONArray()
        for (block in blocks) arr.put(encodeBlock(block))
        return arr.toString()
    }

    fun decode(json: String): List<EffectBlock> {
        val arr = JSONArray(json)
        val out = ArrayList<EffectBlock>(arr.length())
        for (i in 0 until arr.length()) {
            decodeBlock(arr.getJSONObject(i))?.let(out::add)
        }
        return out
    }

    private fun encodeBlock(block: EffectBlock): JSONObject = when (block) {
        is EffectBlock.Reverb -> JSONObject()
            .put("type", TYPE_REVERB)
            .put("reverberance", block.reverberance.toDouble())
        is EffectBlock.Echo -> JSONObject()
            .put("type", TYPE_ECHO)
            .put("gainIn", block.gainIn.toDouble())
            .put("gainOut", block.gainOut.toDouble())
            .put("delayMs", block.delayMs.toDouble())
            .put("decay", block.decay.toDouble())
        is EffectBlock.Overdrive -> JSONObject()
            .put("type", TYPE_OVERDRIVE)
            .put("gainDb", block.gainDb.toDouble())
        is EffectBlock.Pitch -> JSONObject()
            .put("type", TYPE_PITCH)
            .put("cents", block.cents.toDouble())
        is EffectBlock.Tempo -> JSONObject()
            .put("type", TYPE_TEMPO)
            .put("factor", block.factor.toDouble())
        is EffectBlock.Bandpass -> JSONObject()
            .put("type", TYPE_BANDPASS)
            .put("lowHz", block.lowHz.toDouble())
            .put("highHz", block.highHz.toDouble())
        is EffectBlock.Vol -> JSONObject()
            .put("type", TYPE_VOL)
            .put("factor", block.factor.toDouble())
        is EffectBlock.Treble -> JSONObject()
            .put("type", TYPE_TREBLE)
            .put("db", block.db.toDouble())
        is EffectBlock.Bass -> JSONObject()
            .put("type", TYPE_BASS)
            .put("db", block.db.toDouble())
        is EffectBlock.Mid -> JSONObject()
            .put("type", TYPE_MID)
            .put("freqHz", block.freqHz.toDouble())
            .put("gainDb", block.gainDb.toDouble())
        is EffectBlock.Lowpass -> JSONObject()
            .put("type", TYPE_LOWPASS)
            .put("freqHz", block.freqHz.toDouble())
        is EffectBlock.Highpass -> JSONObject()
            .put("type", TYPE_HIGHPASS)
            .put("freqHz", block.freqHz.toDouble())
        is EffectBlock.Tremolo -> JSONObject()
            .put("type", TYPE_TREMOLO)
            .put("speedHz", block.speedHz.toDouble())
            .put("depth", block.depth.toDouble())
        is EffectBlock.Flanger -> JSONObject()
            .put("type", TYPE_FLANGER)
            .put("speedHz", block.speedHz.toDouble())
            .put("depthMs", block.depthMs.toDouble())
        is EffectBlock.Chorus -> JSONObject()
            .put("type", TYPE_CHORUS)
            .put("speedHz", block.speedHz.toDouble())
            .put("depthMs", block.depthMs.toDouble())
        is EffectBlock.Phaser -> JSONObject()
            .put("type", TYPE_PHASER)
            .put("speedHz", block.speedHz.toDouble())
            .put("decay", block.decay.toDouble())
        is EffectBlock.Compressor -> JSONObject()
            .put("type", TYPE_COMPRESSOR)
            .put("thresholdDb", block.thresholdDb.toDouble())
            .put("ratio", block.ratio.toDouble())
        is EffectBlock.Bitcrush -> JSONObject()
            .put("type", TYPE_BITCRUSH)
            .put("bits", block.bits.toDouble())
            .put("downsample", block.downsample.toDouble())
        is EffectBlock.RingMod -> JSONObject()
            .put("type", TYPE_RINGMOD)
            .put("freqHz", block.freqHz.toDouble())
            .put("mix", block.mix.toDouble())
        is EffectBlock.Monotone -> JSONObject()
            .put("type", TYPE_MONOTONE)
            .put("targetHz", block.targetHz.toDouble())
    }

    private fun decodeBlock(obj: JSONObject): EffectBlock? = when (obj.optString("type")) {
        TYPE_REVERB -> EffectBlock.Reverb(obj.value("reverberance", 0f..100f))
        TYPE_ECHO -> EffectBlock.Echo(
            gainIn = obj.value("gainIn", 0f..1f),
            gainOut = obj.value("gainOut", 0f..1f),
            delayMs = obj.value("delayMs", 0f..500f),
            decay = obj.value("decay", 0f..1f),
        )
        TYPE_OVERDRIVE -> EffectBlock.Overdrive(obj.value("gainDb", 0f..40f))
        TYPE_PITCH -> EffectBlock.Pitch(obj.value("cents", -1200f..1200f))
        TYPE_TEMPO -> EffectBlock.Tempo(obj.value("factor", 0.5f..2f))
        TYPE_BANDPASS -> EffectBlock.Bandpass(
            lowHz = obj.value("lowHz", 50f..4000f),
            highHz = obj.value("highHz", 1000f..8000f),
        )
        TYPE_VOL -> EffectBlock.Vol(obj.value("factor", 0f..3f))
        TYPE_TREBLE -> EffectBlock.Treble(obj.value("db", -20f..20f))
        TYPE_BASS -> EffectBlock.Bass(obj.value("db", -20f..20f))
        TYPE_MID -> EffectBlock.Mid(
            freqHz = obj.value("freqHz", 100f..8000f),
            gainDb = obj.value("gainDb", -20f..20f),
        )
        TYPE_LOWPASS -> EffectBlock.Lowpass(obj.value("freqHz", 500f..12000f))
        TYPE_HIGHPASS -> EffectBlock.Highpass(obj.value("freqHz", 20f..2000f))
        TYPE_TREMOLO -> EffectBlock.Tremolo(
            speedHz = obj.value("speedHz", 0.5f..20f),
            depth = obj.value("depth", 0f..1f),
        )
        TYPE_FLANGER -> EffectBlock.Flanger(
            speedHz = obj.value("speedHz", 0.1f..5f),
            depthMs = obj.value("depthMs", 0f..10f),
        )
        TYPE_CHORUS -> EffectBlock.Chorus(
            speedHz = obj.value("speedHz", 0.1f..5f),
            depthMs = obj.value("depthMs", 0f..10f),
        )
        TYPE_PHASER -> EffectBlock.Phaser(
            speedHz = obj.value("speedHz", 0.1f..5f),
            decay = obj.value("decay", 0f..0.9f),
        )
        TYPE_COMPRESSOR -> EffectBlock.Compressor(
            thresholdDb = obj.value("thresholdDb", -60f..0f),
            ratio = obj.value("ratio", 1f..20f),
        )
        TYPE_BITCRUSH -> EffectBlock.Bitcrush(
            bits = obj.value("bits", 1f..16f),
            downsample = obj.value("downsample", 1f..32f),
        )
        TYPE_RINGMOD -> EffectBlock.RingMod(
            freqHz = obj.value("freqHz", 10f..2000f),
            mix = obj.value("mix", 0f..1f),
        )
        TYPE_MONOTONE -> EffectBlock.Monotone(
            targetHz = obj.value("targetHz", 50f..400f),
        )
        else -> null // unknown block type — skip for forward compatibility
    }

    /**
     * [key] within [range], the editor's slider range: a delay sizes a buffer
     * and a gain multiplies the sound, so a value from anywhere but the
     * sliders must not reach the DSP as it is (#486). Not a number
     * counts as 0.
     */
    private fun JSONObject.value(key: String, range: ClosedFloatingPointRange<Float>): Float {
        val value = getDouble(key).toFloat()
        return if (value.isNaN()) 0f.coerceIn(range) else value.coerceIn(range)
    }

    private const val TYPE_REVERB = "reverb"
    private const val TYPE_ECHO = "echo"
    private const val TYPE_OVERDRIVE = "overdrive"
    private const val TYPE_PITCH = "pitch"
    private const val TYPE_TEMPO = "tempo"
    private const val TYPE_BANDPASS = "bandpass"
    private const val TYPE_VOL = "vol"
    private const val TYPE_TREBLE = "treble"
    private const val TYPE_BASS = "bass"
    private const val TYPE_MID = "mid"
    private const val TYPE_LOWPASS = "lowpass"
    private const val TYPE_HIGHPASS = "highpass"
    private const val TYPE_TREMOLO = "tremolo"
    private const val TYPE_FLANGER = "flanger"
    private const val TYPE_CHORUS = "chorus"
    private const val TYPE_PHASER = "phaser"
    private const val TYPE_COMPRESSOR = "compressor"
    private const val TYPE_BITCRUSH = "bitcrush"
    private const val TYPE_RINGMOD = "ringmod"
    private const val TYPE_MONOTONE = "monotone"
}
