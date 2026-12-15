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
 * 参数参考 Evolution X (A17) 的 GlassRim / GlassRimNode：
 *  - 发丝宽度 0.8dp
 *  - 五档渐变 stops [0, 0.3, 0.5, 0.7, 1.0]
 *  - 高光分布 glow_tl=0.10 / glow_br=0.06
 *  - 外发光半径 6dp
 *
 * 关键实现约束（实机反馈修正）：
 *  1. 光晕是**内发光**：所有层都画在 bounds 内部，外沿贴边界、向内延伸。
 *     画到外部会被父容器 clip 掉（只剩内部那半），而单层等宽高 alpha 的带
 *     会呈现硬边"内环"观感。所以用多层递减 alpha 叠加来模拟 EvoX 的
 *     BlurMaskFilter(INNER) 柔化效果。
 *  2. 描边不超出元素 bounds，避免破坏相邻元素的视觉边界。
 *  3. 浅色模式下白色描边不可见，须切到深色描边。判定由 [GlassTheme] 统一维护，
 *     每 500ms 采样一次系统深色/浅色配置，切换主题后自动跟随。
 */
internal object GlassRim {

    /** 发丝宽度（dp）：EvoX 的 edge_dark_width */
    private const val HAIR_DP = 0.8f
    /** 内发光半径（dp）：EvoX 的 glow_radius */
    private const val GLOW_RADIUS_DP = 6f
    /** 内发光总强度 */
    private const val GLOW_ALPHA = 0.34f

    /**
     * 内发光的层参数：
     *  - widths 为每层 stroke 宽度相对 glowRadius 的比例（外沿都贴边界，向内延伸）
     *  - alphas 为该层强度系数
     *
     * 叠加后形成"贴边最亮、向内逐层渐隐"的柔和光晕，
     * 等价 EvoX 用 BlurMaskFilter(Blur.INNER) 做出的观感。
     * 单层等宽高 alpha 的带会呈现硬边"内环"，必须靠多层递减来柔化。
     */
    private val GLOW_LAYER_WIDTHS = floatArrayOf(0.28f, 0.52f, 0.78f, 1f)
    private val GLOW_LAYER_ALPHAS = floatArrayOf(0.62f, 0.34f, 0.20f, 0.11f)

    /** 五档渐变的高光强度：左上角最亮，右下角收尾 */
    private const val GLOW_TL = 0.55f
    private const val GLOW_TL_MID = 0.28f
    private const val GLOW_MID = 0.10f
    private const val GLOW_BR_MID = 0.04f
    private const val GLOW_BR = 0.12f

    /** 暗色描边强度（浅色模式用） */
    private const val DARK_TL = 0.42f
    private const val DARK_TL_MID = 0.20f
    private const val DARK_MID = 0.06f
    private const val DARK_BR_MID = 0.03f
    private const val DARK_BR = 0.10f

    private const val SHEEN_ALPHA = 0.10f
    private const val SHEEN_SPAN = 0.55f
    private const val SHEEN_MAX_DP = 32f
    private const val SEAM_ALPHA = 0.06f
    private const val SEAM_RADIUS_DP = 8f

    private val STOP_POSITIONS = floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val glowPath = Path()
    private val rect = RectF()

    /**
     * @param darkOnLight 背景偏亮时为 true，描边改用深色，否则用白色。
     *                   默认 null = 跟随系统深浅色主题（[GlassTheme]）。
     */
    fun draw(
        canvas: Canvas,
        bounds: Rect,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        sheen: Boolean = true,
        rim: Float = 1f,
        reflection: Float = 1f,
        darkOnLight: Boolean? = null
    ) {
        rect.set(bounds)
        draw(canvas, rect, radii, density, alpha, sheen, rim, reflection, darkOnLight)
    }

    fun draw(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        sheen: Boolean = true,
        rim: Float = 1f,
        reflection: Float = 1f,
        darkOnLight: Boolean? = null
    ) {
        if (bounds.isEmpty || alpha <= 0f) return
        val dark = darkOnLight ?: GlassTheme.darkOnLight()
        if (sheen && reflection > 0f) drawSheen(canvas, bounds, radii, density, alpha, reflection, dark)
        if (rim <= 0f) return
        drawRim(canvas, bounds, radii, density, alpha * rim, openTop = false, openBottom = false, dark)
    }

    fun drawSegment(
        canvas: Canvas,
        bounds: Rect,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        rim: Float = 1f,
        reflection: Float = 1f,
        darkOnLight: Boolean? = null
    ) {
        if (bounds.isEmpty || alpha <= 0f) return
        val seam = SEAM_RADIUS_DP * density
        val openTop = maxOf(radii[0], radii[2]) <= seam
        val openBottom = maxOf(radii[4], radii[6]) <= seam
        rect.set(bounds)
        val dark = darkOnLight ?: GlassTheme.darkOnLight()
        if (!openTop && reflection > 0f) drawSheen(canvas, rect, radii, density, alpha, reflection, dark)
        if (rim <= 0f) return
        drawRim(canvas, rect, radii, density, alpha * rim, openTop, openBottom, dark)
    }

    private fun drawSheen(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        reflection: Float,
        darkOnLight: Boolean
    ) {
        path.rewind()
        path.addRoundRect(bounds, radii, Path.Direction.CW)
        sheenPaint.shader = LinearGradient(
            0f,
            bounds.top,
            0f,
            bounds.top + minOf(bounds.height() * SHEEN_SPAN, SHEEN_MAX_DP * density),
            paintColor(SHEEN_ALPHA * alpha * reflection, darkOnLight),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(path, sheenPaint)
    }

    /**
     * 描边 + 内发光：
     *  - 内发光（多层递减 alpha，贴边最亮、向内渐隐）
     *  - 发丝主体（0.8dp，压在边界上）
     *
     * 所有层都画在 bounds 内部：画到外面会被父容器 clip，效果反而只剩内部那半，
     * 而单层等宽高 alpha 的带就是"内环"的元凶，必须多层叠加柔化。
     */
    private fun drawRim(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        openTop: Boolean,
        openBottom: Boolean,
        darkOnLight: Boolean
    ) {
        val hair = HAIR_DP * density
        val glowRadius = GLOW_RADIUS_DP * density

        // 1) 内发光：多层递减，外沿贴边界、向内延伸，形成柔和光晕
        GLOW_LAYER_WIDTHS.forEachIndexed { index, scale ->
            drawInnerGlow(
                canvas = canvas,
                bounds = bounds,
                radii = radii,
                strokeWidth = glowRadius * scale,
                alphaScale = alpha * GLOW_ALPHA * GLOW_LAYER_ALPHAS[index],
                openTop = openTop,
                openBottom = openBottom,
                darkOnLight = darkOnLight
            )
        }

        // 2) 发丝主体：0.8dp，压在内侧边界上（中心线内缩半个线宽）
        drawStroke(
            canvas = canvas,
            bounds = bounds,
            radii = radii,
            strokeWidth = hair,
            outwardOffset = 0f,
            alphaScale = alpha,
            openTop = openTop,
            openBottom = openBottom,
            paint = strokePaint,
            darkOnLight = darkOnLight
        )
    }

    /**
     * 绘制一圈"贴在边界内侧"的柔光。
     *
     * 关键点：stroke 的外沿必须正好落在 bounds 边缘，整条线向内延伸。
     * 若用居中 stroke，外半部分跑到 bounds 外面，父容器一 clip 就只剩内半，
     * 于是形成一圈位置错位的亮带 —— 这正是实机看到的"内部多了一圈环"。
     */
    private fun drawInnerGlow(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        strokeWidth: Float,
        alphaScale: Float,
        openTop: Boolean,
        openBottom: Boolean,
        darkOnLight: Boolean
    ) {
        if (alphaScale <= 0f || strokeWidth <= 0f) return
        val inset = strokeWidth / 2f
        val left = bounds.left + inset
        val top = bounds.top + inset
        val right = bounds.right - inset
        val bottom = bounds.bottom - inset
        if (right - left <= 0f || bottom - top <= 0f) return

        rect.set(left, top, right, bottom)
        val insetRadii = FloatArray(radii.size) { (radii[it] - inset).coerceAtLeast(0f) }
        glowPath.rewind()
        glowPath.addRoundRect(rect, insetRadii, Path.Direction.CW)

        // 裁剪到元素内部，避免发光越过边界影响邻居（视觉上本就该只在内侧）
        val count = canvas.save()
        try {
            path.rewind()
            path.addRoundRect(bounds, radii, Path.Direction.CW)
            canvas.clipPath(path)
            glowPaint.strokeWidth = strokeWidth
            glowPaint.shader = rimGradient(bounds, alphaScale, openTop, openBottom, darkOnLight)
            canvas.drawPath(glowPath, glowPaint)
        } catch (_: Throwable) {
        } finally {
            canvas.restoreToCount(count)
        }
    }

    /**
     * @param outwardOffset 正数向外扩、负数向内缩（相对 bounds 边界）
     */
    private fun drawStroke(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        strokeWidth: Float,
        outwardOffset: Float,
        alphaScale: Float,
        openTop: Boolean,
        openBottom: Boolean,
        paint: Paint,
        darkOnLight: Boolean
    ) {
        if (alphaScale <= 0f || strokeWidth <= 0f) return
        // stroke 中心线相对 bounds 的位移：负值 = 向内缩
        val centerlineInset = strokeWidth / 2f - outwardOffset
        val left = bounds.left + centerlineInset
        val top = bounds.top + centerlineInset
        val right = bounds.right - centerlineInset
        val bottom = bounds.bottom - centerlineInset
        if (right - left <= 0f || bottom - top <= 0f) return

        rect.set(left, top, right, bottom)
        val shrink = if (centerlineInset > 0f) centerlineInset else 0f
        val insetRadii = FloatArray(radii.size) { (radii[it] - shrink).coerceAtLeast(0f) }
        glowPath.rewind()
        glowPath.addRoundRect(rect, insetRadii, Path.Direction.CW)

        paint.strokeWidth = strokeWidth
        paint.shader = rimGradient(bounds, alphaScale, openTop, openBottom, darkOnLight)
        canvas.drawPath(glowPath, paint)
    }

    /**
     * 五档对角渐变（左上 -> 右下）。
     * openTop / openBottom 用于分段（track / slider 这类被切开的面），端头降到 SEAM_ALPHA。
     */
    private fun rimGradient(
        bounds: RectF,
        alpha: Float,
        openTop: Boolean,
        openBottom: Boolean,
        darkOnLight: Boolean
    ): LinearGradient {
        val tl = if (openTop) SEAM_ALPHA else if (darkOnLight) DARK_TL else GLOW_TL
        val tlMid = if (openTop) SEAM_ALPHA else if (darkOnLight) DARK_TL_MID else GLOW_TL_MID
        val mid = if (darkOnLight) DARK_MID else GLOW_MID
        val brMid = if (openBottom) SEAM_ALPHA else if (darkOnLight) DARK_BR_MID else GLOW_BR_MID
        val br = if (openBottom) SEAM_ALPHA else if (darkOnLight) DARK_BR else GLOW_BR

        val colors = intArrayOf(
            paintColor(tl * alpha, darkOnLight),
            paintColor(tlMid * alpha, darkOnLight),
            paintColor(mid * alpha, darkOnLight),
            paintColor(brMid * alpha, darkOnLight),
            paintColor(br * alpha, darkOnLight)
        )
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

    /** 亮背景用深色描边，暗背景用白色描边 */
    private fun paintColor(alpha: Float, darkOnLight: Boolean): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return if (darkOnLight) Color.argb(a, 0, 0, 0) else Color.argb(a, 255, 255, 255)
    }
}