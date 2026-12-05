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
    val err: Int,
    val border: Int,
    val unreadBg: Int,
    val unreadText: Int,
    val nearby: Int,
    val quoteMine: Int,
    val quoteTheirs: Int,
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
            err = 0xFFF87171.toInt(),
            border = 0xFF2B384A.toInt(),
            unreadBg = 0xFF38BDF8.toInt(),
            unreadText = 0xFF0E131A.toInt(),
            nearby = 0xFF34D399.toInt(),
            quoteMine = 0xFF0369A1.toInt(),
            quoteTheirs = 0xFF222D3D.toInt(),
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
            err = 0xFFDC2626.toInt(),
            border = 0xFFE2E8F0.toInt(),
            unreadBg = 0xFF0284C7.toInt(),
            unreadText = 0xFFFFFFFF.toInt(),
            nearby = 0xFF059669.toInt(),
            quoteMine = 0xFF0369A1.toInt(),
            quoteTheirs = 0xFFEBF1F8.toInt(),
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

    fun dayText(ts: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        return SimpleDateFormat("EEEE, MMM d", Locale.getDefault()).format(cal.time)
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
    private var fgColor = Color.WHITE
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

    /** Spec style: raised circle with accent initials. */
    fun plain(pal: Pal) {
        bgColor = pal.surfaceHigh
        fgColor = pal.accent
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
            textPaint.color = fgColor
            textPaint.textSize = r * if (labelText.length <= 1) 1.05f else 0.72f
            val yOffset = (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(labelText, cx, cy - yOffset, textPaint)
        }
    }
}
/** Delivery state glyph, 12dp: clock = waiting, check = handed to a phone, double check = arrived, ! = failed. */
class TickView(context: Context, private val mode: Int, tint: Int) : View(context) {
    companion object { const val CLOCK = 0; const val CHECK = 1; const val CHECK2 = 2; const val FAIL = 3 }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * context.resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = tint
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = tint
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val s = min(w, h)
        val p = Path()
        when (mode) {
            CLOCK -> {
                canvas.drawCircle(s / 2f, s / 2f, s / 2f - stroke.strokeWidth / 2f, stroke)
                canvas.drawLine(s / 2f, s / 2f, s / 2f, s * 0.28f, stroke)
                canvas.drawLine(s / 2f, s / 2f, s * 0.68f, s * 0.58f, stroke)
            }
            CHECK -> check(p, s, 0f)
            CHECK2 -> {
                check(p, s, -s * 0.20f)
                canvas.drawPath(p, stroke)
                p.reset()
                check(p, s, s * 0.20f)
            }
            else -> {
                textPaint.textSize = s
                val y = (textPaint.descent() + textPaint.ascent()) / 2f
                canvas.drawText("!", s / 2f, s / 2f - y, textPaint)
            }
        }
        if (mode == CHECK || mode == CHECK2) canvas.drawPath(p, stroke)
    }

    private fun check(p: Path, s: Float, dx: Float) {
        p.moveTo(s * 0.14f + dx, s * 0.54f)
        p.lineTo(s * 0.40f + dx, s * 0.80f)
        p.lineTo(s * 0.86f + dx, s * 0.22f)
    }
}

/** Empty-state icons drawn with strokes: speech bubble, nearby arcs, magnifier, Bluetooth off. */
class IconView(context: Context, private val kind: Int, private val tint: Int, private val strike: Int) : View(context) {
    companion object { const val CHAT = 0; const val NEARBY = 1; const val SEARCH = 2; const val BT_OFF = 3 }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val d = Ui.dp(context, 1).toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = tint
        }
        when (kind) {
            CHAT -> {
                canvas.drawRoundRect(RectF(cx - 24f * d, cy - 22f * d, cx + 24f * d, cy + 18f * d), 12f * d, 12f * d, p)
                val tail = Path().apply {
                    moveTo(cx - 10f * d, cy + 18f * d)
                    lineTo(cx - 14f * d, cy + 28f * d)
                    lineTo(cx + 2f * d, cy + 18f * d)
                }
                canvas.drawPath(tail, p)
            }
            NEARBY, BT_OFF -> {
                val base = cy + 16f * d
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint }
                canvas.drawCircle(cx, base, 6f * d, fill)
                for (r in intArrayOf(16, 26, 36)) {
                    canvas.drawArc(RectF(cx - r * d, base - r * d, cx + r * d, base + r * d), 200f, 140f, false, p)
                }
                if (kind == BT_OFF) {
                    val sp = Paint(p).apply { color = strike }
                    canvas.drawLine(cx - 22f * d, base + 12f * d, cx + 22f * d, base - 40f * d, sp)
                }
            }
            else -> {
                canvas.drawCircle(cx - 4f * d, cy - 4f * d, 14f * d, p)
                canvas.drawLine(cx + 6f * d, cy + 6f * d, cx + 18f * d, cy + 18f * d, p)
            }
        }
    }
}

/** Three bars, filled by signal strength. */
class SignalBarsView(context: Context, private val level: Int, private val on: Int, private val off: Int) : View(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(Ui.dp(context, 13), Ui.dp(context, 14))
    }

    override fun onDraw(canvas: Canvas) {
        val d = Ui.dp(context, 1).toFloat()
        val heights = floatArrayOf(6f, 10f, 14f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        for (i in 0..2) {
            p.color = if (i < level) on else off
            val left = i * 5f * d
            canvas.drawRect(RectF(left, 14f * d - heights[i] * d, left + 3f * d, 14f * d), p)
        }
    }
}

/** Flat concentric-ring mesh radar with a dot per nearby peer. */
class RadarView(context: Context, private var count: Int, private val ring: Int, private val dot: Int, private val accent: Int) : View(context) {
    fun peers(n: Int) { count = n; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        val d = context.resources.displayMetrics.density
        val maxR = min(w, h) / 2f - 6f * d
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f * d
            color = ring
        }
        for (i in 1..3) canvas.drawCircle(cx, cy, maxR * i / 3f, line)
        val center = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
        canvas.drawCircle(cx, cy, 6f * d, center)
        val n = count.coerceIn(0, 6)
        if (n == 0) return
        val pd = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = dot }
        for (i in 0 until n) {
            val angle = (Math.PI * 2.0 * i / n) - Math.PI / 2.0
            val r = maxR * (0.45f + 0.18f * (i % 3))
            val x = cx + (Math.cos(angle) * r).toFloat()
            val y = cy + (Math.sin(angle) * r).toFloat()
            canvas.drawCircle(x, y, 7f * d, pd)
        }
    }
}

/** Paper plane for the send button. */
class PlaneView(context: Context, tint: Int) : View(context) {
    var tint: Int = tint
        set(v) { field = v; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val path = Path().apply {
            moveTo(w * 0.08f, h * 0.46f)
            lineTo(w * 0.92f, h * 0.10f)
            lineTo(w * 0.62f, h * 0.90f)
            lineTo(w * 0.46f, h * 0.56f)
            close()
        }
        canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = tint })
    }
}

/** Voice waveform bars for the voice-message button and voice bubbles. */
class VoiceWavesView(context: Context, tint: Int) : View(context) {
    var tint: Int = tint
        set(v) { field = v; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            strokeCap = Paint.Cap.ROUND
            strokeWidth = (w * 0.12f).coerceAtLeast(2f)
        }
        val heights = floatArrayOf(0.32f, 0.64f, 0.90f, 0.56f, 0.36f)
        val step = w / (heights.size + 1)
        for (i in heights.indices) {
            val x = step * (i + 1)
            val bh = h * heights[i]
            val top = (h - bh) / 2f
            canvas.drawLine(x, top, x, top + bh, paint)
        }
    }
}