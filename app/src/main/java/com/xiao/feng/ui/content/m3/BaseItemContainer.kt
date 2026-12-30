// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 InstallerX Revived contributors
package com.xiao.feng.ui.content.m3

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip

/**
 * 行底色是否已由外层 Glasmio 玻璃卡片提供。为 true 时行内不再画不透明背景,
 * 否则会把玻璃材质整个盖住。
 */
val LocalGlasmioGroupedRow = staticCompositionLocalOf { false }

@Composable
fun BaseItemContainer(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    // Read the dynamic shape from the SegmentedColumn environment
    val baseShape = LocalSegmentedItemShape.current
    val backgroundColor = liquidGlassSurfaceColor()
    val glassRow = LocalGlasmioGroupedRow.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (glassRow) Modifier
                else Modifier.clip(baseShape).background(backgroundColor)
            ),
    ) {
        content()
    }
}
