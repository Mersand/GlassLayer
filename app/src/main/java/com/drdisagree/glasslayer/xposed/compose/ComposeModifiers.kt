package com.drdisagree.glasslayer.xposed.compose

import com.drdisagree.glasslayer.xposed.glass.GlassMode
import com.drdisagree.glasslayer.xposed.hook.call
import java.lang.reflect.Method

object ComposeModifiers {

    private val drawBehindMethod: Method? by lazy {
        ComposeToolkit.modifierFunction(ComposeToolkit.DRAW_MODIFIER_CLASS, "drawBehind")
    }

    private val drawWithContentMethod: Method? by lazy {
        ComposeToolkit.modifierFunction(ComposeToolkit.DRAW_MODIFIER_CLASS, "drawWithContent")
    }

    fun proxy(name: String, onDraw: (Any) -> Unit): Any? =
        ComposeToolkit.function1(name) { drawScope -> onDraw(drawScope!!) }

    fun contentProxy(name: String, onDraw: (Any) -> Unit): Any? =
        ComposeToolkit.function1(
            name,
            fallback = { drawScope -> drawScope?.call("drawContent") }
        ) { drawScope -> onDraw(drawScope!!) }

    fun drawBehind(modifier: Any, drawer: Any): Any? = try {
        if (GlassMode.rimOnly) {
            // rimOnly：原生底色会遮住画在底下的 rim，改为先画内容再画 rim
            val wrapped = ComposeToolkit.function1(
                "rim.afterContent",
                fallback = { drawScope ->
                    drawScope?.call("drawContent")
                    drawScope?.let { drawCallable(drawer, it) }
                }
            ) { drawScope ->
                drawScope?.call("drawContent")
                drawCallable(drawer, drawScope!!)
            }
            if (wrapped != null) {
                drawWithContentMethod?.invoke(null, modifier, wrapped)
            } else {
                drawBehindMethod?.invoke(null, modifier, drawer)
            }
        } else {
            drawBehindMethod?.invoke(null, modifier, drawer)
        }
    } catch (_: Throwable) {
        null
    }

    private fun drawCallable(drawer: Any, drawScope: Any): Any? =
        ComposeToolkit.invokeFunction(drawer, drawScope)

    fun drawWithContent(modifier: Any, drawer: Any): Any? = try {
        drawWithContentMethod?.invoke(null, modifier, drawer)
    } catch (_: Throwable) {
        null
    }

    /**
     * rim-only 模式下的 drawBehind 适配。
     *
     * drawBehind 语义是「先画、再画内容」。玻璃模式下画的是内容底下的玻璃层，rim 只是描边。
     * 但 rimOnly 模式下底色是原生的（不透明/半透明），rim 画在底下会被完全遮住。
     * 所以这里改成 drawWithContent：先 drawContent，再画 rim。
     */
    fun drawOver(modifier: Any, onDraw: (Any) -> Unit): Any? {
        val drawer = ComposeToolkit.function1(
            "rim.afterContent",
            fallback = { drawScope -> drawScope?.call("drawContent") }
        ) { drawScope ->
            drawScope?.call("drawContent")
            onDraw(drawScope!!)
        } ?: return null
        return try {
            drawWithContentMethod?.invoke(null, modifier, drawer)
        } catch (_: Throwable) {
            null
        }
    }
}
