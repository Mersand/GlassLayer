package com.drdisagree.glasslayer.xposed.systemui

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.core.graphics.ColorUtils
import com.drdisagree.glasslayer.xposed.hook.Guard
import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.call
import com.drdisagree.glasslayer.xposed.hook.extra
import com.drdisagree.glasslayer.xposed.hook.field
import com.drdisagree.glasslayer.xposed.hook.hookAll
import com.drdisagree.glasslayer.xposed.hook.hookAllAfter
import com.drdisagree.glasslayer.xposed.hook.hookAllBefore
import com.drdisagree.glasslayer.xposed.hook.setExtra
import java.util.Collections
import java.util.WeakHashMap

/**
 * 给 Heads-Up 通知（弹出通知）补上系统原生背景模糊，样式对齐通知中心/锁屏的通知模糊。
 *
 * 做法参考 Iconify 的 HeadsUpBlur：
 *  - 用 ViewRootImpl.createBackgroundBlurDrawable() 拿到系统 BackgroundBlurDrawable，
 *    它走 SurfaceFlinger 的 per-region blur（不抓屏、不用 AGSL shader，开销极低）。
 *  - 把它塞进 NotificationBackgroundView 的 LayerDrawable 底层，原表面色层调成半透明用于着色。
 *  - 仅在 row 处于 pinned（heads-up 正在显示）时生效；退出后还原系统原背景。
 */
@Suppress("DiscouragedApi")
object HeadsUpBlur {

    private const val TAG = "HeadsUpBlur"
    private const val BACKGROUND_VIEW =
        "${SystemUiModule.PACKAGE}.statusbar.notification.row.NotificationBackgroundView"
    private const val EXPANDABLE_ROW =
        "${SystemUiModule.PACKAGE}.statusbar.notification.row.ExpandableNotificationRow"

    private const val BLUR_FIELD = "glassLayerHeadsUpBlur"
    private const val APPLIED_FIELD = "glassLayerHeadsUpBlurApplied"
    private const val SAVED_FIELD = "glassLayerHeadsUpBlurSaved"
    private const val ORIGINAL_TRANSFORM = "glassLayerHeadsUpOriginal"

    private const val BLUR_RESET_DELAY = 500L
    /** 通知表面色（着色层）的不透明度：与系统通知卡片的观感接近 */
    private const val SURFACE_TINT_ALPHA = 0.72f
    private const val FOCUS_OVERLAY_ID_NAME = "notification_focus_overlay"
    private const val ID_LOOKUP_DEBOUNCE_MS = 1000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rows = Collections.newSetFromMap(WeakHashMap<View, Boolean>())
    private var focusOverlayId: Int = 0
    private var focusOverlayIdAt = 0L

    fun install(): Int {
        var hooks = 0

        // row pinned 状态切换（HeadsUpManager 设置 PINNED / 非 PINNED）
        hooks += HookEnv.findClass(EXPANDABLE_ROW).hookAllAfter("setPinnedStatus") { chain, _ ->
            val row = chain.thisObject as? View ?: return@hookAllAfter
            rows.add(row)
            val pinned = (row.call("isPinned") as? Boolean) ?: false
            onHeadsUpChanged(row, pinned)
        }

        // 兜底：row 首次绘制前补一次检查（可能错过 setPinnedStatus 时机）
        hooks += HookEnv.findClass(BACKGROUND_VIEW).hookAllBefore("onDraw") { chain ->
            val view = chain.thisObject as? View ?: return@hookAllBefore
            if (!GlassConfig.headsUpBlur) return@hookAllBefore
            if (view.extra(APPLIED_FIELD) == true) return@hookAllBefore
            val row = view.parent as? View ?: return@hookAllBefore
            if ((row.call("isPinned") as? Boolean) != true) return@hookAllBefore
            Guard.run("$TAG.onDraw", Unit) { apply(row, view) }
        }

        // updateBackgroundRadii 会遍历 LayerDrawable 并对每层强转 GradientDrawable；
        // 我们插入了 BackgroundBlurDrawable 这一层，必须自己接管半径设置，否则会 ClassCastException。
        hooks += HookEnv.findClass(BACKGROUND_VIEW).hookAll("updateBackgroundRadii") { chain ->
            val view = chain.thisObject as? View
            if (view == null || view.extra(BLUR_FIELD) == null) {
                chain.proceed()
            } else {
                Guard.run("$TAG.radii", Unit) { applyRadii(view) }
                null
            }
        }

        return hooks
    }

    fun refresh() {
        mainHandler.post {
            rows.toList().forEach { row ->
                val pinned = (row.call("isPinned") as? Boolean) ?: false
                onHeadsUpChanged(row, pinned)
            }
        }
    }

    private fun onHeadsUpChanged(row: View, pinned: Boolean) {
        val background = row.field("mBackgroundNormal") as? View ?: return
        if (!GlassConfig.headsUpBlur) {
            restore(background)
            return
        }
        if (pinned) {
            mainHandler.post { Guard.run("$TAG.on", Unit) { apply(row, background) } }
        } else {
            // 等 heads-up 淡出动画播完再还原
            mainHandler.postDelayed({
                Guard.run("$TAG.reset", Unit) {
                    val stillPinned = (row.call("isPinned") as? Boolean) ?: false
                    if (!stillPinned) restore(background)
                }
            }, BLUR_RESET_DELAY)
        }
    }

    private fun apply(row: View, background: View) {
        if (!GlassConfig.headsUpBlur) return
        if (background.extra(APPLIED_FIELD) == true) return
        if (row.field("mOnKeyguard") == true) return
        if (!background.isAttachedToWindow) return

        val blur = createBlurDrawable(background) ?: return
        val stock = background.field("mBackground") as? LayerDrawable ?: return
        val originalState = stock.constantState ?: return

        val base = stock.getDrawable(0)?.mutate() as? GradientDrawable
        val stateful = if (stock.numberOfLayers > 1) stock.getDrawable(1)?.mutate() as? GradientDrawable else null
        val overlay = if (stock.numberOfLayers > 2) stock.getDrawable(2)?.mutate() else null

        // 原底色层留着做形状与状态层，但颜色透明化，露出下面的模糊层
        if (base != null) {
            base.setColor(surfaceTint(background, row))
        } else {
            return
        }
        stateful?.setTint(Color.TRANSPARENT)
        // 状态层仅用于 ripple / state，keep

        val layers = ArrayList<Drawable>()
        layers.add(blur)
        layers.add(base)
        if (stateful != null) layers.add(stateful)
        if (overlay != null) layers.add(overlay)

        val replacement = LayerDrawable(layers.toTypedArray())
        // 还原 focus overlay 的 id，供 updateFocusOverlayRadii / findDrawableByLayerId 查找
        if (overlay != null) {
            val id = resolveFocusOverlayId(background)
            if (id != 0) runCatching { replacement.setId(replacement.numberOfLayers - 1, id) }
        }

        background.setExtra(BLUR_FIELD, blur)
        background.setExtra(SAVED_FIELD, originalState)
        background.setExtra(APPLIED_FIELD, true)
        // 记录原始 radii 以便 hook 时直接使用
        val radii = background.field("mCornerRadii") as? FloatArray
        if (radii != null) applyBlurRadii(background, radii)

        setCustomBackground(background, replacement)
        applyRadii(background)
        background.call("invalidate")
    }

    private fun restore(background: View) {
        if (background.extra(APPLIED_FIELD) != true) return
        val state = background.extra(SAVED_FIELD) as? Drawable.ConstantState
        background.setExtra(APPLIED_FIELD, false)
        background.setExtra(BLUR_FIELD, null)
        background.setExtra(SAVED_FIELD, null)
        if (state != null) {
            val restored = state.newDrawable(background.resources)
            setCustomBackground(background, restored)
        }
        background.call("invalidate")
    }

    /** 取通知表面色（来自 mNormalColor 或 mTintColor），叠加半透明用于着色 */
    private fun surfaceTint(background: View, row: View): Int {
        val color = (background.field("mNormalColor") as? Int)
            ?: (background.field("mTintColor") as? Int)
            ?: Color.argb(255, 32, 32, 32)
        val alpha = (Color.alpha(color) * SURFACE_TINT_ALPHA).toInt().coerceIn(0, 255)
        return ColorUtils.setAlphaComponent(color, alpha)
    }

    private fun createBlurDrawable(background: View): Drawable? {
        val rootImpl = background.call("getViewRootImpl") ?: return null
        val drawable = rootImpl.call("createBackgroundBlurDrawable") as? Drawable ?: return null
        val density = background.resources.displayMetrics.density
        // 与 GlassConfig.blur 表面共用：取 HEADS_UP 表面的 blurRadiusPx（默认 12dp）
        val blurPx = GlassConfig.surface(com.drdisagree.glasslayer.data.source.PrefKeys.HEADS_UP)
            .blurRadiusPx.coerceAtLeast(1f)
        runCatching { drawable.call("setBlurRadius", blurPx.toInt().coerceAtLeast(1)) }
        runCatching { drawable.call("setColor", Color.TRANSPARENT) }
        val radii = background.field("mCornerRadii") as? FloatArray
        if (radii != null && radii.size >= 8) {
            runCatching { drawable.call("setCornerRadius", radii[0], radii[2], radii[4], radii[6]) }
        }
        return drawable
    }

    /** 调用 updateBackgroundRadii 的等价逻辑，但绕开非 GradientDrawable 层 */
    private fun applyRadii(view: View) {
        if (view.field("mDontModifyCorners") == true) return
        val background = view.field("mBackground") as? LayerDrawable ?: return
        val radii = view.field("mCornerRadii") as? FloatArray ?: return
        for (index in 0 until background.numberOfLayers) {
            val layer = background.getDrawable(index)
            if (layer is GradientDrawable) layer.cornerRadii = radii
        }
        applyBlurRadii(view, radii)
    }

    /** 直接把圆角同步给模糊层（它不在 updateBackgroundRadii 的 GradientDrawable 强转范围内） */
    private fun applyBlurRadii(view: View, radii: FloatArray) {
        val blur = view.extra(BLUR_FIELD) ?: return
        if (radii.size < 8) return
        runCatching { blur.call("setCornerRadius", radii[0], radii[2], radii[4], radii[6]) }
    }

    private fun resolveFocusOverlayId(view: View): Int {
        val now = System.currentTimeMillis()
        if (focusOverlayId != 0 || now - focusOverlayIdAt < ID_LOOKUP_DEBOUNCE_MS) return focusOverlayId
        focusOverlayIdAt = now
        focusOverlayId = view.resources.getIdentifier(
            FOCUS_OVERLAY_ID_NAME, "id", SystemUiModule.PACKAGE
        )
        return focusOverlayId
    }

    private fun setCustomBackground(background: View, drawable: Drawable) {
        val method = runCatching {
            background.javaClass.getDeclaredMethod("setCustomBackground", Drawable::class.java)
                .apply { isAccessible = true }
        }.getOrNull() ?: return
        runCatching { method.invoke(background, drawable) }
    }
}