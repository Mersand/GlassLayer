package com.drdisagree.glasslayer.xposed.glass

/**
 * 渲染模式开关。由 systemui 的 GlassConfig.reload() 写入，
 * 供 glass 包内部在不引入对 systemui 的反向依赖的前提下判断当前模式。
 *
 * rimOnly = true 时所有表面只绘制 GlassRim 描边高光，不注册 BackdropCapture、
 * 不创建 RenderNode / RuntimeShader / AGSL。
 */
object GlassMode {
    @Volatile
    var rimOnly: Boolean = true
}
