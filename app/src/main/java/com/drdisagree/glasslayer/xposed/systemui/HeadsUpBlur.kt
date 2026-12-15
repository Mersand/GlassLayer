package com.drdisagree.glasslayer.xposed.systemui

import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import com.drdisagree.glasslayer.data.source.PrefKeys
import com.drdisagree.glasslayer.xposed.hook.Guard
import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.call
import com.drdisagree.glasslayer.xposed.hook.extra
import com.drdisagree.glasslayer.xposed.hook.field
import com.drdisagree.glasslayer.xposed.hook.hookAllAfter
import com.drdisagree.glasslayer.xposed.hook.hookAllBefore
import com.drdisagree.glasslayer.xposed.hook.setExtra
import java.util.Collections
import java.util.WeakHashMap

/**
 * 给 Heads-Up 通知（弹出通知）补上系统原生背景模糊，样式对齐通知中心/锁屏的通知模糊。
 *
 * ## v3 重写说明（上一版为什么坏）
 *
 * A17 的 `NotificationBackgroundView` 本身自带完整 blur 管线：
 * `mBackgroundBlurDrawable` + `createBlurDrawable()` / `updateBlurAlpha()` /
 * `updateBackgroundRadii()`，而 `onDraw()` 的逻辑是：
 *
 * ```
 * if (mBackgroundBlurDrawable != null) { ...只画 blur，完全不画 mBackground... }
 * else if (mBackground != null)         { ...画 mBackground... }
 * // 之后（非 cos 材质时）再画 LiquidGlass.drawRim
 * ```
 *
 * 上一版的问题：
 *  1. 自己 new 了 `BackgroundBlurDrawable` 塞进自建 LayerDrawable，再用
 *     `setCustomBackground(Drawable)` 替换。但 A17 的方法签名是**无参的**
 *     `setCustomBackground$1()`，反射静默失败 → 注入根本没生效。
 *  2. 为了绕开强转，拦了 `updateBackgroundRadii()`，结果连**原生 blur 的
 *     圆角同步**也一起拦掉了 → blur 层永远直角 → heads-up 变方角。
 *  3. hook 挂在 `setPinnedStatus`，但 A17 里这个方法是**不存在**的
 *     （改为 `PinnedStatus` 枚举 + `updateHeadsUpGlass()`），所以 heads-up
 *     的开关时机全错过。
 *
 * ## 本版做法
 *
 * 不替换背景、不自造 drawable，只**驱动它自己的开关**：
 *  1. 在 `ExpandableNotificationRow.updateHeadsUpGlass()` 之后检查 pinned，
 *     对 pinned 的 row 调 `setBlurBackgroundEnabled(true)` —— 这会走它自己的
 *     `createBlurDrawable()`，圆角由 `updateBackgroundRadii()` 里的 **8 参**
 *     `setCornerRadius` 正确写入。
 *  2. 再按偏好覆盖 blur 半径、把 blur 颜色设为透明（避免二次着色）。
 *  3. 退出 heads-up 后延迟还原成系统原本的开关值。
 *
 * 这样 heads-up 的模糊、圆角、与通知中心/锁屏的一致性全部由系统自己保证。
 */
@Suppress("DiscouragedApi")
object HeadsUpBlur {

    private const val TAG = "HeadsUpBlur"
    private const val BACKGROUND_VIEW =
        "${SystemUiModule.PACKAGE}.statusbar.notification.row.NotificationBackgroundView"
    private const val EXPANDABLE_ROW =
        "${SystemUiModule.PACKAGE}.statusbar.notification.row.ExpandableNotificationRow"

    /** 已由本模块接管 blur 的 background view */
    private const val OWNED_FIELD = "glassLayerHeadsUpOwned"
    /** 接管前的 mBlurBackgroundEnabled 原值，用于还原 */
    private const val SAVED_ENABLED_FIELD = "glassLayerHeadsUpSavedEnabled"

    private const val BLUR_RESET_DELAY = 500L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rows = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    fun install(): Int {
        var hooks = 0

        // 主入口：heads-up 状态变化时系统会调 updateHeadsUpGlass()（pinned 或 mIsHeadsUp 变化）
        hooks += HookEnv.findClass(EXPANDABLE_ROW).hookAllAfter("updateHeadsUpGlass") { chain, _ ->
            val row = chain.thisObject as? View ?: return@hookAllAfter
            rows.add(row)
            Guard.run("$TAG.update", Unit) { syncRow(row) }
        }

        // 兜底：row 首次 attach 或背景重建时再补一次（可能错过 updateHeadsUpGlass）
        hooks += HookEnv.findClass(BACKGROUND_VIEW).hookAllBefore("onDraw") { chain ->
            val view = chain.thisObject as? View ?: return@hookAllBefore
            if (!GlassConfig.headsUpBlur) return@hookAllBefore
            if (view.extra(OWNED_FIELD) == true) return@hookAllBefore
            val row = view.parent as? View ?: return@hookAllBefore
            if ((row.call("isPinned") as? Boolean) != true) return@hookAllBefore
            Guard.run("$TAG.onDraw", Unit) { enableBlur(view) }
        }

        // 偏好关闭时立刻清理所有接管
        if (!GlassConfig.headsUpBlur) {
            mainHandler.post { refresh() }
        }

        return hooks
    }

    fun refresh() {
        mainHandler.post {
            rows.toList().forEach { row -> Guard.run("$TAG.refresh", Unit) { syncRow(row) } }
        }
    }

    private fun syncRow(row: View) {
        val background = row.field("mBackgroundNormal") as? View ?: return
        val pinned = (row.call("isPinned") as? Boolean) ?: false
        // 仅 heads-up 状态（mIsHeadsUp）为真时才需要额外模糊
        val headsUp = (row.field("mIsHeadsUp") as? Boolean) ?: false
        if (GlassConfig.headsUpBlur && pinned && headsUp) {
            enableBlur(background)
        } else {
            releaseLater(background)
        }
    }

    private fun releaseLater(background: View) {
        if (background.extra(OWNED_FIELD) != true) return
        mainHandler.postDelayed({
            Guard.run("$TAG.reset", Unit) {
                // 仍在显示就不要还原（快速连发通知会来回切 pinned/heads-up）
                if (!isStillHeadsUp(background)) restore(background)
            }
        }, BLUR_RESET_DELAY)
    }

    private fun isStillHeadsUp(background: View): Boolean {
        val row = background.parent as? View ?: return false
        val pinned = (row.call("isPinned") as? Boolean) ?: false
        val headsUp = (row.field("mIsHeadsUp") as? Boolean) ?: false
        return pinned && headsUp
    }

    /**
     * 打开系统自带的 blur：
     *  - 记录并开启 mBlurBackgroundEnabled（触发它自己的 createBlurDrawable）
     *  - 若系统判定不支持 blur（mBackgroundBlurDrawable 仍为 null），
     *    不做任何替换，避免把 onDraw 拖进"两个分支都不画"的空背景状态
     */
    private fun enableBlur(background: View) {
        if (!GlassConfig.headsUpBlur) return
        if (background.extra(OWNED_FIELD) == true) return

        val row = background.parent as? View
        // 锁屏上的 heads-up 交给系统自己处理，避免与 keyguard 模糊策略打架
        if (row?.field("mOnKeyguard") == true) return
        // 非 heads-up 场景不该被我们打开 blur
        if ((row?.call("isPinned") as? Boolean) != true) return
        if (!background.isAttachedToWindow) return

        val blurPx = GlassConfig.surface(PrefKeys.HEADS_UP).blurRadiusPx.coerceAtLeast(1f)

        background.setExtra(SAVED_ENABLED_FIELD, background.field("mBlurBackgroundEnabled") ?: false)
        background.setExtra(OWNED_FIELD, true)

        // 走它自己的开关：内部会 createBlurDrawable() → updateCosMaterial() → updateBackgroundRadii()
        background.call("setBlurBackgroundEnabled", true)

        val blur = background.field("mBackgroundBlurDrawable")
        if (blur == null) {
            // 系统不支持 blur：保留 rim，背景继续用系统原生半透明
            background.setExtra(OWNED_FIELD, false)
            return
        }

        Guard.run("$TAG.tune", Unit) {
            runCatching { blur.call("setBlurRadius", blurPx.toInt().coerceAtLeast(1)) }
            // blur 层只负责模糊，颜色统一交给上层表面色，避免双重着色
            runCatching { blur.call("setColor", Color.TRANSPARENT) }
        }
        // 半径改动后同步一次 alpha 与圆角（圆角走它自己的 8 参 setCornerRadius）
        Guard.run("$TAG.sync", Unit) {
            background.call("updateBlurAlpha")
            background.call("updateBackgroundRadii")
        }
        background.call("invalidate")
    }

    /** 还原系统原本的 blur 开关设置 */
    private fun restore(background: View) {
        if (background.extra(OWNED_FIELD) != true) return
        background.setExtra(OWNED_FIELD, false)
        val saved = background.extra(SAVED_ENABLED_FIELD) as? Boolean ?: false
        background.setExtra(SAVED_ENABLED_FIELD, null)
        Guard.run("$TAG.off", Unit) { background.call("setBlurBackgroundEnabled", saved) }
        background.call("invalidate")
    }
}