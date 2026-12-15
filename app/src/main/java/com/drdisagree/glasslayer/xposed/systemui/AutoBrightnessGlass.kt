package com.drdisagree.glasslayer.xposed.systemui

import android.os.Handler
import android.os.Looper
import androidx.core.graphics.ColorUtils
import com.drdisagree.glasslayer.data.source.PrefKeys
import com.drdisagree.glasslayer.xposed.compose.ComposeModifiers
import com.drdisagree.glasslayer.xposed.compose.ComposeToolkit
import com.drdisagree.glasslayer.xposed.glass.ComposeLiquidGlass
import com.drdisagree.glasslayer.xposed.glass.GlassMode
import com.drdisagree.glasslayer.xposed.hook.Guard
import com.drdisagree.glasslayer.xposed.hook.HookEnv
import com.drdisagree.glasslayer.xposed.hook.call
import com.drdisagree.glasslayer.xposed.hook.hookMatching
import com.drdisagree.glasslayer.xposed.hook.proceedWithArgs
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

object AutoBrightnessGlass {

    private const val SLIDER_KT = "${SystemUiModule.PACKAGE}.brightness.ui.compose.BrightnessSliderKt"
    private const val CLIP_KT = "androidx.compose.ui.draw.ClipKt"
    private const val BACKGROUND_KT = "androidx.compose.foundation.BackgroundKt"
    private const val BACKGROUND_ARGS = 3
    private const val OPAQUE = 255
    private const val TAG_GLASS = "AutoBrightnessGlass.glass"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recomposeScopes = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private var depth = 0
    private var active = false
    private var shape: Any? = null

    fun install(): Int {
        var hooks = HookEnv.findClass(SLIDER_KT).hookMatching(Regex("drawAutoBrightnessButton")) { chain ->
            val method = chain.executable as Method
            val composerIndex = method.parameterTypes.indexOfFirst { it.name == ComposeToolkit.COMPOSER_CLASS }
            chain.args.getOrNull(composerIndex)?.call("getRecomposeScope")?.let { recomposeScopes.add(it) }
            val outerActive = active
            val outerShape = shape
            depth++
            active = chain.args.firstOrNull() as? Boolean ?: false
            shape = null
            try {
                chain.proceed()
            } finally {
                depth--
                active = outerActive
                shape = outerShape
            }
        }
        if (hooks == 0) return 0
        hooks += HookEnv.findClass(CLIP_KT).hookMatching(Regex("clip")) { chain ->
            if (depth > 0) chain.args.getOrNull(1)?.let { shape = it }
            chain.proceed()
        }
        hooks += HookEnv.findClass(BACKGROUND_KT).hookMatching(Regex("background-.*")) { chain ->
            if (depth <= 0 || chain.args.size != BACKGROUND_ARGS || chain.args[1] !is Long) return@hookMatching chain.proceed()
            chain.proceedWithArgs { args -> apply(args) }
        }
        return hooks
    }

    fun refresh() {
        mainHandler.post { recomposeScopes.toList().forEach { it.call("invalidateForResult", null) } }
    }

    private fun apply(args: Array<Any?>) {
        if (!GlassConfig.brightnessActive) return
        val buttonShape = shape ?: args[2] ?: return
        val modifier = args[0] ?: return
        val argb = ComposeToolkit.toArgb(args[1] as Long) ?: return
        val tint = if (active) GlassConfig.activeBrightnessTint else GlassConfig.brightnessTint
        val alpha = (OPAQUE * tint).roundToInt().coerceIn(0, OPAQUE)
        // rimOnly：保留原生底色，靠系统自己的模糊做背景
        if (!GlassMode.rimOnly) {
            args[1] = ComposeToolkit.colorOf(ColorUtils.setAlphaComponent(argb, alpha))
        }
        val drawer = ComposeModifiers.proxy(TAG_GLASS) { drawScope -> draw(drawScope, buttonShape) } ?: return
        ComposeModifiers.drawBehind(modifier, drawer)?.let { args[0] = it }
    }

    private fun draw(drawScope: Any, buttonShape: Any) {
        if (!GlassConfig.brightnessActive) return
        val surface = GlassConfig.surface(PrefKeys.BRIGHTNESS)
        Guard.run(TAG_GLASS, Unit) {
            ComposeLiquidGlass.draw(drawScope, buttonShape, surface.blurRadiusPx, 0, surface.style)
        }
    }
}
