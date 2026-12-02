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
    private var prefs: SharedPreferences? = null
    private val handler = Handler(Looper.getMainLooper())
    private val announcer = object : Runnable {
        override fun run() { messenger?.announce(); messenger?.sendAvatar(); handler.postDelayed(this, 45_000) }
    }

    @Volatile var ui: (() -> Unit)? = null
    @Volatile var running = false
        private set

    fun logLines(): List<String> = synchronized(lock) { ArrayList(lines) }
    fun peers(): List<Messenger.Peer> = messenger?.peers() ?: emptyList()
    fun header(): String = identity?.let { "You: $myName · ${it.fingerprint()}" } ?: ""
    fun deviceName(): String = myName
    fun avatarUri(): String? = prefs?.getString("avatar_uri", null)
    fun setAvatarUri(uri: String?) { prefs?.edit()?.putString("avatar_uri", uri)?.apply(); ui?.invoke() }
    fun setAvatarBytes(bytes: ByteArray?) {
        val safe = bytes?.takeIf { it.isNotEmpty() && it.size <= 3000 }
        prefs?.edit()?.putString("avatar_bytes", safe?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) })?.apply()
        messenger?.setAvatar(safe)
        ui?.invoke()
    }
    fun contactName(fingerprint: String, fallback: String): String =
        prefs?.getString("contact_$fingerprint", null)?.takeIf { it.isNotBlank() } ?: fallback
    fun isContactSaved(fingerprint: String): Boolean =
        prefs?.contains("contact_$fingerprint") == true
    fun savedContacts(): Map<String, String> {
        val all = prefs?.all ?: return emptyMap()
        return all.entries.filter { it.key.startsWith("contact_") && it.value is String }
            .associate { it.key.removePrefix("contact_") to (it.value as String) }
    }
    fun saveContact(fingerprint: String, name: String) {
        prefs?.edit()?.putString("contact_$fingerprint", name.trim().take(32))?.apply(); ui?.invoke()
    }
    fun removeContact(fingerprint: String) { prefs?.edit()?.remove("contact_$fingerprint")?.apply(); ui?.invoke() }
    fun renameDevice(name: String) {
        val clean = name.trim().filter { it >= ' ' }.take(24)
        if (clean.isBlank()) return
        myName = clean
        prefs?.edit()?.putString("name", clean)?.apply()
        messenger?.setName(clean)
        ui?.invoke()
    }

    private fun add(s: String) {
        synchronized(lock) { lines.add(s); if (lines.size > 500) lines.removeAt(0) }
        ui?.invoke()
    }

    @Synchronized
    fun start(ctx: Context) {
        if (running) return
        val prefs = ctx.applicationContext.getSharedPreferences("mesh", Context.MODE_PRIVATE)
        this.prefs = prefs
        val id = loadOrCreate(prefs)
        identity = id
        myName = prefs.getString("name", null) ?: ("phone-" + id.fingerprint().substring(0, 4)).also {
            prefs.edit().putString("name", it).apply()
        }
        val b = BleMesh(
            ctx.applicationContext, id.hash,
            onMessage = { p -> messenger?.onPacket(p) },
            onStatus = { add("· $it") },
            onLinkUp = { messenger?.announce(); messenger?.sendAvatar() },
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
        val savedAvatar = prefs.getString("avatar_bytes", null)
        if (savedAvatar != null) try { messenger?.setAvatar(android.util.Base64.decode(savedAvatar, android.util.Base64.DEFAULT)) } catch (_: Exception) {}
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
        val ok = messenger?.sendPublic(text) ?: false
        add(if (ok) "me (public): $text" else "· message is too large or mesh is stopped")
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
