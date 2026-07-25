package com.wangzexiang.quncang.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Immutable
internal data class ArchiverSpacing(
    val compact: Dp = 8.dp,
    val normal: Dp = 16.dp,
    val roomy: Dp = 24.dp,
)

@Immutable
internal data class ArchiverStatusColors(
    val success: Color,
    val warning: Color,
    val blocked: Color,
)

internal val LocalArchiverSpacing = staticCompositionLocalOf { ArchiverSpacing() }
internal val LocalArchiverStatusColors = staticCompositionLocalOf {
    ArchiverStatusColors(Color(0xFF1B6E3A), Color(0xFF8A4B00), Color(0xFFBA1A1A))
}

@Composable
internal fun ArchiverTheme(content: @Composable () -> Unit) {
    MaterialTheme(content = content)
}
