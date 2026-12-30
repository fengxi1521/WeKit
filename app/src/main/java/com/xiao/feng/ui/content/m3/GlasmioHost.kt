// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 XiaoFeng contributors
package com.xiao.feng.ui.content.m3

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import io.github.neoruaa.glasmio.core.GlasmioTheme
import io.github.neoruaa.glasmio.glass.GlasmioBackdropHost

/**
 * 当前 composition 是否处在 Glasmio 玻璃宿主内部。
 *
 * Glasmio 的材质要在祖先里找到 backdrop host, 找不到就会崩。模块里大量功能设置弹窗是
 * 独立 window 的 Dialog, 天然不在宿主树里; 所以每个组件都必须先读这个标记, 决定用
 * Glasmio 实现还是回退 Material 3。
 */
val LocalGlasmioAvailable = staticCompositionLocalOf { false }

/** 建立玻璃宿主, 并把内部标记为「可以使用 Glasmio 组件」。 */
@Composable
fun XiaoFengGlasmioHost(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    GlasmioTheme {
        val colors = GlasmioTheme.colors
        GlasmioBackdropHost(
            modifier = modifier.fillMaxSize(),
            sampledContent = {
                Box(Modifier.fillMaxSize().background(colors.groupedBackground))
            },
            overlayContent = {
                CompositionLocalProvider(LocalGlasmioAvailable provides true) {
                    content()
                }
            },
        )
    }
}
