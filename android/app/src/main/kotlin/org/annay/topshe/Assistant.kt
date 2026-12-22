package org.annay.topshe

import android.app.Activity
import android.app.assist.AssistStructure
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/*
 * Alfred as the phone's default digital assistant (Settings > Apps > Default apps > Digital assistant).
 * Then holding the power button (or the assistant gesture) opens Alfred and listens right away,
 * also on the lock screen - no wake word needed. Android also hands the assistant the text that's
 * on screen when you call it ("what's this?", "reply to this"), if "Use text from screen" is on.
 */

class AlfredVoiceService : VoiceInteractionService()

class AlfredSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AlfredSession(this)
}

class AlfredSession(ctx: Context) : VoiceInteractionSession(ctx) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        startAssistantActivity(Intent(context, TalkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // What's on screen right now (Android 10+)
    override fun onHandleAssist(state: AssistState) {
        val s = state.assistStructure ?: return
        ScreenContext.capture(s)
        hide()
    }
}

/** Required by Android for an assistant app; Alfred does its own speech recognition. */
class AlfredRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {}
    override fun onCancel(listener: Callback?) {}
    override fun onStopListening(listener: Callback?) {}
}

/** The text on screen when you last called Alfred (kept one minute). */
object ScreenContext {
    @Volatile private var text = ""
    @Volatile private var app = ""
    @Volatile private var at = 0L

    fun capture(s: AssistStructure) {
        val out = StringBuilder()
        fun walk(n: AssistStructure.ViewNode) {
            if (out.length > 4000) return
            val t = n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() }
            if (t.isNotEmpty() && t.length > 1) out.append(t).append('\n')
            for (i in 0 until n.childCount) walk(n.getChildAt(i))
        }
        for (i in 0 until s.windowNodeCount) walk(s.getWindowNodeAt(i).rootViewNode)
        text = out.toString().trim()
        app = s.activityComponent?.packageName.orEmpty()
        at = System.currentTimeMillis()
    }

    /** Screen text if fresh, for questions like "what's this?" / "reply to this". */
    fun recent(): String? = text.takeIf { it.isNotEmpty() && System.currentTimeMillis() - at < 60_000 }
    fun recentApp(): String = app

    private val ABOUT_SCREEN = Regex("\\b(this|that|it|screen|here|these|above|reply|summari[sz]e|translate|explain)\\b", RegexOption.IGNORE_CASE)
    fun relevant(question: String) = recent() != null && ABOUT_SCREEN.containsMatchIn(question)
}

/**
 * The small listening card that opens over anything (even the lock screen) when you hold the power
 * button: listens to one request, shows what's happening, then gets out of the way.
 */
class TalkActivity : Activity() {
    private lateinit var title: TextView
    private lateinit var detail: TextView
    private lateinit var dot: View
    private val ui = Handler(Looper.getMainLooper())
    private var sawWork = false
    private var idleSince = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        else @Suppress("DEPRECATION") window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        window.setBackgroundDrawable(ColorDrawable(0x66000000))
        val k = Kit(this)
        dot = View(this).apply { background = k.rounded(Look.ON, 20) }
        title = k.text("Alfred", 18f, Look.TEXT, Look.semibold)
        detail = k.text("", 13.5f, Look.MUTED)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(k.dp(20), k.dp(18), k.dp(20), k.dp(18))
            background = k.rounded(0xF0141418.toInt(), 26, 1, Look.EDGE)
            addView(dot, LinearLayout.LayoutParams(k.dp(18), k.dp(18)).apply { rightMargin = k.dp(16) })
            addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(title); addView(detail) },
                LinearLayout.LayoutParams(0, -2, 1f))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.BOTTOM
            setPadding(k.dp(14), 0, k.dp(14), k.dp(28))
            addView(card, LinearLayout.LayoutParams(-1, -2))
            setOnClickListener { finish() }                // tap outside: close
        }
        setContentView(root)
        start()
    }

    private fun start() {
        val missing = Store.missing(this)
        if (missing.isNotEmpty() || checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            title.text = "Alfred isn't set up yet"
            detail.text = "Open Alfred and finish Setup."
            ui.postDelayed({ finish() }, 3500)
            return
        }
        ListenerService.send(this, ListenerService.ACTION_TALK)
        tick()
    }

    private fun tick() {
        val s = ListenerService.state
        val S = ListenerService.State.HEARING
        val (color, t) = when (s) {
            ListenerService.State.STARTING, ListenerService.State.OFF -> Look.PAUSED to "Getting ready..."
            S -> 0xFF60A5FA.toInt() to "Listening..."
            ListenerService.State.BUSY -> 0xFFC084FC.toInt() to "Working on it..."
            else -> Look.ON to "Done"
        }
        (dot.background as? android.graphics.drawable.GradientDrawable)?.setColor(color)
        title.text = t
        val last = ChatLog.recent(this, 1).lastOrNull()
        detail.text = ListenerService.lastEvent.takeIf { s == S || s == ListenerService.State.BUSY } ?: last?.text.orEmpty()
        if (s == S || s == ListenerService.State.BUSY) { sawWork = true; idleSince = 0 }
        else if (sawWork) {
            if (idleSince == 0L) idleSince = System.currentTimeMillis()
            if (System.currentTimeMillis() - idleSince > 3000) { finish(); return }
        }
        ui.postDelayed({ if (!isFinishing) tick() }, 200)
    }

    override fun onDestroy() { ui.removeCallbacksAndMessages(null); super.onDestroy() }
}

@Suppress("unused") private val keepColor = Color.TRANSPARENT
