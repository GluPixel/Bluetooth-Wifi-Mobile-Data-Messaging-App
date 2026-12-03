package com.example.meshchat

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Base64
import mesh.Crypto
import mesh.Identity
import mesh.Messenger
import java.util.Collections

/**
 * Lives as long as the app process. MeshService keeps it running with the screen off;
 * the Activity only reads from it and calls the send/profile/contact/reaction functions.
 */
object MeshRuntime {
    class Convo(
        val key: String,
        val title: String,
        val peer: Messenger.Peer?,
        val preview: String,
        val ts: Long,
        val unread: Int,
        val saved: Boolean = false,
    )

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var appCtx: Context
    private lateinit var prefs: SharedPreferences
    private lateinit var store: Store
    private var inited = false
    private var identity: Identity? = null
    private var ble: BleMesh? = null
    private var messenger: Messenger? = null
    private var cached: List<Messenger.Peer> = emptyList()
    private val savedFps: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    @Volatile var ui: (() -> Unit)? = null
    @Volatile var openConv: String? = null
    @Volatile var running = false
        private set
    @Volatile var links = 0
        private set
    @Volatile var name = ""
        private set
    @Volatile var avatar: ByteArray? = null
        private set

    private val announcer = object : Runnable {
        override fun run() { messenger?.announce(); handler.postDelayed(this, 60_000) }
    }
    private val avatarAnnouncer = object : Runnable {
        override fun run() { messenger?.announceAvatar(); handler.postDelayed(this, 600_000) }
    }

    @Synchronized
    fun init(ctx: Context) {
        if (inited) return
        appCtx = ctx.applicationContext
        prefs = appCtx.getSharedPreferences("mesh", Context.MODE_PRIVATE)
        store = Store(appCtx)
        val id = loadOrCreate()
        identity = id
        name = prefs.getString("name", null) ?: ("phone-" + id.fingerprint().substring(0, 4)).also {
            prefs.edit().putString("name", it).apply()
        }
        avatar = prefs.getString("avatar", null)?.let { Base64.decode(it, Base64.NO_WRAP) }
        cached = store.loadPeers()
        savedFps.clear()
        savedFps.addAll(store.savedFingerprints())
        inited = true
    }

    private val diagLines = ArrayDeque<String>()
    private fun addDiag(s: String) {
        synchronized(diagLines) { diagLines.addLast(Ui.clock() + " " + s); while (diagLines.size > 40) diagLines.removeFirst() }
    }

    fun diag(): String {
        val head = ble?.diag() ?: "mesh is off"
        val lines = synchronized(diagLines) { diagLines.takeLast(14).joinToString("\n") }
        return head + "\n" + lines
    }

    fun fingerprint(): String = identity?.fingerprint() ?: ""
    fun publicKeyHex(): String = identity?.pub?.let { hex(it) } ?: ""
    fun peers(): List<Messenger.Peer> = messenger?.peers() ?: cached
    fun peer(fp: String): Messenger.Peer? = peers().firstOrNull { it.fingerprint == fp }
    fun messages(conv: String): List<Msg> = store.messages(conv)
    fun markRead(conv: String) = store.markRead(conv)
    fun isSaved(fp: String): Boolean = savedFps.contains(fp)

    fun deleteMessage(rowId: Long) {
        if (!inited) return
        store.deleteMsg(rowId)
        ui?.invoke()
    }

    @Synchronized
    fun setSaved(fp: String, saved: Boolean) {
        if (!inited) return
        val existing = peer(fp)
        if (saved) {
            savedFps.add(fp)
            if (existing != null) store.savePeer(existing, true)
            else store.setSaved(fp, true)
        } else {
            savedFps.remove(fp)
            store.setSaved(fp, false)
        }
        ui?.invoke()
    }

    @Synchronized
    fun addContactByPublicKey(rawKeyInput: String, customNameInput: String): Pair<Boolean, String> {
        if (!inited) return false to "App not initialized"
        val cleanHex = rawKeyInput.trim().replace("\\s+".toRegex(), "").removePrefix("0x").removePrefix("0X")
        if (cleanHex.length != Crypto.PUB_LEN * 2) {
            return false to "Public key must be ${Crypto.PUB_LEN} bytes (${Crypto.PUB_LEN * 2} hex characters)"
        }
        val pubBytes = try {
            unhex(cleanHex)
        } catch (_: Exception) {
            return false to "Invalid hex characters in public key"
        }
        try {
            Crypto.pubFromBytes(pubBytes)
        } catch (_: Exception) {
            return false to "Invalid P-256 public key"
        }
        val myPub = identity?.pub
        if (myPub != null && myPub.contentEquals(pubBytes)) {
            return false to "That is your own public key"
        }

        val fp = Crypto.fingerprint(pubBytes)
        val existing = peer(fp)
        val trimmedName = customNameInput.trim().take(24)
        val finalName = when {
            trimmedName.isNotEmpty() -> trimmedName
            existing != null && existing.name.isNotBlank() && existing.name != "unknown" -> existing.name
            else -> "contact-" + fp.replace("-", "").take(6)
        }
        val contact = Messenger.Peer(pubBytes, finalName, existing?.avatar, existing?.lastSeen ?: 0L)
        savedFps.add(fp)
        store.savePeer(contact, true)

        val currentList = peers().toMutableList()
        val idx = currentList.indexOfFirst { it.fingerprint == fp }
        if (idx >= 0) currentList[idx] = contact else currentList.add(contact)
        cached = currentList
        messenger?.restorePeers(listOf(contact))
        ui?.invoke()
        return true to "Saved $finalName"
    }

    fun conversations(): List<Convo> {
        val out = ArrayList<Convo>()
        val pub = store.lastMessage("public")
        val pubPreview = if (pub == null) "Everyone nearby can read this room"
            else (if (pub.mine) "You" else pub.author) + ": " + pub.text
        val rest = peers().map { p ->
            val last = store.lastMessage(p.fingerprint)
            val isSavedPeer = savedFps.contains(p.fingerprint)
            val preview = if (last == null) {
                if (isSavedPeer) "Saved contact · Say hi 👋" else "Say hi 👋"
            } else {
                (if (last.mine) "You: " else "") + last.text
            }
            Convo(p.fingerprint, p.name, p, preview, last?.ts ?: 0L, store.unread(p.fingerprint), isSavedPeer)
        }.sortedWith(
            compareByDescending<Convo> { it.ts }
                .thenByDescending { it.saved }
                .thenByDescending { it.peer?.lastSeen ?: 0L },
        )
        out.add(Convo("public", "Public room", null, pubPreview, pub?.ts ?: 0L, store.unread("public"), false))
        out.addAll(rest)
        return out
    }

    @Synchronized
    fun start(ctx: Context) {
        init(ctx)
        if (running) return
        val id = identity ?: return
        val b = BleMesh(
            appCtx, id.hash,
            onMessage = { p -> messenger?.onPacket(p) },
            onStatus = { s -> addDiag(s); ui?.invoke() },
            onLinkUp = { messenger?.announce(); messenger?.announceAvatar() },
            onLinks = { n -> links = n; ui?.invoke() },
        )
        val m = Messenger(
            id, name, avatar,
            Messenger.Sender { r, pl -> b.send(r, pl) },
            object : Messenger.Listener {
                override fun onPeersChanged() {
                    messenger?.peers()?.forEach { store.savePeer(it) }
                    ui?.invoke()
                }

                override fun onChat(from: Messenger.Peer, text: String, isPrivate: Boolean, msgId: String?) {
                    onReply(from, text, isPrivate, msgId, "", "", "")
                }

                override fun onReply(
                    from: Messenger.Peer,
                    text: String,
                    isPrivate: Boolean,
                    msgId: String?,
                    replyToId: String,
                    replyToAuthor: String,
                    replyToText: String,
                ) {
                    val conv = if (isPrivate) from.fingerprint else "public"
                    val visible = ui != null && openConv == conv
                    store.savePeer(from)
                    store.addMsg(
                        conv, false, System.currentTimeMillis(), text, isPrivate, msgId,
                        from.name, from.fingerprint, visible, replyToId, replyToAuthor, replyToText,
                    )
                    if (ui == null) {
                        notifyMsg(conv, if (isPrivate) from.name else "Public room", if (isPrivate) text else "${from.name}: $text")
                    }
                    ui?.invoke()
                }

                override fun onReaction(from: Messenger.Peer, targetMsgId: String, emoji: String, isPrivate: Boolean) {
                    store.savePeer(from)
                    store.toggleReaction(targetMsgId, -1L, emoji, from.fingerprint)
                    ui?.invoke()
                }

                override fun onDelivered(msgId: String) {
                    store.markDelivered(msgId)
                    ui?.invoke()
                }
            },
        )
        m.restorePeers(cached)
        ble = b
        messenger = m
        running = true
        b.start()
        handler.postDelayed(announcer, 3_000)
        handler.postDelayed(avatarAnnouncer, 8_000)
        ui?.invoke()
    }

    @Synchronized
    fun stop() {
        handler.removeCallbacks(announcer)
        handler.removeCallbacks(avatarAnnouncer)
        ble?.stop(); ble = null
        messenger?.peers()?.let { cached = it }
        messenger = null
        running = false
        links = 0
        ui?.invoke()
    }

    fun sendPublic(text: String, replyTo: Msg? = null): Boolean {
        val m = messenger ?: return false
        val rId = replyTo?.mid ?: ""
        val rAuth = replyTo?.let { if (it.mine) name else it.author } ?: ""
        val rTxt = replyTo?.text?.take(120) ?: ""
        m.sendPublicReply(text, rId, rAuth, rTxt)
        store.addMsg("public", true, System.currentTimeMillis(), text, false, null, name, fingerprint(), true, rId, rAuth, rTxt)
        ui?.invoke()
        return true
    }

    fun sendPrivate(fp: String, text: String, replyTo: Msg? = null): Boolean {
        val m = messenger ?: return false
        val p = m.peers().firstOrNull { it.fingerprint == fp } ?: return false
        val rId = replyTo?.mid ?: ""
        val rAuth = replyTo?.let { if (it.mine) name else it.author } ?: ""
        val rTxt = replyTo?.text?.take(120) ?: ""
        val id = m.sendPrivateReply(p, text, rId, rAuth, rTxt) ?: return false
        store.addMsg(fp, true, System.currentTimeMillis(), text, true, id, name, fingerprint(), true, rId, rAuth, rTxt)
        ui?.invoke()
        return true
    }

    fun sendReaction(conv: String, target: Msg, emoji: String) {
        if (!inited) return
        val meFp = fingerprint()
        store.toggleReaction(target.mid, target.id, emoji, meFp)
        if (!target.mid.isNullOrBlank()) {
            if (conv == "public") {
                messenger?.sendReaction(null, target.mid, emoji)
            } else {
                val p = peer(conv)
                if (p != null) messenger?.sendReaction(p, target.mid, emoji)
            }
        }
        ui?.invoke()
    }

    fun setProfile(newName: String, newAvatar: ByteArray?) {
        val n = newName.trim().take(24).ifEmpty { name }
        name = n
        avatar = newAvatar
        val e = prefs.edit().putString("name", n)
        if (newAvatar == null) e.remove("avatar") else e.putString("avatar", Base64.encodeToString(newAvatar, Base64.NO_WRAP))
        e.apply()
        messenger?.setProfile(n, newAvatar)
        ui?.invoke()
    }

    private fun notifyMsg(conv: String, title: String, body: String) {
        val nm = appCtx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("msgs", "Messages", NotificationManager.IMPORTANCE_HIGH))
        val open = Intent(appCtx, MainActivity::class.java).putExtra("conv", conv)
        val pi = PendingIntent.getActivity(appCtx, conv.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(appCtx, "msgs")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title).setContentText(body)
            .setContentIntent(pi).setAutoCancel(true).build()
        nm.notify(conv.hashCode(), n)
    }

    private fun loadOrCreate(): Identity {
        val priv = prefs.getString("priv", null)
        val pub = prefs.getString("pub", null)
        if (priv != null && pub != null) {
            try { return Identity.load(unhex(priv), unhex(pub)) } catch (_: Exception) {}
        }
        val id = Identity.generate()
        prefs.edit().putString("priv", hex(id.privBytes())).putString("pub", hex(id.pub)).apply()
        return id
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}