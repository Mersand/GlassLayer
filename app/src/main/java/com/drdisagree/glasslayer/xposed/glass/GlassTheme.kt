package com.drdisagree.glasslayer.xposed.glass

import android.content.res.Configuration
import android.content.res.Resources

/**
 * 全局明暗主题判定。
 *
 * ## 设计原则（按主人要求修正）
 *
 * 浅色模式下高光不可见时，**不要**把描边刷黑 —— 而是让背景更透明，
 * 白色高光自然就浮出来了。所以：
 *
 *  - rim 永远画白色高光（[darkOnLight] 恒为 false，不参与颜色决策）
 *  - 提供 [lightModeAlpha] 给各 surface，用它在浅色模式下额外压低底色不透明度
 *
 * 这样既保留了玻璃"高光"的语义，也不会出现浅色下一圈黑框的怪异观感。
 *
 * 采样 500ms 缓存，避免每帧读 Resources（Configuration 读取有锁开销）。
 */
internal object GlassTheme {

    private const val CACHE_MS = 500L
    private const val LUMA_LIGHT = 0.55f
    private const val MIN_OPAQUE_ALPHA = 40

    /**
     * 浅色模式下表面色的不透明度缩放系数。
     *
     * 系统浅色主题给的卡片底接近纯白且几乎不透明（alpha ≈ 0.9+），
     * 白 rim 压上去等于没有对比度。压到 0.62 后：
     *  - 白色高光有足够的明暗差可见
     *  - 底下的系统窗口级模糊依然透得出来（不会变成实心白块）
     */
    private const val LIGHT_SURFACE_ALPHA = 0.62f

    @Volatile
    private var cachedNight = true

    @Volatile
    private var cachedAt = 0L

    /** 系统当前是否处于暗色模式 */
    fun isNight(): Boolean {
        val now = System.currentTimeMillis()
        if (now - cachedAt < CACHE_MS) return cachedNight
        cachedAt = now
        cachedNight = try {
            val uiMode = Resources.getSystem().configuration.uiMode
            (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        } catch (_: Throwable) {
            true
        }
        return cachedNight
    }

    /**
     * 浅色模式下背景的额外透明度系数（1.0 = 不额外处理）。
     *
     * 各 surface 在计算自身底色 alpha 时乘上它即可：
     * 暗色模式恒为 1.0（完全保留原生观感），浅色模式压到 0.62。
     */
    fun lightModeAlpha(): Float = if (isNight()) 1f else LIGHT_SURFACE_ALPHA

    /**
     * rim 是否需要深色描边。
     *
     * 恒为 false —— 浅色模式走"背景透明化"路线。
     * 保留该函数是为了兼容旧调用点签名（有些地方会传 background）。
     */
    @Suppress("UNUSED_PARAMETER", "FunctionOnlyReturningConstant")
    fun darkOnLight(background: Int = 0): Boolean = false

    /** 颜色是否偏亮（供个别需要局部判断的场景使用，不用于决定 rim 颜色） */
    fun isLight(color: Int): Boolean {
        if (android.graphics.Color.alpha(color) < MIN_OPAQUE_ALPHA) return false
        val luma = (0.299 * android.graphics.Color.red(color) +
                0.587 * android.graphics.Color.green(color) +
                0.114 * android.graphics.Color.blue(color)) / 255f
        return luma > LUMA_LIGHT
    }
}