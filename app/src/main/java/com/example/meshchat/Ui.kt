package com.example.meshchat

import android.content.Context
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.TextPaint
import android.util.TypedValue
import android.view.View
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs
import kotlin.math.min

class Pal(
    val bg: Int,
    val bar: Int,
    val surface: Int,
    val surfaceHigh: Int,
    val field: Int,
    val text: Int,
    val sub: Int,
    val accent: Int,
    val accentSoft: Int,
    val mine: Int,
    val mineText: Int,
    val them: Int,
    val themText: Int,
    val ok: Int,
    val warn: Int,
    val border: Int,
    val dark: Boolean,
)

object Ui {
    fun pal(ctx: Context): Pal {
        val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (dark) Pal(
            bg = 0xFF0E131A.toInt(),
            bar = 0xFF141B24.toInt(),
            surface = 0xFF1A2330.toInt(),
            surfaceHigh = 0xFF222D3D.toInt(),
            field = 0xFF243040.toInt(),
            text = 0xFFF2F6FA.toInt(),
            sub = 0xFF93A3B8.toInt(),
            accent = 0xFF38BDF8.toInt(),
            accentSoft = 0xFF17364A.toInt(),
            mine = 0xFF0284C7.toInt(),
            mineText = 0xFFFFFFFF.toInt(),
            them = 0xFF1E293B.toInt(),
            themText = 0xFFF1F5F9.toInt(),
            ok = 0xFF34D399.toInt(),
            warn = 0xFFFBBF24.toInt(),
            border = 0xFF2B384A.toInt(),
            dark = true,
        ) else Pal(
            bg = 0xFFF4F7FB.toInt(),
            bar = 0xFFFFFFFF.toInt(),
            surface = 0xFFFFFFFF.toInt(),
            surfaceHigh = 0xFFEBF1F8.toInt(),
            field = 0xFFEEF3F9.toInt(),
            text = 0xFF0F172A.toInt(),
            sub = 0xFF64748B.toInt(),
            accent = 0xFF0284C7.toInt(),
            accentSoft = 0xFFE0F2FE.toInt(),
            mine = 0xFF0284C7.toInt(),
            mineText = 0xFFFFFFFF.toInt(),
            them = 0xFFFFFFFF.toInt(),
            themText = 0xFF0F172A.toInt(),
            ok = 0xFF059669.toInt(),
            warn = 0xFFD97706.toInt(),
            border = 0xFFE2E8F0.toInt(),
            dark = false,
        )
    }

    fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    fun round(color: Int, radiusPx: Float, strokeColor: Int = Color.TRANSPARENT, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radiusPx
            if (strokePx > 0) setStroke(strokePx, strokeColor)
        }

    fun bubbleShape(
        color: Int,
        topLeft: Float,
        topRight: Float,
        bottomRight: Float,
        bottomLeft: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokePx: Int = 0,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadii = floatArrayOf(
            topLeft, topLeft,
            topRight, topRight,
            bottomRight, bottomRight,
            bottomLeft, bottomLeft,
        )
        if (strokePx > 0) setStroke(strokePx, strokeColor)
    }

    fun oval(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    fun avatarColor(fp: String): Int {
        val palette = intArrayOf(
            0xFF0284C7.toInt(), 0xFF0D9488.toInt(), 0xFF2563EB.toInt(), 0xFF7C3AED.toInt(),
            0xFFDB2777.toInt(), 0xFFD97706.toInt(), 0xFF059669.toInt(), 0xFF4F46E5.toInt(),
        )
        var h = 0
        for (ch in fp) h = h * 31 + ch.code
        return palette[abs(h) % palette.size]
    }

    fun initials(name: String): String {
        val parts = name.trim().split("\\s+".toRegex()).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return "?"
        return if (parts.size == 1) parts[0].take(2).uppercase(Locale.getDefault())
        else (parts[0].take(1) + parts[1].take(1)).uppercase(Locale.getDefault())
    }

    fun timeText(ts: Long): String {
        if (ts <= 0L) return ""
        val now = Calendar.getInstance()
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        val sameDay = now.get(Calendar.YEAR) == cal.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
        return if (sameDay) SimpleDateFormat("HH:mm", Locale.getDefault()).format(cal.time)
        else SimpleDateFormat("MMM d", Locale.getDefault()).format(cal.time)
    }

    fun ago(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(1L)
        return when {
            s < 60L -> "${s}s ago"
            s < 3600L -> "${s / 60L}m ago"
            s < 86400L -> "${s / 3600L}h ago"
            else -> "${s / 86400L}d ago"
        }
    }

    fun clock(): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

    fun avatarFromUri(ctx: Context, uri: Uri): ByteArray? {
        return try {
            ctx.contentResolver.openInputStream(uri)?.use { stream ->
                val raw = BitmapFactory.decodeStream(stream) ?: return null
                val side = min(raw.width, raw.height)
                val x = (raw.width - side) / 2
                val y = (raw.height - side) / 2
                val square = Bitmap.createBitmap(raw, x, y, side, side)
                val scaled = Bitmap.createScaledBitmap(square, 160, 160, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }
}

class AvatarView(context: Context) : View(context) {
    private var labelText = "?"
    private var bgColor = Ui.avatarColor("default")
    private var photo: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    fun special(glyph: String, color: Int) {
        photo = null
        labelText = glyph
        bgColor = color
        invalidate()
    }

    fun set(name: String, fp: String, avatarBytes: ByteArray?) {
        labelText = Ui.initials(name)
        bgColor = Ui.avatarColor(fp)
        photo = avatarBytes?.let {
            try { BitmapFactory.decodeByteArray(it, 0, it.size) } catch (_: Exception) { null }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = min(w, h) / 2f
        val cx = w / 2f
        val cy = h / 2f

        val bmp = photo
        if (bmp != null) {
            val shader = BitmapShader(
                Bitmap.createScaledBitmap(bmp, width.coerceAtLeast(1), height.coerceAtLeast(1), true),
                Shader.TileMode.CLAMP,
                Shader.TileMode.CLAMP,
            )
            paint.shader = shader
            canvas.drawCircle(cx, cy, r, paint)
            paint.shader = null
        } else {
            paint.shader = null
            paint.color = bgColor
            canvas.drawCircle(cx, cy, r, paint)
            textPaint.textSize = r * if (labelText.length <= 1) 1.05f else 0.72f
            val yOffset = (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(labelText, cx, cy - yOffset, textPaint)
        }
    }
}