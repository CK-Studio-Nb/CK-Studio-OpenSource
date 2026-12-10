// Adapted from RikkaHub 2.4.17; SPDX-License-Identifier: AGPL-3.0-only
//
// 【动态效果改造】2026-12
// 原实现是「单个圆点整体忽明忽暗」，信息量太低，看起来像信号不好。
// 现改为 MotionKit 的 WaveDots：三点依次上扬、亮度分层、缩放呼吸。
// 函数签名保持不变，所有既有调用点（消息列表、工具执行、思考中提示）无需改动即生效。
package com.agentpad.workspace.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.agentpad.workspace.ui.motion.WaveDots

/**
 * 加载指示器（三点波浪版）。
 *
 * @param animationDuration 单次波浪周期（毫秒）。传得越小越急。
 * @param size 单点直径；整组宽度约为 size*3 + 间距。
 */
@Preview
@Composable
fun DotLoading(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    animationDuration: Int = 600,
    size: Dp = 16.dp,
) {
    // ⚠ 2026-12-06 瑕疵修复：WaveDots 的整体宽度（3 点 + 2 间距）比原来的
    //   单个圆点宽，直接替换会让调用处的布局轻微位移。这里用固定 size 的 Box 包住，
    //   外部测量结果与旧版完全一致。
    androidx.compose.foundation.layout.Box(
        modifier = modifier.size(size),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        WaveDots(
            color = color,
            size = size * 0.36f,
            periodMillis = (animationDuration * 2).coerceIn(360, 2600),
            spacing = size * 0.16f,
        )
    }
}