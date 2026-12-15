package com.drdisagree.glasslayer.xposed.glass

import android.graphics.BlurMaskFilter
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
 * 参数参考 Evolution X (A17) 的 `LiquidGlass.drawRim` / `GlassRim`：
 *  - 发丝宽度 0.8dp（`edge_dark_width`）
 *  - 五档对角渐变 stops `[0, 0.3, 0.5, 0.7, 1.0]`
 *  - 高光分布 glow_tl=0.10 / glow_tl_mid=0 / glow_mid=0 / glow_br_mid=0 / glow_br=0.06
 *  - 内发光半径 `glow_radius` 6dp
 *
 * ## 与 EvoX 对齐的关键：BlurMaskFilter(INNER)
 *
 * EvoX 的做法是把圆角矩形描边画进一张 ALPHA_8 位图，绘制时给 Paint 挂
 * `BlurMaskFilter(glowRadius, Blur.INNER)`，得到**连续高斯衰减**的内发光。
 *
 * 上一版用「多层等宽 stroke 叠加」模拟，无论加多少层都会留下阶梯，
 * 实机表现就是主人看到的"内部还有一圈环"。这一版直接改用同一个 API：
 *
 *  1. 画一圈 stroke，外沿贴 bounds 边界，宽度 = 内发光半径
 *  2. 挂 `BlurMaskFilter(radius, INNER)` → 只有方向内的高斯衰减
 *  3. 再叠一条 0.8dp 发丝，压在最外侧
 *
 * 这样既没有阶梯，也和 EvoX 的观感一致。
 *
 * ## 浅色模式
 *
 * 主人明确：浅色下不要换深色描边，而是**让背景更透明**，白色高光自然就出来了。
 * 所以这里只负责"画白色高光"，透明化交给 [GlassTheme] + 各 surface 的 tint 决策。
 * 若调用方确实需要深色描边（例如纯白不透明卡片，无法透明化），
 * 仍可通过 `darkOnLight = true` 显式指定。
 */
internal object GlassRim {

    /** 发丝宽度（dp）：EvoX 的 edge_dark_width */
    private const val HAIR_DP = 0.8f

    /** 内发光半径（dp）：EvoX 的 glow_radius */
    private const val GLOW_RADIUS_DP = 6f

    /** 内发光峰值强度（贴边处），参考 EvoX glow_tl=0.10 但更亮一些以保证可见 */
    private const val GLOW_PEAK = 0.34f

    /** 五档对角渐变（左上最亮，右下收尾） */
    private const val GLOW_TL = 0.55f
    private const val GLOW_TL_MID = 0.28f
    private const val GLOW_MID = 0.10f
    private const val GLOW_BR_MID = 0.04f
    private const val GLOW_BR = 0.12f

    /** 深色描边强度（仅显式要求 darkOnLight 时使用） */
    private const val DARK_TL = 0.42f
    private const val DARK_TL_MID = 0.20f
    private const val DARK_MID = 0.06f
    private const val DARK_BR_MID = 0.03f
    private const val DARK_BR = 0.10f

    private const val SHEEN_ALPHA = 0.10f
    private const val SHEEN_SPAN = 0.55f
    private const val SHEEN_MAX_DP = 32f
    private const val SEAM_ALPHA = 0.0f
    private const val SEAM_RADIUS_DP = 8f

    /**
     * 分段的切边检测阈值（dp）。
     *
     * 滑轨会被拆成 START / MIDDLE / END 三段分别绘制。若每段都画完整的圆角矩形描边，
     * 接缝处就会出现横贯滑块的亮线（实机看到的音量条"很怪"就是这个）。
     * 所以圆角小于该阈值的边视为"切边"，跳过不画。
     */
    private const val OPEN_EDGE_RADIUS_DP = 1.5f

    private val STOP_POSITIONS = floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val glowPath = Path()
    private val rect = RectF()

    /**
     * @param darkOnLight 显式指定深色描边（默认 null = 一律白色高光）。
     *                   浅色模式请优先走"背景透明化"路线，而不是换深色描边。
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
        val dark = darkOnLight ?: false
        if (sheen && reflection > 0f) drawSheen(canvas, bounds, radii, density, alpha, reflection, dark)
        if (rim <= 0f) return
        drawRim(canvas, bounds, radii, density, alpha * rim, edgeFlags(radii, density, null), dark)
    }

    /**
     * 分段绘制（滑轨 / 分隔的圆角面）。
     *
     * @param edges 哪些边是"切边"（不画）。null = 按 radii 自动判断。
     */
    fun drawSegment(
        canvas: Canvas,
        bounds: Rect,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        rim: Float = 1f,
        reflection: Float = 1f,
        darkOnLight: Boolean? = null,
        edges: Int = EDGE_AUTO
    ) {
        if (bounds.isEmpty || alpha <= 0f) return
        rect.set(bounds)
        val dark = darkOnLight ?: false
        val flags = if (edges == EDGE_AUTO) edgeFlags(radii, density, null) else edges
        // sheen 只在"有完整顶边"的表面绘制，分段顶部不能用
        if (flags and EDGE_TOP != 0 && reflection > 0f) {
            drawSheen(canvas, rect, radii, density, alpha, reflection, dark)
        }
        if (rim <= 0f) return
        drawRim(canvas, rect, radii, density, alpha * rim, flags, dark)
    }

    private fun edgeFlags(radii: FloatArray, density: Float, forced: Int?): Int {
        forced?.let { return it }
        val threshold = OPEN_EDGE_RADIUS_DP * density
        var flags = 0
        // radii 顺序：TL, TL, TR, TR, BR, BR, BL, BL
        if (maxOf(radii[0], radii[2]) > threshold) flags = flags or EDGE_TOP
        if (maxOf(radii[6], radii[4]) > threshold) flags = flags or EDGE_BOTTOM
        if (maxOf(radii[0], radii[6]) > threshold) flags = flags or EDGE_LEFT
        if (maxOf(radii[2], radii[4]) > threshold) flags = flags or EDGE_RIGHT
        return flags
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
     * 画内发光 + 发丝。
     *
     * @param edges 需要绘制的边（见 EDGE_* 常量）。分段的切边会被跳过，
     *              避免接缝处出现横线。
     */
    private fun drawRim(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        density: Float,
        alpha: Float,
        edges: Int,
        darkOnLight: Boolean
    ) {
        if (edges == 0) return
        val hair = HAIR_DP * density
        val glowRadius = GLOW_RADIUS_DP * density

        // 构造"只保留可见边"的描边路径：按边拆成 4 条独立线段 + 4 个圆角弧。
        // 直接画整圈再靠裁剪是行不通的（圆角本身无法区分是哪条边）。
        drawEdges(
            canvas = canvas,
            bounds = bounds,
            radii = radii,
            edges = edges,
            strokeWidth = glowRadius,
            alpha = alpha * GLOW_PEAK,
            blur = glowRadius,
            darkOnLight = darkOnLight
        )

        drawEdges(
            canvas = canvas,
            bounds = bounds,
            radii = radii,
            edges = edges,
            strokeWidth = hair,
            alpha = alpha,
            blur = 0f,
            darkOnLight = darkOnLight
        )
    }

    /**
     * 绘制指定边的描边（可选内发光模糊）。
     *
     * 发光通过 `BlurMaskFilter(radius, Blur.INNER)` 实现：
     * 高斯衰减只朝元素内部扩散，外侧保持锐利边界 —— 与 EvoX 一致，
     * 且不会像多层 stroke 那样留下阶梯状"内环"。
     *
     * ## 圆角只画在"真拐角"
     *
     * 滑轨分段时每段拿到的 radii 都是整条轨道的圆角（半高），
     * 但中间段的左右两侧是**接缝**，那里不该出现圆弧。
     * 所以圆角是否绘制由「相邻两条边是否都可见」决定：
     * 只要有一条邻边是接缝，该角就按直角处理（半径 0），
     * 边线也顺势延伸到底。
     */
    private fun drawEdges(
        canvas: Canvas,
        bounds: RectF,
        radii: FloatArray,
        edges: Int,
        strokeWidth: Float,
        alpha: Float,
        blur: Float,
        darkOnLight: Boolean
    ) {
        if (alpha <= 0f || strokeWidth <= 0f) return
        // 描边外沿贴 bounds 边界：中心线内缩半个线宽
        val inset = strokeWidth / 2f
        val left = bounds.left + inset
        val top = bounds.top + inset
        val right = bounds.right - inset
        val bottom = bounds.bottom - inset
        if (right - left <= 0f || bottom - top <= 0f) return

        val hasTop = edges and EDGE_TOP != 0
        val hasBottom = edges and EDGE_BOTTOM != 0
        val hasLeft = edges and EDGE_LEFT != 0
        val hasRight = edges and EDGE_RIGHT != 0

        // 只有相邻两边都可见，拐角才是真圆角
        fun corner(radius: Float, horizontal: Boolean, vertical: Boolean): Float =
            if (horizontal && vertical) (radius - inset).coerceAtLeast(0f) else 0f

        val tl = corner(radii[0], hasTop, hasLeft)
        val tr = corner(radii[2], hasTop, hasRight)
        val br = corner(radii[4], hasBottom, hasRight)
        val bl = corner(radii[6], hasBottom, hasLeft)

        glowPath.rewind()
        // 上边：从左上角终点到右上角起点
        if (hasTop) {
            if (tl > 0f) glowPath.addArc(left, top, left + tl * 2f, top + tl * 2f, 180f, 90f)
            glowPath.moveTo(left + tl, top)
            glowPath.lineTo(right - tr, top)
            if (tr > 0f) glowPath.addArc(right - tr * 2f, top, right, top + tr * 2f, 270f, 90f)
        }
        // 下边
        if (hasBottom) {
            if (br > 0f) glowPath.addArc(right - br * 2f, bottom - br * 2f, right, bottom, 0f, 90f)
            glowPath.moveTo(left + bl, bottom)
            glowPath.lineTo(right - br, bottom)
            if (bl > 0f) glowPath.addArc(left, bottom - bl * 2f, left + bl * 2f, bottom, 90f, 90f)
        }
        // 左边（圆角区段已由上面处理）
        if (hasLeft) {
            glowPath.moveTo(left, top + tl)
            glowPath.lineTo(left, bottom - bl)
        }
        // 右边
        if (hasRight) {
            glowPath.moveTo(right, top + tr)
            glowPath.lineTo(right, bottom - br)
        }

        val paint = if (blur > 0f) glowPaint else strokePaint
        paint.strokeWidth = strokeWidth
        paint.shader = rimGradient(bounds, alpha, edges, darkOnLight)
        // BlurMaskFilter 必须每次重建：Paint 是复用的，而 blur 半径随元素尺寸/密度变化，
        // 缓存会拿到过期的 filter（且下面会把它清空）。
        paint.maskFilter = if (blur > 0f) BlurMaskFilter(blur, BlurMaskFilter.Blur.INNER) else null
        canvas.drawPath(glowPath, paint)
        paint.maskFilter = null
    }

    /**
     * 五档对角渐变（左上 -> 右下）。
     * 被隐藏的边（切边）对应端头降到 [SEAM_ALPHA]。
     */
    private fun rimGradient(
        bounds: RectF,
        alpha: Float,
        edges: Int,
        darkOnLight: Boolean
    ): LinearGradient {
        val openTop = edges and EDGE_TOP == 0
        val openBottom = edges and EDGE_BOTTOM == 0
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

    /** 白色高光（默认）/ 深色描边（显式要求时） */
    private fun paintColor(alpha: Float, darkOnLight: Boolean): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255).toInt()
        return if (darkOnLight) Color.argb(a, 0, 0, 0) else Color.argb(a, 255, 255, 255)
    }

    /** 上边（含左上 / 右上圆角） */
    const val EDGE_TOP = 1
    /** 下边（含左下 / 右下圆角） */
    const val EDGE_BOTTOM = 2
    /** 左边 */
    const val EDGE_LEFT = 4
    /** 右边 */
    const val EDGE_RIGHT = 8
    /** 四边全画 */
    const val EDGE_ALL = EDGE_TOP or EDGE_BOTTOM or EDGE_LEFT or EDGE_RIGHT
    /** 按 radii 自动判断哪些边是切边 */
    const val EDGE_AUTO = -1
}