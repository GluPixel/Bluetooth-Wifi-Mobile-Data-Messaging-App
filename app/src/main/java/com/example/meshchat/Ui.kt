package com.example.meshchat

import android.content.Context
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.View
import java.io.ByteArrayOutputStream
import java.util.Calendar
import kotlin.math.min

/** Colours. Follows the phone's light/dark setting. */
class Pal(val dark: Boolean) {
    val bg = if (dark) 0xFF0B0F14.toInt() else 0xFFF3F5FA.toInt()
    val bar = if (dark) 0xFF111720.toInt() else 0xFFFFFFFF.toInt()
    val surface = if (dark) 0xFF171E28.toInt() else 0xFFFFFFFF.toInt()
    val field = if (dark) 0xFF1D2531.toInt() else 0xFFE9EDF5.toInt()
    val text = if (dark) 0xFFF3F4F6.toInt() else 0xFF111827.toInt()
    val sub = if (dark) 0xFF9AA4B2.toInt() else 0xFF6B7280.toInt()
    val accent = if (dark) 0xFF4C8DFF.toInt() else 0xFF2F6BFF.toInt()
    val mine = if (dark) 0xFF2F6BFF.toInt() else 0xFF2F6BFF.toInt()
    val mineText = 0xFFFFFFFF.toInt()
    val them = if (dark) 0xFF1F2733.toInt() else 0xFFFFFFFF.toInt()
    val themText = if (dark) 0xFFF3F4F6.toInt() else 0xFF111827.toInt()
    val divider = if (dark) 0xFF1F2733.toInt() else 0xFFE5E8EF.toInt()
    val ok = 0xFF22C55E.toInt()
    val warn = 0xFFF59E0B.toInt()
}

object Ui {
    fun pal(ctx: Context) =
        Pal((ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)

    fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    fun round(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = radius }

    fun oval(color: Int): GradientDrawable =
        GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    /** A friendly colour picked from a key, so everyone without a photo still looks distinct. */
    fun avatarColor(key: String): Int {
        val h = ((key.hashCode() and 0x7fffffff) % 360).toFloat()
        return Color.HSVToColor(floatArrayOf(h, 0.5f, 0.78f))
    }

    fun timeText(ts: Long): String {
        val now = Calendar.getInstance()
        val t = Calendar.getInstance().apply { timeInMillis = ts }
        val same = now.get(Calendar.YEAR) == t.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == t.get(Calendar.DAY_OF_YEAR)
        return java.text.SimpleDateFormat(if (same) "HH:mm" else "d MMM", java.util.Locale.getDefault()).format(java.util.Date(ts))
    }

    fun clock(): String = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())

    fun ago(ms: Long): String {
        val s = ms / 1000
        return when {
            s < 60 -> "just now"
            s < 3600 -> "${s / 60} min ago"
            s < 86400 -> "${s / 3600} h ago"
            else -> "${s / 86400} d ago"
        }
    }

    /** Picks the middle square of the photo, shrinks it to 64x64 and compresses it so it travels fast over Bluetooth. */
    fun avatarFromUri(ctx: Context, uri: Uri): ByteArray? {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 256 && bounds.outHeight / (sample * 2) >= 256) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val src = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val side = min(src.width, src.height)
            val square = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
            val small = Bitmap.createScaledBitmap(square, 64, 64, true)
            var q = 80
            var out: ByteArray
            do {
                val bos = ByteArrayOutputStream()
                small.compress(Bitmap.CompressFormat.JPEG, q, bos)
                out = bos.toByteArray()
                q -= 10
            } while (out.size > 2500 && q > 20)
            return out
        } catch (e: Exception) {
            return null
        }
    }
}

/** A round profile picture, or a coloured circle with the first letter when there's no photo. */
class AvatarView(ctx: Context) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }
    private var bmp: Bitmap? = null
    private var letter = "?"
    private var fill = Color.GRAY

    fun set(name: String, key: String, jpeg: ByteArray?) {
        letter = name.trim().take(1).uppercase().ifEmpty { "?" }
        fill = Ui.avatarColor(key)
        bmp = if (jpeg != null) BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) else null
        invalidate()
    }

    fun special(l: String, color: Int) { letter = l; fill = color; bmp = null; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = min(w, h) / 2f
        val b = bmp
        if (b != null) {
            val shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val m = Matrix()
            m.setScale(w / b.width, h / b.height)
            shader.setLocalMatrix(m)
            paint.shader = shader
        } else {
            paint.shader = null
            paint.color = fill
        }
        c.drawCircle(w / 2, h / 2, r, paint)
        if (b == null) {
            textPaint.textSize = r * 0.95f
            val y = h / 2 - (textPaint.descent() + textPaint.ascent()) / 2
            c.drawText(letter, w / 2, y, textPaint)
        }
    }
}
