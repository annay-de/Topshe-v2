package org.annay.topshe

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Spotify's official Web API: find the song, then tell Spotify on this phone to play it.
 * Needs Spotify Premium and your own Spotify developer app (its Client ID goes in Settings).
 * Sign-in uses PKCE: no secret is stored in the app, only your sign-in token on this phone.
 */
object SpotifyApi {
    const val REDIRECT = "alfred-annay://callback"
    private const val SCOPES = "user-modify-playback-state user-read-playback-state"

    private fun sp(ctx: Context) = ctx.getSharedPreferences("spotify", Context.MODE_PRIVATE)

    var lastError = ""
        private set

    fun clientId(ctx: Context) = sp(ctx).getString("clientId", "").orEmpty()
    fun setClientId(ctx: Context, id: String) = sp(ctx).edit().putString("clientId", id.trim()).apply()
    fun connected(ctx: Context) = sp(ctx).getString("refresh", "").orEmpty().isNotEmpty() && clientId(ctx).isNotEmpty()
    fun disconnect(ctx: Context) = sp(ctx).edit().remove("refresh").remove("access").remove("expires").apply()

    // ---------- sign-in ----------

    /** Opens Spotify's sign-in page; it comes back to SpotifyCallbackActivity. */
    fun startLogin(act: Activity): Boolean {
        val id = clientId(act)
        if (id.isEmpty()) return false
        val verifier = Base64.encodeToString(ByteArray(64).also { SecureRandom().nextBytes(it) },
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        sp(act).edit().putString("verifier", verifier).apply()
        val url = Uri.parse("https://accounts.spotify.com/authorize").buildUpon()
            .appendQueryParameter("client_id", id)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("scope", SCOPES)
            .build()
        act.startActivity(Intent(Intent.ACTION_VIEW, url))
        return true
    }

    /** The sign-in page sent us back a code: swap it for tokens. Returns a message for the screen. */
    fun finishLogin(ctx: Context, uri: Uri): String {
        uri.getQueryParameter("error")?.let { return "Spotify sign-in was cancelled ($it)." }
        val code = uri.getQueryParameter("code") ?: return "Spotify didn't send a sign-in code."
        val verifier = sp(ctx).getString("verifier", "").orEmpty()
        return runCatching {
            val j = tokenRequest(mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to REDIRECT,
                "client_id" to clientId(ctx), "code_verifier" to verifier))
            save(ctx, j)
            "Spotify connected."
        }.getOrElse { "Spotify sign-in failed: ${it.message}" }
    }

    private fun save(ctx: Context, j: JSONObject) {
        val e = sp(ctx).edit()
            .putString("access", j.getString("access_token"))
            .putLong("expires", System.currentTimeMillis() + j.optLong("expires_in", 3600) * 1000 - 60_000)
        j.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { e.putString("refresh", it) }
        e.apply()
    }

    private fun tokenRequest(form: Map<String, String>): JSONObject {
        val c = URL("https://accounts.spotify.com/api/token").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 10_000; c.readTimeout = 10_000
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        c.outputStream.use { it.write(form.entries.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }.toByteArray()) }
        val body = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
        if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}: ${body.take(200)}")
        return JSONObject(body)
    }

    /** A valid access token (refreshed when old), or null if not connected. */
    private fun token(ctx: Context): String? {
        val s = sp(ctx)
        val access = s.getString("access", "").orEmpty()
        if (access.isNotEmpty() && System.currentTimeMillis() < s.getLong("expires", 0)) return access
        val refresh = s.getString("refresh", "").orEmpty().ifEmpty { return null }
        return runCatching {
            save(ctx, tokenRequest(mapOf("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to clientId(ctx))))
            s.getString("access", null)
        }.getOrElse { lastError = "Couldn't refresh Spotify sign-in: ${it.message}"; null }
    }

    // ---------- Web API ----------

    private class Resp(val code: Int, val body: String)

    private fun call(ctx: Context, method: String, path: String, json: JSONObject? = null): Resp {
        val t = token(ctx) ?: error("Spotify isn't connected")
        val c = URL("https://api.spotify.com/v1$path").openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 8_000; c.readTimeout = 8_000
        c.setRequestProperty("Authorization", "Bearer $t")
        if (json != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(json.toString().toByteArray()) }
        } else if (method == "PUT" || method == "POST") {
            c.doOutput = true; c.setFixedLengthStreamingMode(0)
        }
        val code = c.responseCode
        val body = runCatching { (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() }.getOrNull().orEmpty()
        return Resp(code, body)
    }

    class Found(val uri: String, val name: String, val by: String, val isContext: Boolean)

    /** The top result: a playlist or album if you said so, otherwise a song. */
    fun search(ctx: Context, query: String): Found? {
        val q = query.lowercase()
        val type = when {
            Regex("\\bplaylist\\b").containsMatchIn(q) -> "playlist"
            Regex("\\balbum\\b").containsMatchIn(q) -> "album"
            else -> "track"
        }
        val clean = query.replace(Regex("(?i)\\b(the )?(playlist|album|song)\\b"), " ").replace(Regex("\\s+"), " ").trim()
        val r = call(ctx, "GET", "/search?type=$type&limit=1&q=" + URLEncoder.encode(clean, "UTF-8"))
        if (r.code != 200) { lastError = "Spotify search failed (${r.code}): ${r.body.take(150)}"; return null }
        val items = JSONObject(r.body).optJSONObject(type + "s")?.optJSONArray("items") ?: return null
        val it = (0 until items.length()).map { items.optJSONObject(it) }.firstOrNull { it != null } ?: return null
        val by = when (type) {
            "playlist" -> it.optJSONObject("owner")?.optString("display_name").orEmpty()
            else -> it.optJSONArray("artists")?.optJSONObject(0)?.optString("name").orEmpty()
        }
        return Found(it.getString("uri"), it.optString("name"), by, type != "track")
    }

    /** This phone as a Spotify device (Spotify must be running). */
    fun phoneDevice(ctx: Context): String? {
        val r = call(ctx, "GET", "/me/player/devices")
        if (r.code != 200) { lastError = "Spotify devices failed (${r.code})"; return null }
        val arr = JSONObject(r.body).optJSONArray("devices") ?: return null
        val ds = (0 until arr.length()).map { arr.getJSONObject(it) }
        val phones = ds.filter { it.optString("type").equals("Smartphone", true) }
        val model = android.os.Build.MODEL.lowercase()
        val pick = phones.firstOrNull { it.optString("name").lowercase().contains(model) }
            ?: phones.firstOrNull { it.optBoolean("is_active") } ?: phones.firstOrNull()
        return pick?.optString("id")
    }

    /** Plays it on this phone. True if Spotify accepted. */
    fun play(ctx: Context, f: Found, device: String): Boolean {
        val body = if (f.isContext) JSONObject().put("context_uri", f.uri)
                   else JSONObject().put("uris", org.json.JSONArray().put(f.uri))
        val r = call(ctx, "PUT", "/me/player/play?device_id=" + URLEncoder.encode(device, "UTF-8"), body)
        if (r.code in 200..299) return true
        lastError = "Spotify play failed (${r.code}): ${r.body.take(150)}"
        return false
    }

    /** Simple controls through the API (when media keys don't reach Spotify). */
    fun control(ctx: Context, what: String): Boolean = runCatching {
        val r = when (what) {
            "pause" -> call(ctx, "PUT", "/me/player/pause")
            "resume" -> call(ctx, "PUT", "/me/player/play")
            "next" -> call(ctx, "POST", "/me/player/next")
            "previous" -> call(ctx, "POST", "/me/player/previous")
            else -> return false
        }
        r.code in 200..299
    }.getOrDefault(false)
}

/** Spotify's sign-in page comes back here (alfred-annay://callback). */
class SpotifyCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        Thread {
            val msg = if (uri != null) SpotifyApi.finishLogin(this, uri) else "Spotify sign-in didn't return."
            ActivityLog.add(this, msg)
            runOnUiThread {
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_LONG).show()
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    .putExtra("tab", 2))
                finish()
            }
        }.start()
    }
}
