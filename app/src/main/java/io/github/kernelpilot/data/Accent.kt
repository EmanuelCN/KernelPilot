package io.github.kernelpilot.data

import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.annotation.StyleRes
import io.github.kernelpilot.R

internal enum class Accent(
    val id: String,
    @StringRes val label: Int,
    @ColorRes val swatch: Int,
    @DrawableRes val icon: Int,
    @StyleRes val splashTheme: Int,
) {
    ORIGINAL("original", R.string.accent_original_name, R.color.accent_original, R.mipmap.ic_launcher, R.style.Theme_KernelPilot_Splash_original),
    BLUE("blue", R.string.accent_blue_name, R.color.accent_blue, R.mipmap.ic_launcher_blue, R.style.Theme_KernelPilot_Splash_blue),
    CYAN("cyan", R.string.accent_cyan_name, R.color.accent_cyan, R.mipmap.ic_launcher_cyan, R.style.Theme_KernelPilot_Splash_cyan),
    PURPLE("purple", R.string.accent_purple_name, R.color.accent_purple, R.mipmap.ic_launcher_purple, R.style.Theme_KernelPilot_Splash_purple),
    PINK("pink", R.string.accent_pink_name, R.color.accent_pink, R.mipmap.ic_launcher_pink, R.style.Theme_KernelPilot_Splash_pink),
    RED("red", R.string.accent_red_name, R.color.accent_red, R.mipmap.ic_launcher_red, R.style.Theme_KernelPilot_Splash_red),
    ORANGE("orange", R.string.accent_orange_name, R.color.accent_orange, R.mipmap.ic_launcher_orange, R.style.Theme_KernelPilot_Splash_orange),
    AMBER("amber", R.string.accent_amber_name, R.color.accent_amber, R.mipmap.ic_launcher_amber, R.style.Theme_KernelPilot_Splash_amber),
    GREEN("green", R.string.accent_green_name, R.color.accent_green, R.mipmap.ic_launcher_green, R.style.Theme_KernelPilot_Splash_green),
    NEUTRAL("neutral", R.string.accent_neutral_name, R.color.accent_neutral, R.mipmap.ic_launcher_neutral, R.style.Theme_KernelPilot_Splash_neutral),
    GRAPHITE("graphite", R.string.accent_graphite_name, R.color.accent_graphite, R.mipmap.ic_launcher_graphite, R.style.Theme_KernelPilot_Splash_graphite);

    companion object {
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: ORIGINAL
    }
}
