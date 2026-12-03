package com.example.meshchat

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import mesh.Messenger

class Msg(
    val id: Long, val conv: String, val mine: Boolean, val ts: Long, val text: String,
    val priv: Boolean, val mid: String?, val delivered: Boolean, val author: String, val afp: String,
)

/** Saves chat history and contacts so they survive closing the app. */
class Store(ctx: Context) : SQLiteOpenHelper(ctx, "mesh.db", null, 2) {
    private val cols = "_id, conv, mine, ts, text, priv, mid, delivered, author, afp"

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE msgs(_id INTEGER PRIMARY KEY AUTOINCREMENT, conv TEXT, mine INTEGER, ts INTEGER, text TEXT, priv INTEGER, mid TEXT, delivered INTEGER DEFAULT 0, author TEXT, afp TEXT, read INTEGER DEFAULT 1)")
        db.execSQL("CREATE INDEX msgs_conv ON msgs(conv)")
        db.execSQL("CREATE TABLE peers(fp TEXT PRIMARY KEY, pub BLOB, name TEXT, avatar BLOB, seen INTEGER, saved INTEGER DEFAULT 0)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE peers ADD COLUMN saved INTEGER DEFAULT 0")
            } catch (_: Exception) {
                // Column already exists
            }
        }
    }

    private fun read(c: Cursor) = Msg(
        c.getLong(0), c.getString(1), c.getInt(2) == 1, c.getLong(3), c.getString(4),
        c.getInt(5) == 1, c.getString(6), c.getInt(7) == 1, c.getString(8) ?: "", c.getString(9) ?: "",
    )

    fun addMsg(conv: String, mine: Boolean, ts: Long, text: String, priv: Boolean, mid: String?,
               author: String, afp: String, read: Boolean) {
        val v = ContentValues()
        v.put("conv", conv); v.put("mine", if (mine) 1 else 0); v.put("ts", ts); v.put("text", text)
        v.put("priv", if (priv) 1 else 0); v.put("mid", mid); v.put("author", author); v.put("afp", afp)
        v.put("read", if (read) 1 else 0)
        writableDatabase.insert("msgs", null, v)
    }

    fun markDelivered(mid: String) {
        writableDatabase.execSQL("UPDATE msgs SET delivered=1 WHERE mid=? AND mine=1", arrayOf<Any>(mid))
    }

    fun messages(conv: String): List<Msg> {
        val out = ArrayList<Msg>()
        readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE conv=? ORDER BY _id DESC LIMIT 300", arrayOf(conv))
            .use { c -> while (c.moveToNext()) out.add(read(c)) }
        out.reverse()
        return out
    }

    fun lastMessage(conv: String): Msg? {
        readableDatabase.rawQuery("SELECT $cols FROM msgs WHERE conv=? ORDER BY _id DESC LIMIT 1", arrayOf(conv))
            .use { c -> return if (c.moveToFirst()) read(c) else null }
    }

    fun unread(conv: String): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM msgs WHERE conv=? AND read=0 AND mine=0", arrayOf(conv))
            .use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun markRead(conv: String) {
        writableDatabase.execSQL("UPDATE msgs SET read=1 WHERE conv=? AND read=0", arrayOf<Any>(conv))
    }

    fun isSaved(fp: String): Boolean {
        readableDatabase.rawQuery("SELECT saved FROM peers WHERE fp=? LIMIT 1", arrayOf(fp)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) == 1 else false
        }
    }

    fun setSaved(fp: String, saved: Boolean) {
        writableDatabase.execSQL(
            "UPDATE peers SET saved=? WHERE fp=?",
            arrayOf<Any>(if (saved) 1 else 0, fp),
        )
    }

    fun savedFingerprints(): Set<String> {
        val out = LinkedHashSet<String>()
        readableDatabase.rawQuery("SELECT fp FROM peers WHERE saved=1", null).use { c ->
            while (c.moveToNext()) {
                val fp = c.getString(0)
                if (!fp.isNullOrEmpty()) out.add(fp)
            }
        }
        return out
    }

    fun savePeer(p: Messenger.Peer, savedOverride: Boolean? = null) {
        val existingSaved = savedOverride ?: isSaved(p.fingerprint)
        val v = ContentValues()
        v.put("fp", p.fingerprint); v.put("pub", p.pub); v.put("name", p.name)
        v.put("avatar", p.avatar); v.put("seen", p.lastSeen)
        v.put("saved", if (existingSaved) 1 else 0)
        writableDatabase.insertWithOnConflict("peers", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadPeers(): List<Messenger.Peer> {
        val out = ArrayList<Messenger.Peer>()
        readableDatabase.rawQuery("SELECT pub, name, avatar, seen FROM peers", null).use { c ->
            while (c.moveToNext()) out.add(Messenger.Peer(c.getBlob(0), c.getString(1), c.getBlob(2), c.getLong(3)))
        }
        return out
    }
}