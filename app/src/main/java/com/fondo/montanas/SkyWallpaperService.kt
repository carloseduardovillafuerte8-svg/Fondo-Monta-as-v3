package com.fondo.montanas

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.view.SurfaceHolder
import java.time.LocalTime
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

// ---------------------------------------------------------------------------
//  Paleta del cielo según la hora (0-24): hora, color arriba, color en el horizonte
// ---------------------------------------------------------------------------
private fun rgb(v: Int): Int = v or -0x1000000

private val KEY_HOURS = floatArrayOf(0f, 4.5f, 5.5f, 6.25f, 7.5f, 10f, 13f, 16f, 17.5f, 18.25f, 19f, 19.75f, 21f, 24f)
private val KEY_TOP = intArrayOf(
    rgb(0x040816), rgb(0x0A1235), rgb(0x2B2F7A), rgb(0x5B5AA8), rgb(0x5E94DC), rgb(0x3C84DC), rgb(0x2B78D6),
    rgb(0x3F88DA), rgb(0x5A78C8), rgb(0x4C3F8E), rgb(0x2A2A6A), rgb(0x121A4A), rgb(0x070D26), rgb(0x040816)
)
private val KEY_BOT = intArrayOf(
    rgb(0x0E1A38), rgb(0x26305F), rgb(0xFF8A5C), rgb(0xFFC08A), rgb(0xF9D9B0), rgb(0xA9D4F5), rgb(0x9ED0F7),
    rgb(0xBFDDF2), rgb(0xF7C089), rgb(0xFF6F5A), rgb(0xB8527A), rgb(0x5A3A78), rgb(0x1B2550), rgb(0x0E1A38)
)

// Cuánta luz de día hay (0 = noche cerrada, 1 = pleno día)
private val L_H = floatArrayOf(0f, 4.5f, 6.25f, 8f, 16f, 17.5f, 18.25f, 19.75f, 21f, 24f)
private val L_V = floatArrayOf(0f, 0f, 0.35f, 1f, 1f, 0.8f, 0.45f, 0.1f, 0f, 0f)

private fun smooth(t: Float): Float {
    val k = t.coerceIn(0f, 1f)
    return k * k * (3f - 2f * k)
}

private fun lerpColor(a: Int, b: Int, t: Float): Int {
    val k = t.coerceIn(0f, 1f)
    return Color.argb(
        (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * k).toInt(),
        (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt()
    )
}

private fun withAlpha(c: Int, a: Int): Int = (c and 0x00FFFFFF) or (a.coerceIn(0, 255) shl 24)

private fun skyColors(hour: Float, out: IntArray) {
    var i = 0
    while (i < KEY_HOURS.size - 2 && hour >= KEY_HOURS[i + 1]) i++
    val t = ((hour - KEY_HOURS[i]) / (KEY_HOURS[i + 1] - KEY_HOURS[i])).coerceIn(0f, 1f)
    val s = smooth(t)
    out[0] = lerpColor(KEY_TOP[i], KEY_TOP[i + 1], s)
    out[1] = lerpColor(KEY_BOT[i], KEY_BOT[i + 1], s)
}

private fun lightAt(hour: Float): Float {
    var i = 0
    while (i < L_H.size - 2 && hour >= L_H[i + 1]) i++
    val t = ((hour - L_H[i]) / (L_H[i + 1] - L_H[i])).coerceIn(0f, 1f)
    return L_V[i] + (L_V[i + 1] - L_V[i]) * smooth(t)
}

/** 1 = noche cerrada (estrellas visibles), 0 = de día. */
private fun nightFactor(h: Float): Float = when {
    h < 4.5f -> 1f
    h < 6.5f -> 1f - (h - 4.5f) / 2f
    h < 19f -> 0f
    h < 21f -> (h - 19f) / 2f
    else -> 1f
}

/** Relieve por desplazamiento del punto medio, normalizado entre 0 y 1. */
private fun terrain(n: Int, rough: Float, seed: Int): FloatArray {
    val a = FloatArray(n)
    val r = Random(seed)
    a[0] = r.nextFloat()
    a[n - 1] = r.nextFloat()
    var step = n - 1
    var scale = 1f
    while (step > 1) {
        val half = step / 2
        var i = half
        while (i < n - 1) {
            a[i] = (a[i - half] + a[i + half]) / 2f + (r.nextFloat() - 0.5f) * scale
            i += step
        }
        scale *= rough
        step = half
    }
    var mn = a[0]
    var mx = a[0]
    for (v in a) {
        if (v < mn) mn = v
        if (v > mx) mx = v
    }
    val d = max(mx - mn, 1e-4f)
    for (i in a.indices) a[i] = (a[i] - mn) / d
    return a
}

private class Layer(
    val path: Path,
    val snow: Path?,
    val topY: Float,
    val haze: Float,
    val dayColor: Int,
    val nightColor: Int,
    val shiftK: Float
)

private class Cloud(val x: Float, val y: Float, val s: Float, val speed: Float, val path: Path)

class SkyWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = SkyEngine()

    private inner class SkyEngine : Engine() {

        private val handler = Handler(Looper.getMainLooper())
        private val drawRunnable = Runnable { drawFrame() }
        private var visible = false

        private var w = 0f
        private var h = 0f
        private var waterY = 0f
        private var axis = 0f
        private val density = this@SkyWallpaperService.resources.displayMetrics.density
        private val startReal = SystemClock.elapsedRealtime()

        private var offsetX = 0.5f
        private var targetOffsetX = 0.5f

        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val tmp = IntArray(2)
        private val birdPath = Path()

        private var layers: List<Layer> = emptyList()
        private var clouds: List<Cloud> = emptyList()
        private var treesPath = Path()
        private var treesMirror = Path()
        private var bankPath = Path()

        private var starX = FloatArray(0)
        private var starY = FloatArray(0)
        private var starS = FloatArray(0)
        private var starP = FloatArray(0)
        private var starB = FloatArray(0)
        private var bandPts = FloatArray(0)
        private var ffX = FloatArray(0)
        private var ffY = FloatArray(0)
        private var ffP = FloatArray(0)

        // Sol o luna actual (para el reflejo en el lago)
        private var bodyX = 0f
        private var bodyY = 0f
        private var bodyR = 0f
        private var bodyElev = 0f
        private var bodyColor = Color.WHITE
        private var bodyMul = 1f
        private var bodyVisible = false

        override fun onCreate(holder: SurfaceHolder) {
            super.onCreate(holder)
            setTouchEventsEnabled(false)
        }

        override fun onDestroy() {
            super.onDestroy()
            handler.removeCallbacks(drawRunnable)
        }

        override fun onVisibilityChanged(isVisible: Boolean) {
            visible = isVisible
            handler.removeCallbacks(drawRunnable)
            if (isVisible) drawFrame()
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            w = width.toFloat()
            h = height.toFloat()
            waterY = h * 0.64f
            axis = waterY + 0.05f * h
            buildScene()
            if (visible) {
                handler.removeCallbacks(drawRunnable)
                drawFrame()
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            visible = false
            handler.removeCallbacks(drawRunnable)
        }

        override fun onOffsetsChanged(
            xOffset: Float, yOffset: Float, xOffsetStep: Float,
            yOffsetStep: Float, xPixelOffset: Int, yPixelOffset: Int
        ) {
            targetOffsetX = xOffset
        }

        // ------------------------------------------------------------------
        //  Construcción de la escena (una sola vez por cambio de tamaño)
        // ------------------------------------------------------------------
        private fun buildMountain(t: FloatArray, base: Float, amp: Float): Path {
            val path = Path()
            val x0 = -0.12f * w
            val x1 = 1.12f * w
            path.moveTo(x0, waterY)
            for (i in t.indices) {
                val x = x0 + (x1 - x0) * i / (t.size - 1)
                path.lineTo(x, waterY - base - t[i].pow(1.25f) * amp)
            }
            path.lineTo(x1, waterY)
            path.close()
            return path
        }

        private fun buildSnow(mountain: Path, base: Float, amp: Float, frac: Float, seed: Int): Path {
            val r = Random(seed)
            val y0 = waterY - base - frac * amp
            val snow = Path()
            val x0 = -0.12f * w
            val x1 = 1.12f * w
            snow.moveTo(x0, -10f)
            var x = x0
            var k = 0
            while (x <= x1) {
                val y = y0 + (r.nextFloat() - 0.5f) * 0.045f * h + (if (k % 2 == 1) 0.012f * h else -0.012f * h)
                snow.lineTo(x, y)
                x += 0.022f * w
                k++
            }
            snow.lineTo(x1, -10f)
            snow.close()
            snow.op(mountain, Path.Op.INTERSECT) // solo la parte de nieve que cae sobre la montaña
            return snow
        }

        private fun addTree(path: Path, x: Float, ht: Float, mirror: Boolean) {
            fun yy(y: Float): Float = if (mirror) 2f * axis - y else y
            for (k in 0..2) {
                val apex = axis - ht * (1f - 0.26f * k)
                val base = axis - ht * (0.60f - 0.26f * k)
                val hw = ht * (0.16f + 0.07f * k)
                path.moveTo(x, yy(apex))
                path.lineTo(x + hw, yy(base))
                path.lineTo(x - hw, yy(base))
                path.close()
            }
            val tw = ht * 0.03f
            path.moveTo(x - tw, yy(axis - ht * 0.1f))
            path.lineTo(x + tw, yy(axis - ht * 0.1f))
            path.lineTo(x + tw, yy(axis))
            path.lineTo(x - tw, yy(axis))
            path.close()
        }

        private fun buildScene() {
            // Montañas: lejana (con nieve), media (con nieve) y cercana
            val fBase = 0.07f * h; val fAmp = 0.21f * h
            val mBase = 0.025f * h; val mAmp = 0.15f * h
            val nBase = 0f; val nAmp = 0.085f * h
            val farP = buildMountain(terrain(129, 0.55f, 11), fBase, fAmp)
            val midP = buildMountain(terrain(129, 0.58f, 23), mBase, mAmp)
            val nearP = buildMountain(terrain(129, 0.62f, 37), nBase, nAmp)
            layers = listOf(
                Layer(farP, buildSnow(farP, fBase, fAmp, 0.60f, 100), waterY - fBase - fAmp, 0.42f, rgb(0x7C9BBE), rgb(0x1B2650), 0.03f),
                Layer(midP, buildSnow(midP, mBase, mAmp, 0.70f, 101), waterY - mBase - mAmp, 0.24f, rgb(0x56768F), rgb(0x131C3F), 0.06f),
                Layer(nearP, null, waterY - nBase - nAmp, 0.10f, rgb(0x35506A), rgb(0x0B1129), 0.10f)
            )

            // Nubes cúmulo de base plana (un solo trazo por nube, sin zonas más claras al solaparse)
            val r = Random(5)
            clouds = List(7) {
                val n = 4 + r.nextInt(3)
                val acc = Path()
                for (k in 0 until n) {
                    val off = k - n / 2f
                    val dx = off * 30f * density + r.nextFloat() * 8f * density
                    val dy = -(n / 2f - abs(off)) * 6f * density
                    val rr = (20f + r.nextFloat() * 16f) * density
                    val cp = Path()
                    cp.addCircle(dx, dy - rr * 0.72f, rr, Path.Direction.CW)
                    acc.op(cp, Path.Op.UNION)
                }
                val cut = Path()
                cut.addRect(-4000f, 0f, 4000f, 4000f, Path.Direction.CW)
                acc.op(cut, Path.Op.DIFFERENCE)
                Cloud(
                    r.nextFloat(),
                    (0.07f + r.nextFloat() * 0.28f) * h,
                    0.7f + r.nextFloat() * 0.9f,
                    (5f + r.nextFloat() * 9f) * density,
                    acc
                )
            }

            // Pinos en dos islas del primer plano
            val rt = Random(77)
            val trees = ArrayList<FloatArray>()
            val groups = arrayOf(floatArrayOf(-0.04f, 0.28f, 18f), floatArrayOf(0.70f, 1.04f, 16f))
            for (g in groups) {
                for (i in 0 until g[2].toInt()) {
                    val x = (g[0] + (g[1] - g[0]) * rt.nextFloat()) * w
                    val ht = (0.05f + 0.07f * rt.nextFloat()) * h
                    trees.add(floatArrayOf(x, ht))
                }
            }
            trees.sortBy { it[1] }
            treesPath = Path()
            treesMirror = Path()
            for (tr in trees) {
                addTree(treesPath, tr[0], tr[1], false)
                addTree(treesMirror, tr[0], tr[1], true)
            }
            bankPath = Path()
            bankPath.addOval(
                RectF(0.04f * w - 0.40f * w, axis + 0.012f * h - 0.040f * h, 0.04f * w + 0.40f * w, axis + 0.012f * h + 0.040f * h),
                Path.Direction.CW
            )
            bankPath.addOval(
                RectF(0.97f * w - 0.38f * w, axis + 0.012f * h - 0.040f * h, 0.97f * w + 0.38f * w, axis + 0.012f * h + 0.040f * h),
                Path.Direction.CW
            )

            // Estrellas
            val count = 130
            starX = FloatArray(count); starY = FloatArray(count); starS = FloatArray(count)
            starP = FloatArray(count); starB = FloatArray(count)
            val rs = Random(99)
            for (i in 0 until count) {
                starX[i] = rs.nextFloat()
                starY[i] = rs.nextFloat() * 0.55f
                starS[i] = (0.6f + rs.nextFloat() * 1.4f) * density * 0.55f
                starP[i] = rs.nextFloat() * 6.28f
                starB[i] = 0.4f + rs.nextFloat() * 0.6f
            }

            // Vía láctea: nube de estrellitas a lo largo de una diagonal
            val rb = Random(3)
            bandPts = FloatArray(380 * 2)
            for (i in 0 until 380) {
                val u = rb.nextFloat()
                val x = -0.1f * w + 1.2f * w * u
                val yc = 0.40f * h - 0.30f * h * u
                val g = (rb.nextFloat() + rb.nextFloat() + rb.nextFloat()) - 1.5f
                bandPts[i * 2] = x
                bandPts[i * 2 + 1] = yc + g * 0.07f * h
            }

            // Luciérnagas junto a las islas
            val rf = Random(8)
            val nf = 14
            ffX = FloatArray(nf); ffY = FloatArray(nf); ffP = FloatArray(nf)
            for (i in 0 until nf) {
                ffX[i] = if (rf.nextFloat() < 0.5f) 0.05f + 0.25f * rf.nextFloat() else 0.70f + 0.25f * rf.nextFloat()
                ffY[i] = axis - (0.01f + 0.09f * rf.nextFloat()) * h
                ffP[i] = rf.nextFloat() * 6.28f
            }
        }

        // ------------------------------------------------------------------
        //  Bucle de dibujo (~30 fps solo cuando el fondo está visible)
        // ------------------------------------------------------------------
        private fun drawFrame() {
            if (!visible || w <= 0f) return
            val holder = surfaceHolder
            var canvas: Canvas? = null
            try {
                canvas = try {
                    holder.lockHardwareCanvas()
                } catch (e: Exception) {
                    holder.lockCanvas()
                }
                if (canvas != null) render(canvas)
            } catch (e: Exception) {
                // se ignora: se reintenta en el siguiente cuadro
            } finally {
                if (canvas != null) {
                    try {
                        holder.unlockCanvasAndPost(canvas)
                    } catch (e: Exception) {
                    }
                }
            }
            if (visible) handler.postDelayed(drawRunnable, 33L)
        }

        /** Hora actual (0-24). En la vista previa del selector, un día completo pasa en ~48 s. */
        private fun currentHour(): Float {
            val now = LocalTime.now()
            val real = now.hour + now.minute / 60f + now.second / 3600f
            if (!isPreview) return real
            val e = (SystemClock.elapsedRealtime() - startReal) / 1000f
            return (real + e * 0.5f) % 24f
        }

        private fun render(c: Canvas) {
            val hour = currentHour()
            val t = (SystemClock.elapsedRealtime() - startReal) / 1000f
            offsetX += (targetOffsetX - offsetX) * 0.12f

            skyColors(hour, tmp)
            val top = tmp[0]
            val bot = tmp[1]
            val night = nightFactor(hour)
            val light = lightAt(hour)

            // --- Cielo ---
            p.shader = LinearGradient(0f, 0f, 0f, waterY, top, bot, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w, waterY + 2f, p)
            p.shader = null

            if (night > 0.01f) drawNightSky(c, t, night)

            // --- Sol y luna ---
            drawBodies(c, hour)

            // --- Nubes ---
            val cloudBase = lerpColor(rgb(0x2B3558), Color.WHITE, light)
            val cloudMain = lerpColor(cloudBase, bot, 0.30f)
            val cloudShade = lerpColor(cloudMain, top, 0.45f)
            val ca = (140f + 60f * light).toInt()
            val span = w + 600f * density
            for (cl in clouds) {
                val cx = ((cl.x * span + t * cl.speed) % span) - 300f * density
                c.save()
                c.translate(cx, cl.y)
                c.scale(cl.s, cl.s)
                c.translate(0f, 4f * density / cl.s)
                p.color = withAlpha(cloudShade, (ca * 0.9f).toInt())
                c.drawPath(cl.path, p)
                c.translate(0f, -4f * density / cl.s)
                p.color = withAlpha(cloudMain, ca)
                c.drawPath(cl.path, p)
                c.restore()
            }

            // --- Pájaros (solo de día) ---
            if (light > 0.6f) drawBirds(c, t, lerpColor(rgb(0x33405A), bot, 0.3f))

            // --- Montañas con nieve, perspectiva atmosférica y bruma ---
            val snowColor = lerpColor(
                lerpColor(rgb(0x8FA0C8), rgb(0xF6F9FF), light), bot, 0.45f * (1f - light) + 0.12f
            )
            for ((i, L) in layers.withIndex()) {
                val col = lerpColor(lerpColor(L.nightColor, L.dayColor, light), bot, L.haze)
                c.save()
                c.translate((0.5f - offsetX) * w * L.shiftK, 0f)
                p.shader = LinearGradient(
                    0f, L.topY, 0f, waterY, col, lerpColor(col, bot, 0.35f), Shader.TileMode.CLAMP
                )
                c.drawPath(L.path, p)
                p.shader = null
                if (L.snow != null) {
                    p.color = withAlpha(snowColor, 242)
                    c.drawPath(L.snow, p)
                }
                c.restore()

                if (i == 1) {
                    val mistC = lerpColor(bot, Color.WHITE, 0.25f * light)
                    val ma = (255f * 0.38f * (0.4f + 0.6f * light) * (0.9f + 0.1f * sin(t * 0.3f))).toInt()
                    val y0 = waterY - 0.07f * h
                    val y1 = waterY + 0.03f * h
                    p.shader = LinearGradient(
                        0f, y0, 0f, y1,
                        intArrayOf(withAlpha(mistC, 0), withAlpha(mistC, ma), withAlpha(mistC, 0)),
                        floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
                    )
                    c.drawRect(0f, y0, w, y1, p)
                    p.shader = null
                }
            }

            // --- Lago ---
            val waterTop = lerpColor(bot, top, 0.15f)
            val waterBot = lerpColor(top, Color.BLACK, 0.35f)
            p.shader = LinearGradient(0f, waterY, 0f, h, waterTop, waterBot, Shader.TileMode.CLAMP)
            c.drawRect(0f, waterY, w, h, p)
            p.shader = null

            // Reflejo de las montañas
            c.save()
            c.clipRect(0f, waterY, w, h)
            for (L in layers) {
                val col = lerpColor(lerpColor(L.nightColor, L.dayColor, light), bot, L.haze)
                c.save()
                c.translate((0.5f - offsetX) * w * L.shiftK, 2f * waterY)
                c.scale(1f, -1f)
                p.color = withAlpha(col, 140)
                c.drawPath(L.path, p)
                c.restore()
            }
            c.restore()

            // Desvanecer el reflejo con la profundidad
            val fadeH = 0.30f * h
            val endC = lerpColor(waterTop, waterBot, fadeH / (h - waterY))
            p.shader = LinearGradient(
                0f, waterY, 0f, waterY + fadeH, withAlpha(endC, 0), endC, Shader.TileMode.CLAMP
            )
            c.drawRect(0f, waterY, w, waterY + fadeH, p)
            p.shader = null

            // Reflejo de los pinos
            val treeColor = lerpColor(lerpColor(rgb(0x04070F), rgb(0x16301F), light), bot, 0.06f)
            c.save()
            c.clipRect(0f, axis, w, h)
            p.color = withAlpha(treeColor, 115)
            c.drawPath(treesMirror, p)
            c.restore()

            // Camino brillante del sol / la luna sobre el agua
            if (bodyVisible && bodyElev > 0.03f) {
                val gain = min(1f, bodyElev * 3f) * bodyMul
                for (i in 0 until 28) {
                    val f = i / 28f
                    val yy = waterY + 6f * density + i * (0.012f * h)
                    if (yy > h) break
                    val half = bodyR * (0.5f + f * 1.6f) * (0.55f + 0.45f * sin(t * 1.8f + i * 1.9f))
                    val dx = sin(t * 0.9f + i) * 6f * density
                    p.color = withAlpha(bodyColor, (200f * (1f - f) * gain).toInt())
                    rect.set(bodyX - half + dx, yy, bodyX + half + dx, yy + 2.5f * density)
                    c.drawRoundRect(rect, 2f * density, 2f * density, p)
                }
            }

            // Ondas suaves
            p.style = Paint.Style.STROKE
            p.strokeWidth = 1.2f * density
            p.color = withAlpha(lerpColor(rgb(0x6677AA), Color.WHITE, light), (22f + 28f * light).toInt())
            for (i in 0 until 36) {
                val f = (i / 36f).pow(1.8f)
                val y = waterY + 8f * density + f * (h - waterY - 8f * density)
                val len = w * (0.08f + 0.18f * f)
                val x = (((i * 0.618034f) + t * 0.01f * (1f + f)) % 1f) * (w + len) - len
                c.drawLine(x, y, x + len, y, p)
            }
            p.style = Paint.Style.FILL

            // --- Islas con pinos ---
            p.color = treeColor
            c.drawPath(bankPath, p)
            c.drawPath(treesPath, p)

            // --- Luciérnagas ---
            if (night > 0.3f) {
                val fc = rgb(0xFFE98A)
                for (i in ffX.indices) {
                    val a = (0.5f + 0.5f * sin(t * 2f + ffP[i])) * night
                    val fx = ffX[i] * w + sin(t * 0.5f + ffP[i]) * 10f * density
                    val fy = ffY[i] + cos(t * 0.7f + ffP[i]) * 8f * density
                    p.color = withAlpha(fc, (35f * a).toInt())
                    c.drawCircle(fx, fy, 13f * density, p)
                    p.color = withAlpha(fc, (70f * a).toInt())
                    c.drawCircle(fx, fy, 7f * density, p)
                    p.color = withAlpha(rgb(0xFFF6C0), (255f * a).toInt())
                    c.drawCircle(fx, fy, 1.4f * density, p)
                }
            }

            // Sombra suave abajo para que los iconos se lean mejor
            p.shader = LinearGradient(
                0f, h * 0.78f, 0f, h,
                withAlpha(Color.BLACK, 0), withAlpha(Color.BLACK, 70), Shader.TileMode.CLAMP
            )
            c.drawRect(0f, h * 0.78f, w, h, p)
            p.shader = null
        }

        // ------------------------------------------------------------------
        //  Cielo nocturno: vía láctea, estrellas y estrella fugaz
        // ------------------------------------------------------------------
        private fun drawNightSky(c: Canvas, t: Float, night: Float) {
            // Resplandor de la vía láctea
            val deg = Math.toDegrees(atan2(-0.30 * h, 1.2 * w)).toFloat()
            val cy = 0.25f * h
            val bandH = 0.09f * h
            c.save()
            c.rotate(deg, 0.5f * w, cy)
            val glowC = rgb(0x9A8CD8)
            val ma = 0.28f * night
            p.shader = LinearGradient(
                0f, cy - bandH, 0f, cy + bandH,
                intArrayOf(
                    withAlpha(glowC, 0), withAlpha(glowC, (255f * ma * 0.55f).toInt()),
                    withAlpha(glowC, (255f * ma).toInt()),
                    withAlpha(glowC, (255f * ma * 0.55f).toInt()), withAlpha(glowC, 0)
                ),
                floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f), Shader.TileMode.CLAMP
            )
            c.drawRect(-w, cy - bandH, 2f * w, cy + bandH, p)
            p.shader = null
            c.restore()

            // Polvo de estrellas dentro de la banda
            p.color = withAlpha(Color.WHITE, (170f * night).toInt())
            p.strokeWidth = 1.1f * density
            p.strokeCap = Paint.Cap.ROUND
            c.drawPoints(bandPts, p)
            p.strokeCap = Paint.Cap.BUTT

            // Estrellas brillantes que titilan
            for (i in starX.indices) {
                val tw = 0.65f + 0.35f * sin(t * 1.6f + starP[i])
                p.color = withAlpha(Color.WHITE, (255f * night * tw * starB[i]).toInt())
                c.drawCircle(starX[i] * w, starY[i] * h, starS[i], p)
            }

            // Estrella fugaz cada ~14 s
            if (night > 0.5f) {
                val cyc = (t / 14f).toInt()
                val ph = t - cyc * 14f
                if (ph < 1f) {
                    val sx = w * (0.25f + ((cyc * 0.37f) % 1f) * 0.6f)
                    val sy = h * (0.04f + ((cyc * 0.53f) % 1f) * 0.2f)
                    val hx = sx + ph * 0.30f * w
                    val hy = sy + ph * 0.13f * w
                    val fade = sin(ph * PI.toFloat())
                    p.style = Paint.Style.STROKE
                    p.strokeCap = Paint.Cap.ROUND
                    for (k in 0 until 8) {
                        p.color = withAlpha(Color.WHITE, (255f * (1f - k / 8f) * fade * 0.9f * night).toInt())
                        p.strokeWidth = max(2.6f - k * 0.25f, 0.8f) * density * 0.7f
                        c.drawLine(
                            hx - k * 0.032f * w, hy - k * 0.014f * w,
                            hx - (k + 1) * 0.032f * w, hy - (k + 1) * 0.014f * w, p
                        )
                    }
                    p.style = Paint.Style.FILL
                    p.strokeCap = Paint.Cap.BUTT
                }
            }
        }

        private fun drawBirds(c: Canvas, t: Float, color: Int) {
            p.style = Paint.Style.STROKE
            p.strokeCap = Paint.Cap.ROUND
            p.strokeWidth = 1.7f * density
            p.color = withAlpha(color, 205)
            val xs = floatArrayOf(0.22f, 0.30f, 0.38f)
            val ys = floatArrayOf(0.20f, 0.225f, 0.19f)
            val sz = floatArrayOf(26f, 20f, 22f)
            for (i in 0..2) {
                val s = sz[i] * density * 0.5f
                val bx = ((xs[i] * w + t * 16f * density) % (w + 240f * density)) - 120f * density
                val by = ys[i] * h + sin(t * 0.8f + i) * 6f * density
                val up = 0.10f + 0.40f * abs(sin(t * 5f + i * 1.3f))
                birdPath.reset()
                birdPath.moveTo(bx - s, by + s * 0.1f)
                birdPath.lineTo(bx - s * 0.5f, by - s * up)
                birdPath.lineTo(bx, by)
                birdPath.lineTo(bx + s * 0.5f, by - s * up)
                birdPath.lineTo(bx + s, by + s * 0.1f)
                c.drawPath(birdPath, p)
            }
            p.style = Paint.Style.FILL
            p.strokeCap = Paint.Cap.BUTT
        }

        // ------------------------------------------------------------------
        //  Sol (5:30 a 18:30) y luna (18:00 a 6:00) recorriendo un arco
        // ------------------------------------------------------------------
        private fun placeBody(progress: Float, radius: Float) {
            val angle = progress.coerceIn(0f, 1f) * PI.toFloat()
            val horizon = waterY - 0.10f * h
            val ry = horizon - 0.12f * h
            bodyX = w * (0.5f - 0.42f * cos(angle))
            bodyY = horizon - sin(angle) * ry
            bodyR = radius
            bodyElev = sin(angle)
        }

        private fun glow(c: Canvas, color: Int, alpha: Int, mult: Float) {
            val rad = bodyR * mult
            p.shader = RadialGradient(
                bodyX, bodyY, rad,
                withAlpha(color, alpha), withAlpha(color, 0), Shader.TileMode.CLAMP
            )
            c.drawCircle(bodyX, bodyY, rad, p)
            p.shader = null
        }

        private fun drawBodies(c: Canvas, hour: Float) {
            bodyVisible = false

            if (hour >= 5.5f && hour <= 18.5f) {
                placeBody((hour - 5.5f) / 13f, w * 0.075f)
                val col = lerpColor(rgb(0xFF6A2E), rgb(0xFFF4CC), smooth(bodyElev * 2.2f))
                glow(c, col, 150 + ((1f - bodyElev) * 80f).toInt(), 4.5f + (1f - bodyElev) * 2.5f)
                glow(c, col, 56, 9f + (1f - bodyElev) * 5f)
                p.color = col
                c.drawCircle(bodyX, bodyY, bodyR, p)
                bodyColor = col
                bodyMul = 1f
                bodyVisible = true
            }

            val hh = if (hour < 6f) hour + 24f else hour
            if (hh >= 18f) {
                placeBody((hh - 18f) / 12f, w * 0.055f)
                val col = rgb(0xF2EFDC)
                glow(c, col, 80, 5f)
                p.color = col
                c.drawCircle(bodyX, bodyY, bodyR, p)
                p.color = withAlpha(rgb(0xBFBBA5), 70)
                c.drawCircle(bodyX - 0.30f * bodyR, bodyY - 0.20f * bodyR, 0.22f * bodyR, p)
                c.drawCircle(bodyX + 0.25f * bodyR, bodyY + 0.10f * bodyR, 0.30f * bodyR, p)
                c.drawCircle(bodyX - 0.10f * bodyR, bodyY + 0.40f * bodyR, 0.15f * bodyR, p)
                bodyColor = col
                bodyMul = 0.55f
                bodyVisible = true
            }
        }
    }
}
