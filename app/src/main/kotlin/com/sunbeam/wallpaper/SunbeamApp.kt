package com.sunbeam.wallpaper

import android.app.Activity
import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.*
import kotlin.random.Random

private const val PREFS_NAME = "sunbeam_prefs"
private const val KEY_MOOD = "mood"
private const val KEY_SMOOTH = "smooth_beam"
private const val KEY_DRIFT = "auto_drift"

private data class MoodPalette(
    val label: String,
    val skyTop: Int,
    val skyMid: Int,
    val skyBot: Int,
    val cloudFill: Int,
    val cloudRim: Int,
    val beamR: Int,
    val beamG: Int,
    val beamB: Int,
    val midR: Int,
    val midG: Int,
    val midB: Int,
    val grassDark: Int,
    val grassMid: Int,
    val spotInner: Int,
    val spotMid: Int,
    val spotOuter: Int,
    val fgDark: Int,
    val fgMid: Int,
    val hasRain: Boolean,
    val pureBlackBottom: Boolean
)

private val MOODS = mapOf(
    "amoled" to MoodPalette(
        "AMOLED", 0xFF000000.toInt(), 0xFF07090F.toInt(), 0xFF151824.toInt(),
        0xFF12151F.toInt(), 0xFF2C3142.toInt(),
        250, 234, 208, 148, 128, 118,
        0xFF132419.toInt(), 0xFF2A4E28.toInt(),
        0xFFE7FF96.toInt(), 0xFF8AD444.toInt(), 0xFF427C2B.toInt(),
        0xFF050907.toInt(), 0xFF101D15.toInt(), false, true
    ),
    "sunbeam" to MoodPalette(
        "Sunbeam", 0xFF111520.toInt(), 0xFF171B27.toInt(), 0xFF1F222E.toInt(),
        0xFF1E212E.toInt(), 0xFF34384A.toInt(),
        248, 232, 206, 152, 132, 122,
        0xFF203625.toInt(), 0xFF376131.toInt(),
        0xFFE0FC8F.toInt(), 0xFF8AD145.toInt(), 0xFF508E32.toInt(),
        0xFF121C19.toInt(), 0xFF1E3125.toInt(), false, false
    ),
    "golden" to MoodPalette(
        "Golden", 0xFF0B0812.toInt(), 0xFF1B1424.toInt(), 0xFF2E1F2B.toInt(),
        0xFF241B29.toInt(), 0xFF4F3842.toInt(),
        255, 198, 132, 168, 98, 76,
        0xFF1C2115.toInt(), 0xFF4C5228.toInt(),
        0xFFFFE88C.toInt(), 0xFFC4A83D.toInt(), 0xFF706526.toInt(),
        0xFF0A0B09.toInt(), 0xFF1F2216.toInt(), false, false
    ),
    "storm" to MoodPalette(
        "Storm", 0xFF04070D.toInt(), 0xFF0D131F.toInt(), 0xFF161F2E.toInt(),
        0xFF131926.toInt(), 0xFF2E3E57.toInt(),
        204, 224, 248, 92, 114, 140,
        0xFF101D1C.toInt(), 0xFF244038.toInt(),
        0xFFC8F5C8.toInt(), 0xFF5EA872.toInt(), 0xFF2E5C40.toInt(),
        0xFF060C0C.toInt(), 0xFF13211F.toInt(), true, false
    )
)

private val MOOD_KEYS = listOf("amoled", "sunbeam", "golden", "storm")

private val BAYER4 = arrayOf(
    floatArrayOf(0f / 16f, 8f / 16f, 2f / 16f, 10f / 16f),
    floatArrayOf(12f / 16f, 4f / 16f, 14f / 16f, 6f / 16f),
    floatArrayOf(3f / 16f, 11f / 16f, 1f / 16f, 9f / 16f),
    floatArrayOf(15f / 16f, 7f / 16f, 13f / 16f, 5f / 16f)
)

private fun hash(n: Double): Double {
    val s = sin(n * 127.1 + 311.7) * 43758.5453123
    return s - floor(s)
}

private fun clamp(v: Float, a: Float, b: Float) = max(a, min(b, v))
private fun lerp(a: Float, b: Float, k: Float) = a + (b - a) * k

// Core native pixel-art renderer (153x340 × 8 = exact 1224x2720 for Infinix Hot 60 Pro!)
class SunbeamRenderer(private val context: Context) {
    private val pw = 153
    private val ph = 340
    private val horizonY = 228f

    private val buf = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
    private val bCanvas = Canvas(buf)
    private val dBuf = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
    private val dCanvas = Canvas(dBuf)

    private val paint = Paint().apply { isAntiAlias = false; isFilterBitmap = false; isDither = false }
    private val smoothPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val screenMode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
    private val dstRect = Rect()
    private val path = Path()
    private val rng = Random(42)

    private data class Puff(val x: Float, val y: Float, val r: Float, val ph: Float)
    private data class Patch(val x: Float, val y: Float, val w: Float, val h: Float, val dark: Boolean)
    private data class Mote(var u: Float, var v: Float, val spd: Float, val ph: Float, val sz: Float)
    private data class Drop(var x: Float, var y: Float, val spd: Float, val len: Float)

    private val cloudPuffs = Array(16) { i ->
        Puff(
            x = (i / 15f) * 168f - 10f,
            y = when {
                i < 4 -> 156f + hash(i.toDouble()).toFloat() * 18f
                i < 10 -> 192f + hash(i * 2.0).toFloat() * 16f
                else -> 210f + hash(i * 3.0).toFloat() * 12f
            },
            r = 13f + hash(i * 5.7).toFloat() * 13f,
            ph = i * 0.9f
        )
    }
    private val highClouds = arrayOf(
        Puff(10f, 74f, 19f, 0f), Puff(28f, 102f, 22f, 0f), Puff(8f, 132f, 24f, 0f),
        Puff(34f, 146f, 19f, 0f), Puff(54f, 168f, 18f, 0f), Puff(22f, 174f, 20f, 0f)
    )
    private val fgPatches = Array(24) { i ->
        Patch(
            x = hash(i * 7.3).toFloat() * pw,
            y = 256f + hash(i * 4.1).toFloat() * 76f,
            w = 16f + hash(i * 3.9).toFloat() * 32f,
            h = 4f + hash(i * 2.1).toFloat() * 8f,
            dark = hash(i * 9.2) > 0.42
        )
    }
    private val motes = Array(38) {
        Mote(rng.nextFloat(), rng.nextFloat(), 0.025f + rng.nextFloat() * 0.045f, rng.nextFloat() * 6.28f, if (rng.nextFloat() > 0.65f) 1.5f else 1f)
    }
    private val rain = Array(85) {
        Drop(rng.nextFloat() * (pw + 60), rng.nextFloat() * ph, 175f + rng.nextFloat() * 95f, 8f + rng.nextFloat() * 10f)
    }

    private var sheepX = 74f
    private var sheepDir = 1f
    private var sheepTimer = 2.2f
    private var sheepGraze = false
    private var spotX = 56f
    private var targetSpotX = 56f
    private var t = 0f

    var moodKey = "amoled"
    var smoothBeam = true
    var autoDrift = true

    fun loadPrefs() {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        moodKey = prefs.getString(KEY_MOOD, "amoled") ?: "amoled"
        smoothBeam = prefs.getBoolean(KEY_SMOOTH, true)
        autoDrift = prefs.getBoolean(KEY_DRIFT, true)
    }

    fun setTouchX(fraction: Float) {
        targetSpotX = clamp(fraction, 0.08f, 0.92f) * pw
        autoDrift = false
    }

    fun update(dt: Float) {
        t += dt
        if (autoDrift) targetSpotX = 56f + sin(t * 0.26f) * 28f
        spotX = lerp(spotX, targetSpotX, min(1f, dt * 3.5f))

        sheepTimer -= dt
        if (sheepTimer <= 0f) {
            sheepGraze = !sheepGraze
            if (!sheepGraze && rng.nextFloat() > 0.45f) sheepDir *= -1f
            sheepTimer = 1.6f + rng.nextFloat() * 2.4f
        }
        if (!sheepGraze) {
            sheepX += sheepDir * 3.0f * dt
            if (sheepX < 68f) { sheepX = 68f; sheepDir = 1f }
            if (sheepX > 96f) { sheepX = 96f; sheepDir = -1f }
        }

        for (m in motes) {
            m.v += m.spd * dt
            if (m.v > 1f) { m.v = 0f; m.u = rng.nextFloat() }
        }
        if (MOODS[moodKey]?.hasRain == true) {
            for (r in rain) {
                r.x -= r.spd * 0.32f * dt
                r.y += r.spd * dt
                if (r.y > ph + 10f) { r.y = -12f; r.x = rng.nextFloat() * (pw + 60) }
            }
        }
    }

    fun draw(canvas: Canvas, viewW: Int, viewH: Int) {
        val m = MOODS[moodKey] ?: MOODS["amoled"]!!
        val beamTopX = 166f
        val sway = sin(t * 1.9f) * 0.7f

        // 1) Deep midnight sky
        paint.shader = LinearGradient(
            0f, 0f, 0f, horizonY,
            intArrayOf(m.skyTop, m.skyMid, m.skyBot),
            floatArrayOf(0f, 0.46f, 1f), Shader.TileMode.CLAMP
        )
        paint.style = Paint.Style.FILL
        bCanvas.drawRect(0f, 0f, pw.toFloat(), horizonY + 4f, paint)
        paint.shader = null

        // Subtle zenith stars
        for (i in 0 until 12) {
            val sx = floor(hash(i * 11.3 + 2.1) * pw).toFloat()
            val sy = floor(14.0 + hash(i * 7.7 + 4.3) * 86.0).toFloat()
            val a = ((0.14f + 0.28f * abs(sin(t * 0.8f + i * 2.1f))) * 255f).toInt()
            paint.color = Color.argb(a, 255, 248, 230)
            bCanvas.drawRect(sx, sy, sx + 1f, sy + 1f, paint)
        }

        // 2) Storm clouds on left edge
        val cShift = sin(t * 0.14f) * 2.4f
        for (c in highClouds) {
            paint.color = m.cloudRim
            bCanvas.drawCircle(c.x + cShift, c.y, c.r + 1f, paint)
            paint.color = m.cloudFill
            bCanvas.drawCircle(c.x + cShift, c.y, c.r, paint)
        }
        for (c in cloudPuffs) {
            val cy = c.y + sin(t * 0.25f + c.ph) * 0.7f
            paint.color = m.cloudRim
            bCanvas.drawCircle(c.x - cShift * 0.4f, cy, c.r + 0.9f, paint)
            paint.color = m.cloudFill
            bCanvas.drawCircle(c.x - cShift * 0.4f, cy, c.r, paint)
        }

        // 3) Far rolling hills & solitary cross
        path.reset()
        path.moveTo(0f, 178f)
        path.quadTo(38f, 200f, 92f, horizonY)
        path.lineTo(0f, horizonY)
        path.close()
        paint.color = m.grassDark
        bCanvas.drawPath(path, paint)

        path.reset()
        path.moveTo(0f, 178f)
        path.quadTo(38f, 200f, 88f, horizonY - 1f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f
        paint.color = 0xFF365C2E.toInt()
        bCanvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL

        path.reset()
        path.moveTo(100f, horizonY)
        path.quadTo(126f, 212f, 153f, 222f)
        path.lineTo(153f, horizonY + 2f)
        path.close()
        paint.color = m.grassDark
        bCanvas.drawPath(path, paint)

        val crossLit = clamp(1f - abs(spotX - 126f) / 48f, 0f, 1f)
        paint.color = if (crossLit > 0.3f) 0xFFD8CFAF.toInt() else 0xFF4A5054.toInt()
        bCanvas.drawRect(126f, 211f, 127f, 218f, paint)
        bCanvas.drawRect(124f, 213f, 129f, 214f, paint)

        // 4) Valley floor + electric-lime spotlight
        paint.shader = LinearGradient(
            0f, horizonY, 0f, ph.toFloat(),
            intArrayOf(m.grassMid, m.grassDark, m.fgDark, if (m.pureBlackBottom) Color.BLACK else m.fgDark),
            floatArrayOf(0f, 0.24f, 0.75f, 1f), Shader.TileMode.CLAMP
        )
        bCanvas.drawRect(0f, horizonY, pw.toFloat(), ph.toFloat(), paint)
        paint.shader = null

        bCanvas.save()
        bCanvas.clipRect(0f, horizonY, pw.toFloat(), horizonY + 32f)
        paint.shader = RadialGradient(
            spotX, horizonY + 5f, 72f,
            intArrayOf(m.spotInner, m.spotMid, m.spotOuter, Color.TRANSPARENT),
            floatArrayOf(0f, 0.45f, 0.84f, 1f), Shader.TileMode.CLAMP
        )
        bCanvas.drawOval(spotX - 68f, horizonY - 5f, spotX + 84f, horizonY + 17f, paint)
        paint.shader = null
        paint.color = Color.argb(115, 244, 255, 186)
        bCanvas.drawOval(spotX - 34f, horizonY + 1f, spotX + 34f, horizonY + 9f, paint)
        bCanvas.restore()

        for (p in fgPatches) {
            paint.color = if (p.dark) m.fgDark else m.fgMid
            bCanvas.drawOval(p.x - p.w, p.y - p.h, p.x + p.w, p.y + p.h, paint)
        }

        // 5) Tiny Hero Homestead
        val lit = clamp(1f - abs(spotX - 48f) / 68f, 0f, 1f)
        if (lit > 0.18f) {
            paint.color = Color.argb((0.58f * lit * 255).toInt(), 18, 42, 16)
            bCanvas.drawRect(19f, horizonY + 4f, 35f, horizonY + 6f, paint)
            bCanvas.drawRect(30f, horizonY + 5f, 49f, horizonY + 7f, paint)
            bCanvas.drawRect(round(sheepX) - 4f, horizonY + 4f, round(sheepX) + 1f, horizonY + 5f, paint)
        }

        drawCypress(25f, 18, 2.8f, sway, lit)
        drawCypress(31f, 21, 3.1f, sway, lit)

        // Cottage
        val hx = 39f
        val hy = horizonY - 3f
        paint.color = if (lit > 0.35f) 0xFFB4BEC2.toInt() else 0xFF4A5459.toInt()
        bCanvas.drawRect(hx, hy, hx + 4f, hy + 7f, paint)
        paint.color = if (lit > 0.35f) 0xFFF0F5F5.toInt() else 0xFF6C757A.toInt()
        bCanvas.drawRect(hx + 4f, hy, hx + 12f, hy + 7f, paint)
        paint.color = 0xFF20282B.toInt()
        bCanvas.drawRect(hx + 1f, hy + 3f, hx + 3f, hy + 7f, paint)
        bCanvas.drawRect(hx + 8f, hy + 2f, hx + 10f, hy + 4f, paint)
        paint.color = if (lit > 0.35f) 0xFFD1432B.toInt() else 0xFF592824.toInt()
        bCanvas.drawRect(hx - 1f, hy - 1f, hx + 13f, hy + 1f, paint)
        bCanvas.drawRect(hx + 1f, hy - 3f, hx + 12f, hy - 1f, paint)
        paint.color = when {
            lit > 0.6f -> 0xFFFF8E57.toInt()
            lit > 0.3f -> 0xFFE85B35.toInt()
            else -> 0xFF73342C.toInt()
        }
        bCanvas.drawRect(hx + 3f, hy - 3f, hx + 11f, hy - 2f, paint)
        bCanvas.drawRect(hx + 5f, hy - 1f, hx + 12f, hy, paint)

        // Chimney smoke
        paint.color = 0xFF3B3735.toInt()
        bCanvas.drawRect(hx + 2f, hy - 5f, hx + 4f, hy - 3f, paint)
        for (i in 0 until 4) {
            val life = (t * 0.3f + i * 0.25f) % 1f
            val sx = round(hx + 3f - life * 8f + sin(t * 2f + i) * 1.2f)
            val sy = round(hy - 6f - life * 16f)
            val a = ((1f - life) * if (lit > 0.4f) 140f else 82f).toInt()
            paint.color = if (lit > 0.4f) Color.argb(a, 248, 240, 224) else Color.argb(a, 140, 148, 160)
            bCanvas.drawRect(sx, sy, sx + 2f, sy + 2f, paint)
        }

        // Table & sheep
        paint.color = if (lit > 0.35f) 0xFF48593C.toInt() else 0xFF1E281D.toInt()
        bCanvas.drawRect(58f, horizonY + 1f, 59f, horizonY + 4f, paint)
        bCanvas.drawRect(65f, horizonY + 1f, 66f, horizonY + 4f, paint)
        paint.color = if (lit > 0.35f) 0xFFEDF2EC.toInt() else 0xFF5E6664.toInt()
        bCanvas.drawRect(59f, horizonY + 1f, 64f, horizonY + 3f, paint)

        val sx = round(sheepX)
        val sy = horizonY + 2f + if (sheepGraze) 1f else 0f
        paint.color = if (lit > 0.35f) 0xFFF5F8F2.toInt() else 0xFF78807C.toInt()
        bCanvas.drawRect(sx, sy, sx + 4f, sy + 2f, paint)
        paint.color = 0xFF242B24.toInt()
        val hxOff = if (sheepDir > 0f) 4f else -1f
        bCanvas.drawRect(sx + hxOff, sy + if (sheepGraze) 1f else 0f, sx + hxOff + 1f, sy + if (sheepGraze) 2f else 1f, paint)
        bCanvas.drawRect(sx, sy + 2f, sx + 1f, sy + 3f, paint)
        bCanvas.drawRect(sx + 3f, sy + 2f, sx + 4f, sy + 3f, paint)

        if (lit > 0.25f) {
            paint.shader = RadialGradient(
                38f, horizonY - 6f, 26f,
                intArrayOf(Color.argb((60 * lit).toInt(), 232, 255, 175), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            bCanvas.drawRect(8f, horizonY - 36f, 66f, horizonY + 16f, paint)
            paint.shader = null
        }

        // Blit crisp pixel landscape scaled to fill view (cover-fit for any screen)
        val scale = max(viewW.toFloat() / pw, viewH.toFloat() / ph)
        val drawW = (pw * scale).toInt()
        val drawH = (ph * scale).toInt()
        val offX = (viewW - drawW) / 2
        val offY = (viewH - drawH) / 2
        dstRect.set(offX, offY, offX + drawW, offY + drawH)
        canvas.drawBitmap(buf, null, dstRect, paint)

        // 6) Diagonal Volumetric God-Ray
        val breathe = 0.92f + sin(t * 0.65f) * 0.08f
        if (smoothBeam) {
            smoothPaint.xfermode = screenMode
            smoothPaint.shader = LinearGradient(
                offX + beamTopX * scale, offY + 36f * scale,
                offX + spotX * scale, offY + (horizonY + 8f) * scale,
                intArrayOf(
                    Color.argb((198 * breathe).toInt(), m.beamR, m.beamG, m.beamB),
                    Color.argb((92 * breathe).toInt(), m.midR, m.midG, m.midB),
                    Color.argb((38 * breathe).toInt(), m.midR, m.midG, m.midB),
                    Color.argb((14 * breathe).toInt(), m.beamR, m.beamG, m.beamB)
                ),
                floatArrayOf(0f, 0.32f, 0.75f, 1f), Shader.TileMode.CLAMP
            )
            path.reset()
            path.moveTo(offX + (beamTopX - 42f) * scale, offY + 30f * scale)
            path.lineTo(offX + (beamTopX + 20f) * scale, offY + 30f * scale)
            path.lineTo(offX + (spotX + 74f) * scale, offY + (horizonY + 12f) * scale)
            path.lineTo(offX + (spotX - 54f) * scale, offY + (horizonY + 6f) * scale)
            path.close()
            canvas.drawPath(path, smoothPaint)

            smoothPaint.shader = LinearGradient(
                offX + beamTopX * scale, offY + 36f * scale,
                offX + (spotX + 6f) * scale, offY + (horizonY + 4f) * scale,
                intArrayOf(
                    Color.argb((154 * breathe).toInt(), 255, 250, 236),
                    Color.argb((42 * breathe).toInt(), m.beamR, m.beamG, m.beamB),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
            path.reset()
            path.moveTo(offX + (beamTopX - 20f) * scale, offY + 36f * scale)
            path.lineTo(offX + (beamTopX + 2f) * scale, offY + 36f * scale)
            path.lineTo(offX + (spotX + 28f) * scale, offY + (horizonY + 8f) * scale)
            path.lineTo(offX + (spotX - 28f) * scale, offY + (horizonY + 4f) * scale)
            path.close()
            canvas.drawPath(path, smoothPaint)
            smoothPaint.shader = null
            smoothPaint.xfermode = null
        } else {
            dBuf.eraseColor(Color.TRANSPARENT)
            var y = 32
            while (y < (horizonY + 8).toInt()) {
                val v = (y - 32f) / (horizonY - 24f)
                val cx = lerp(beamTopX - 12f, spotX, v)
                val hw = lerp(26f, 62f, v)
                var x = max(0, floor(cx - hw).toInt())
                val xEnd = min(pw, ceil(cx + hw).toInt())
                while (x < xEnd) {
                    val edge = 1f - abs(x - cx) / hw
                    val lum = edge * (1f - v * 0.62f) * 0.64f * breathe
                    if (lum > BAYER4[(y shr 1) and 3][(x shr 1) and 3]) {
                        paint.color = if (lum > 0.35f)
                            Color.argb(88, m.beamR, m.beamG, m.beamB)
                        else Color.argb(56, m.midR, m.midG, m.midB)
                        dCanvas.drawRect(x.toFloat(), y.toFloat(), x + 2f, y + 2f, paint)
                    }
                    x += 2
                }
                y += 2
            }
            paint.xfermode = screenMode
            canvas.drawBitmap(dBuf, null, dstRect, paint)
            paint.xfermode = null
        }

        // 7) Sunlit drifting dust motes
        for (mt in motes) {
            val mx = lerp(beamTopX - 18f + (mt.u - 0.5f) * 44f, spotX + (mt.u - 0.5f) * 96f, mt.v) + sin(t + mt.ph) * 2.5f
            val my = lerp(38f, horizonY + 2f, mt.v)
            val a = ((0.22f + 0.52f * abs(sin(t * 1.6f + mt.ph))) * 0.65f * 255f).toInt()
            smoothPaint.color = Color.argb(a, m.beamR, m.beamG, m.beamB)
            val sx = offX + mx * scale
            val sy = offY + my * scale
            canvas.drawRect(sx, sy, sx + mt.sz * scale, sy + mt.sz * scale, smoothPaint)
        }

        // 8) Storm rain streaks
        if (m.hasRain) {
            smoothPaint.style = Paint.Style.STROKE
            smoothPaint.strokeWidth = max(1.2f, scale * 0.32f)
            smoothPaint.color = Color.argb(72, 204, 224, 248)
            for (r in rain) {
                val rx = offX + r.x * scale
                val ry = offY + r.y * scale
                canvas.d
