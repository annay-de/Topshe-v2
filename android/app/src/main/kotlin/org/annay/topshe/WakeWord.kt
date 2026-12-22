package org.annay.topshe

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONObject
import java.nio.FloatBuffer

/**
 * Alfred's trained wake word (openWakeWord-style, model trained by "Train wake word" on GitHub).
 * Same steps as training: audio -> mel spectrogram -> speech embedding (Google's, via openWakeWord)
 * -> 16 x 96 features -> small network -> "was that Alfred?". Runs every 80 ms on one slow core.
 * Bundled in the app (assets/ww/). If it's missing, the older keyword spotter is used.
 */
class WakeWord private constructor(ctx: Context, private val threshold: Float) {
    companion object {
        private const val CHUNK = 1280                    // 80 ms
        fun available(ctx: Context) = runCatching { ctx.assets.list("ww")?.contains("alfred_ww.onnx") == true }.getOrDefault(false)

        fun create(ctx: Context, prefs: Prefs): WakeWord? = runCatching {
            if (!available(ctx)) return null
            val rec = runCatching { JSONObject(ctx.assets.open("ww/report.json").bufferedReader().readText())
                .optDouble("recommended_threshold", 0.5).toFloat() }.getOrDefault(0.5f)
            // Settings slider (default 0.20) nudges it: lower = wakes more easily
            WakeWord(ctx, (rec + (prefs.wakeStrictness - 0.20f)).coerceIn(0.10f, 0.97f))
        }.onFailure { ActivityLog.add(ctx, "Wake word model failed to load: ${it.message}") }.getOrNull()
    }

    private val env = OrtEnvironment.getEnvironment()
    private val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(1); setInterOpNumThreads(1) }
    private fun load(ctx: Context, name: String) = env.createSession(ctx.assets.open("ww/$name").readBytes(), opts)
    private val mel = load(ctx, "melspectrogram.onnx")
    private val emb = load(ctx, "embedding_model.onnx")
    private val ww = load(ctx, "alfred_ww.onnx")
    private val melIn = mel.inputNames.first()
    private val embIn = emb.inputNames.first()
    private val wwIn = ww.inputNames.first()

    private val raw = ShortArray(CHUNK + 480)             // last 1760 samples
    private var pending = ShortArray(0)
    private val melBuf = ArrayList<FloatArray>()           // frames x 32
    private val feats = ArrayList<FloatArray>()            // frames x 96
    private var warm = 0
    private var cooldown = 0
    private var above = 0
    var lastScore = 0f
        private set

    init { reset() }

    fun reset() {
        raw.fill(0); pending = ShortArray(0); melBuf.clear(); feats.clear(); warm = 0; cooldown = 0
        repeat(76) { melBuf.add(FloatArray(32) { 1f }) }
        above = 0
    }

    /** Feed any amount of 16 kHz audio; returns true when "Alfred" was just heard. */
    fun accept(pcm: ShortArray): Boolean {
        var hit = false
        val all = pending + pcm
        var off = 0
        while (all.size - off >= CHUNK) {
            if (step(all, off)) hit = true
            off += CHUNK
        }
        pending = all.copyOfRange(off, all.size)
        return hit
    }

    private fun step(src: ShortArray, off: Int): Boolean {
        System.arraycopy(raw, CHUNK, raw, 0, raw.size - CHUNK)       // keep the 480-sample overlap
        System.arraycopy(src, off, raw, raw.size - CHUNK, CHUNK)
        // 1) mel spectrogram of the newest audio
        val fin = FloatArray(raw.size) { raw[it].toFloat() }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(fin), longArrayOf(1, raw.size.toLong())).use { t ->
            mel.run(mapOf(melIn to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                val out = r[0].value
                for (frame in flattenFrames(out)) melBuf.add(FloatArray(32) { frame[it] / 10f + 2f })
            }
        }
        while (melBuf.size > 200) melBuf.removeAt(0)
        // 2) speech embedding of the last 76 mel frames
        val win = FloatArray(76 * 32)
        val start = melBuf.size - 76
        for (i in 0 until 76) System.arraycopy(melBuf[start + i], 0, win, i * 32, 32)
        val e = OnnxTensor.createTensor(env, FloatBuffer.wrap(win), longArrayOf(1, 76, 32, 1)).use { t ->
            emb.run(mapOf(embIn to t)).use { r -> flatten(r[0].value) }
        }
        feats.add(e.copyOf(96))
        while (feats.size > 16) feats.removeAt(0)
        if (feats.size < 16) return false
        warm++
        if (warm < 4) return false                         // the first ~0.3 s after (re)start is unreliable
        // 3) "was that Alfred?"
        val x = FloatArray(16 * 96)
        for (i in 0 until 16) System.arraycopy(feats[i], 0, x, i * 96, 96)
        lastScore = OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, 16, 96)).use { t ->
            ww.run(mapOf(wwIn to t)).use { r -> flatten(r[0].value)[0] }
        }
        if (cooldown > 0) { cooldown--; return false }
        // Two frames in a row above the bar (a real "Alfred" lasts several frames; noise blips don't)
        above = if (lastScore >= threshold) above + 1 else 0
        if (above >= 2) { above = 0; cooldown = 25; return true }     // ~2 s before it can fire again
        return false
    }

    private fun flatten(v: Any?): FloatArray = when (v) {
        is FloatArray -> v
        is Array<*> -> v.flatMap { flatten(it).asList() }.toFloatArray()
        else -> FloatArray(0)
    }

    /** Mel output is [1, 1, frames, 32] (or [frames, 32]): returns the frames. */
    private fun flattenFrames(v: Any?): List<FloatArray> {
        val flat = flatten(v)
        return (0 until flat.size / 32).map { flat.copyOfRange(it * 32, it * 32 + 32) }
    }

    fun close() { runCatching { mel.close(); emb.close(); ww.close(); opts.close() } }
}
