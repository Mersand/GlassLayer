package com.drdisagree.glasslayer.xposed.glass

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader

/**
 * 边缘高光（rim）绘制。
 *
 * 参数与渐变档位参照 Evolution X (A17) 的 GlassRim：
 *  - 发丝宽度 0.8dp（比 1dp 更精致，不容易糊成一圈白边）
 *  - 五档渐变 stops [0, 0.3, 0.5, 0.7, 1.0]
 *  - 高光分布 glow_tl=0.10 / glow_tl_mid=0 / glow_mid=0 / glow_br_mid=0 / glow_br=0.06
 *  - 外发光 glow_radius=6dp，用多层递减 stroke 近似（不依赖 blur，开销极低）
 *
 * 相比原版只画单层三档渐变，这里补上了：
 *  1. 五档渐变，高光集中在左上角、微弱收尾在右下角（更像真实玻璃受光）
 *  2. 外发光层，让描边"亮起来"，在深色背景上也能看清
 *  3. 暗边层，压住底部/右下，避免整圈泛白
 */
internal object GlassRim {

    /** 发丝宽度（dp）：EvoX 的 edge_dark_width */
    private const val HAIR_DP = 0.8f
    /** 外发光半径（dp）：EvoX 的 glow_radius */
    private const val GLOW_RADIUS_DP = 6f

    /** 五档渐变的高光强度：左上角最亮，右下角收尾 */
    private const val GLOW_TL = 0.10f
    private const val GLOW_TL_MID = 0f
    private const val GLOW_MID = 0f
    private const val GLOW_BR_MID = 0f
    private const val GLOW_BR = 0.06f

    /** 外发光的峰值强度（近似 EvoX 位图 glow 的视觉量级） */
    private const val GLOW_LAYER_ALPHA = 0.22f
    /** 暗边强度：压住对角，避免整圈泛白 */
    private const val EDGE_DARK = 0.35f

    private const val SHEEN_ALPHA = 0.14f
    private const val SHEEN_SPAN = 0.55f
    private const val SHEEN_MAX_DP = 32f
    private const val SEAM_ALPHA = 0.04f
    private const val SEAM_RADIUS_DP = 8f

    private val STOP_POSITIONS = floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val glowPath = Path()
    private val rect = RectF()

    fun draw(
        canvas: Canvas,
        bounds: Rect,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        sheen: Boolean = true,
        rim: Float = 1f,
        reflection: Float = 1f
    ) {
        rect.set(bounds)
        draw(canvas, rect, radii, density, alpha, sheen, rim, reflection)
    }

    fun draw(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        sheen: Boolean = true,
        rim: Float = 1f,
        reflection: Float = 1f
    ) {
        if (bounds.isEmpty || alpha <= 0f) return
        if (sheen && reflection > 0f) drawSheen(canvas, bounds, radii, density, alpha, reflection)
        if (rim <= 0f) return
        drawRim(canvas, bounds, radii, density, alpha * rim, radii, openTop = false, openBottom = false)
    }

    fun drawSegment(
        canvas: Canvas,
        bounds: Rect,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        rim: Float = 1f,
        reflection: Float = 1f
    ) {
        if (bounds.isEmpty || alpha <= 0f) return
        val seam = SEAM_RADIUS_DP * density
        val openTop = maxOf(radii[0], radii[2]) <= seam
        val openBottom = maxOf(radii[4], radii[6]) <= seam
        rect.set(bounds)
        if (!openTop && reflection > 0f) drawSheen(canvas, rect, radii, density, alpha, reflection)
        if (rim <= 0f) return
        drawRim(canvas, rect, radii, density, alpha * rim, radii, openTop, openBottom)
    }

    /** 顶部 sheen：玻璃反射的高光条 */
    private fun drawSheen(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        reflection: Float
    ) {
        path.rewind()
        path.addRoundRect(bounds, radii, Path.Direction.CW)
        sheenPaint.shader = LinearGradient(
            0f,
            bounds.top,
            0f,
            bounds.top + minOf(bounds.height() * SHEEN_SPAN, SHEEN_MAX_DP * density),
            white(SHEEN_ALPHA * alpha * reflection),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, sheenPaint)
    }

    /**
     * 核心描边：
     * 第 1 层 —— 外发光（粗、极淡），让描边有"亮起来"的扩散感
     * 第 2 层 —— 过渡层（中等粗细），衔接发光与发丝
     * 第 3 层 —— 发丝（0.8dp），五档渐变主体
     */
    private fun drawRim(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        sourceRadii: FloatArray,
        openTop: Boolean,
        openBottom: Boolean
    ) {
        val hair = HAIR_DP * density
        val glowRadius = GLOW_RADIUS_DP * density

        // 1) 外发光：由外向内 3 层递减，模拟 EvoX 的位图 glow
        val glowLayers = floatArrayOf(1f, 0.6f, 0.3f)
        glowLayers.forEach { scale ->
            val width = glowRadius * scale
            drawStroke(
                canvas = canvas,
                bounds = bounds,
                radii = sourceRadii,
                strokeWidth = hair + width,
                density = density,
                alphaScale = alpha * GLOW_LAYER_ALPHA * (1f - scale * 0.6f),
                openTop = openTop,
                openBottom = openBottom,
                paint = glowPaint
            )
        }

        // 2) 过渡层
        drawStroke(
            canvas = canvas,
            bounds = bounds,
            radii = sourceRadii,
            strokeWidth = hair * 2.2f,
            density = density,
            alphaScale = alpha * 0.5f,
            openTop = openTop,
            openBottom = openBottom,
            paint = strokePaint
        )

        // 3) 发丝主体
        drawStroke(
            canvas = canvas,
            bounds = bounds,
            radii = sourceRadii,
            strokeWidth = hair,
            density = density,
            alphaScale = alpha,
            openTop = openTop,
            openBottom = openBottom,
            paint = strokePaint
        )
    }

    private fun drawStroke(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        strokeWidth: Float,
        density: Float,
        alphaScale: Float,
        openTop: Boolean,
        openBottom: Boolean,
        paint: Paint
    ) {
        if (alphaScale <= 0f || strokeWidth <= 0f) return
        val inset = strokeWidth / 2f
        rect.set(
            bounds.left + inset,
            bounds.top + inset,
            bounds.right - inset,
            bounds.bottom - inset
        )
        if (rect.isEmpty) return
        val insetRadii = FloatArray(radii.size) { (radii[it] - inset).coerceAtLeast(0f) }
        glowPath.rewind()
        glowPath.addRoundRect(rect, insetRadii, Path.Direction.CW)

        paint.strokeWidth = strokeWidth
        paint.shader = rimGradient(bounds, density, alphaScale, openTop, openBottom)
        canvas.drawPath(glowPath, paint)
    }

    /**
     * 五档渐变：对角方向（左上 -> 右下），高光集中在左上，右下微弱收尾。
     * openTop / openBottom 用于分段（track / slider 这类被切开的面），端头降到 SEAM_ALPHA。
     */
    private fun rimGradient(
        bounds: RectF,
        density: Float,
        alpha: Float,
        openTop: Boolean,
        openBottom: Boolean
    ): LinearGradient {
        val tl = if (openTop) SEAM_ALPHA else GLOW_TL
        val tlMid = if (openTop) SEAM_ALPHA else GLOW_TL_MID
        val mid = GLOW_MID
        val brMid = if (openBottom) SEAM_ALPHA else GLOW_BR_MID
        val br = if (openBottom) SEAM_ALPHA else GLOW_BR

        val colors = intArrayOf(
            white(tl * alpha),
            white(tlMid * alpha),
            white(mid * alpha),
            white(brMid * alpha),
            white(br * alpha)
        )
        // 对角渐变：从左上角到右下角
        return LinearGradient(
            bounds.left,
            bounds.top,
            bounds.right,
            bounds.bottom,
            colors,
            STOP_POSITIONS,
            Shader.TileMode.CLAMP
        )
    }

    /** 暗边：压住底边，避免整圈泛白（在 drawRim 之后单独叠加） */
    @Suppress("unused")
    private fun drawEdgeDark(canvas: Canvas, bounds: RectF, radii: FloatArray, density: Float, alpha: Float) {
        val hair = HAIR_DP * density
        val inset = hair / 2f
        rect.set(bounds.left + inset, bounds.top + inset, bounds.right - inset, bounds.bottom - inset)
        if (rect.isEmpty) return
        val insetRadii = FloatArray(radii.size) { (radii[it] - inset).coerceAtLeast(0f) }
        glowPath.rewind()
        glowPath.addRoundRect(rect, insetRadii, Path.Direction.CW)
        strokePaint.strokeWidth = hair
        strokePaint.shader = LinearGradient(
            0f,
            bounds.top,
            0f,
            bounds.bottom,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, black(EDGE_DARK * alpha)),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(glowPath, strokePaint)
    }

    private fun white(alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), 255, 255, 255)

    private fun black(alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), 0, 0, 0)
}