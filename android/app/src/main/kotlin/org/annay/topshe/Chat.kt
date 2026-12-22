package org.annay.topshe

import android.content.Context
import org.json.JSONObject
import java.io.File

/** The conversation history shown on the Home screen: voice and typed, newest last. */
object ChatLog {
    data class Msg(val fromYou: Boolean, val text: String, val via: String, val at: Long)

    private const val KEEP = 400
    private fun file(ctx: Context) = File(Store.memoryDir(ctx), "chat.jsonl")

    @Synchronized
    fun add(ctx: Context, fromYou: Boolean, text: String, via: String) {
        if (text.isBlank()) return
        val f = file(ctx)
        f.appendText(JSONObject().put("you", fromYou).put("text", text).put("via", via)
            .put("at", System.currentTimeMillis()).toString() + "\n")
        if (f.length() > 400_000) {                       // keep the file small
            val lines = f.readLines().filter { it.isNotBlank() }
            f.writeText(lines.takeLast(KEEP).joinToString("\n") + "\n")
        }
    }

    @Synchronized
    fun recent(ctx: Context, n: Int = 150): List<Msg> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return f.readLines().filter { it.isNotBlank() }.takeLast(n).mapNotNull { l ->
            runCatching {
                val o = JSONObject(l)
                Msg(o.getBoolean("you"), o.getString("text"), o.optString("via"), o.optLong("at"))
            }.getOrNull()
        }
    }

    /** Changes when a message is added (cheap check for the screen's refresh). */
    fun stamp(ctx: Context): Long = file(ctx).let { if (it.exists()) it.length() else 0L }

    @Synchronized
    fun clear(ctx: Context) { file(ctx).delete() }
}

/**
 * Typed requests on the Home screen go through the same steps as voice: your corrections first,
 * then the brain, then the same actions (calls and messages still ask yes/no - as buttons here).
 * They're logged for the weekly learning like voice requests.
 */
class ChatEngine(private val ctx: Context, private val speaker: Speaker) {
    private val memory = Memory(ctx)
    private val music = Music(ctx, speaker)
    private val actions = Actions(ctx, speaker, memory, music)

    /** Returns false if the request was "stop listening". */
    suspend fun handle(text: String, asker: Actions.Asker): Boolean {
        // A typed request is exact: English as one line; Bengali as the Bengali "hearing"
        val bn = Hearing.hasBengali(text)
        val input = if (Brain.dualHearing && bn) Hearing("", text).forBrain(true) else text
        val learned = memory.correctionFor(input) ?: memory.correctionFor(text)

        // Everyday commands and small talk: instant, no brain needed
        val quick = if (learned == null) QuickRules.match(text) else null
        if (learned == null && quick == null) {
            QuickRules.reply(text)?.let {
                speaker.say(it)
                memory.log(input, JSONObject().put("action", "chat").put("query", text), "chat")
                return true
            }
        }
        var online: JSONObject? = null
        if (learned == null && quick == null && OnlineBrain.usable(ctx)) {
            speaker.streamStart()
            val r = OnlineBrain.ask(ctx, text, memory.facts()) { speaker.streamUpdate(it) }
            if (OnlineBrain.stop) { speaker.streamCancel(); return true }
            if (r?.answer != null) {
                speaker.streamEnd(r.answer)
                memory.log(input, JSONObject().put("action", "chat").put("query", text), "chat")
                return true
            }
            online = r?.action
        }
        val cmd = learned ?: quick ?: online ?: run {
            if (!Brain.load(ctx)) {
                speaker.say("I don't have a brain on the phone yet. Finish setup in Settings, step 5.")
                return true
            }
            Brain.command(input, memory.facts()).also { if (Brain.lastStats.isNotBlank()) ActivityLog.add(ctx, Brain.lastStats) }
        }
        if (cmd == null) {
            speaker.say(if (Brain.wasStopped) "Stopped." else "Sorry, I didn't understand that.")
            if (!Brain.wasStopped) memory.log(input, null, "failed")
            return true
        }
        val r = actions.run(cmd, text, asker)
        memory.log(input, cmd, r.outcome)
        return r.keepListening
    }

    /** Processes the brain's fixed instructions in advance, so the first typed request is quicker. */
    fun warmUp() {
        if (Brain.load(ctx)) Brain.warmUp(memory.facts())
    }
}
