package com.drdisagree.glasslayer.ui.settings

import androidx.annotation.StringRes
import com.drdisagree.glasslayer.R
import com.drdisagree.glasslayer.domain.model.GlassToggle

@StringRes
internal fun optionTitle(option: GlassToggle): Int = when (option) {
    GlassToggle.SWITCH_PRESS -> R.string.option_switch_press
    GlassToggle.BUTTON_PRESS -> R.string.option_button_press
    GlassToggle.CHARGING_RIPPLE -> R.string.option_charging_ripple
    GlassToggle.RIM_ONLY -> R.string.option_rim_only
    GlassToggle.HEADS_UP_BLUR -> R.string.option_heads_up_blur
    else -> R.string.page_enabled
}

@StringRes
internal fun optionSummary(option: GlassToggle): Int = when (option) {
    GlassToggle.SWITCH_PRESS -> R.string.option_switch_press_summary
    GlassToggle.BUTTON_PRESS -> R.string.option_button_press_summary
    GlassToggle.CHARGING_RIPPLE -> R.string.option_charging_ripple_summary
    GlassToggle.RIM_ONLY -> R.string.option_rim_only_summary
    GlassToggle.HEADS_UP_BLUR -> R.string.option_heads_up_blur_summary
    else -> R.string.page_enabled
}
