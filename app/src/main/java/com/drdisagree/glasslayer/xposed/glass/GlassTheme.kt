package com.drdisagree.glasslayer.xposed.glass

import android.content.res.Configuration
import android.content.res.Resources

/**
 * 全局明暗主题判定，决定 rim 用白色还是深色描边。
 *
 * 实机反馈：浅色模式下白色描边完全看不见。因为 SystemUI 的卡片底色会跟随
 * 系统深浅色切换，而 rim 若固定白色，在亮背景上就没有对比度。
 *
 * 判定策略（按可靠性排序）：
 *  1. 系统 uiMode 是否 night（最稳，所有 ROM 都支持）。
 *     night = 暗色背景 → 用白色描边。
 *  2. 若调用方明确传入背景色（如按钮填充色），用亮度判定覆盖上面的结论，
 *     因为局部元素可能和全局主题相反（暗色主题下的浅色按钮等）。
 *
 * 这里做 500ms 采样缓存，避免每帧都读 Resources（Configuration 读取有锁开销）。
 */
internal object GlassTheme {

    private const val CACHE_MS = 500L
    private const val LUMA_LIGHT = 0.55f
    private const val MIN_OPAQUE_ALPHA = 40

    @Volatile
    private var cachedNight = false

    @Volatile
    private var cachedAt = 0L

    /** 系统当前是否处于暗色模式（暗色 → 描边用白色） */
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
     * rim 是否需要深色描边。
     *
     * @param background 元素自身背景色（可为半透明）。若足够不透明则以它为准，
     *                   否则回落到系统主题。传 Color.TRANSPARENT / 0 表示"未知"。
     */
    fun darkOnLight(background: Int = 0): Boolean {
        if (android.graphics.Color.alpha(background) >= MIN_OPAQUE_ALPHA) {
            return isLight(background)
        }
        return !isNight()
    }

    /** 颜色是否偏亮（足以让白色描边失去对比度） */
    fun isLight(color: Int): Boolean {
        if (android.graphics.Color.alpha(color) < MIN_OPAQUE_ALPHA) return false
        val luma = (0.299 * android.graphics.Color.red(color) +
                0.587 * android.graphics.Color.green(color) +
                0.114 * android.graphics.Color.blue(color)) / 255f
        return luma > LUMA_LIGHT
    }
}
