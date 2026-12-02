package com.example.meshchat

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import mesh.Identity
import mesh.Messenger

/**
 * Lives as long as the app process, owned by MeshService so it keeps working with the screen off.
 * The Activity only watches it (via `ui`) and calls send functions.
 */
object MeshRuntime {
    private val lock = Any()
    private val lines = ArrayList<String>()
    private var ble: BleMesh? = null
    private var messenger: Messenger? = null
    private var identity: Identity? = null
    private var myName = ""
    private val handler = Handler(Looper.getMainLooper())
    private val announcer = object : Runnable {
        override fun run() { messenger?.announce(); handler.postDelayed(this, 45_000) }
    }

    @Volatile var ui: (() -> Unit)? = null
    @Volatile var running = false
        private set

    fun logLines(): List<String> = synchronized(lock) { ArrayList(lines) }
    fun peers(): List<Messenger.Peer> = messenger?.peers() ?: emptyList()
    fun header(): String = identity?.let { "You: $myName · ${it.fingerprint()}" } ?: ""

    private fun add(s: String) {
        synchronized(lock) { lines.add(s); if (lines.size > 500) lines.removeAt(0) }
        ui?.invoke()
    }

    @Synchronized
    fun start(ctx: Context) {
        if (running) return
        val prefs = ctx.applicationContext.getSharedPreferences("mesh", Context.MODE_PRIVATE)
        val id = loadOrCreate(prefs)
        identity = id
        myName = prefs.getString("name", null) ?: ("phone-" + id.fingerprint().substring(0, 4)).also {
            prefs.edit().putString("name", it).apply()
        }
        val b = BleMesh(
            ctx.applicationContext, id.hash,
            onMessage = { p -> messenger?.onPacket(p) },
            onStatus = { add("· $it") },
            onLinkUp = { messenger?.announce() },
        )
        messenger = Messenger(
            id, myName,
            Messenger.Sender { r, pl -> b.send(r, pl) },
            object : Messenger.Listener {
                override fun onPeersChanged() { ui?.invoke() }
                override fun onChat(from: Messenger.Peer?, text: String, isPrivate: Boolean) {
                    val who = from?.name ?: "someone"
                    add(if (isPrivate) "[private] $who: $text" else "$who: $text")
                }
            },
        )
        ble = b
        running = true
        b.start()
        handler.postDelayed(announcer, 3_000)
        add("· running in the background. $myName")
    }

    @Synchronized
    fun stop() {
        handler.removeCallbacks(announcer)
        ble?.stop(); ble = null
        messenger = null
        running = false
        add("· stopped")
    }

    fun sendPublic(text: String) {
        messenger?.sendPublic(text)
        add("me (public): $text")
    }

    fun sendPrivate(to: Messenger.Peer, text: String) {
        val ok = messenger?.sendPrivate(to, text) ?: false
        add(if (ok) "me → ${to.name} [private]: $text" else "· couldn't encrypt that message")
    }

    // The private key is stored in app-private storage, readable only by this app (and by root).
    private fun loadOrCreate(prefs: SharedPreferences): Identity {
        val priv = prefs.getString("priv", null)
        val pub = prefs.getString("pub", null)
        if (priv != null && pub != null) {
            try { return Identity.load(unhex(priv), unhex(pub)) } catch (e: Exception) { /* fall through, make a new one */ }
        }
        val id = Identity.generate()
        prefs.edit().putString("priv", hex(id.privBytes())).putString("pub", hex(id.pub)).apply()
        return id
    }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
