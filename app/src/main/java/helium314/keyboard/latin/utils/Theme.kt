// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.utils

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.text.font.FontWeight
import helium314.keyboard.latin.R

@Composable
fun Theme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val material3 = Typography()
    // SedaType / TipsTopNetwork brand tokens (exact, both themes)
    val colorScheme = if (dark) darkColorScheme(
        primary = androidx.compose.ui.graphics.Color(0xFF2196F3),
        onPrimary = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
        background = androidx.compose.ui.graphics.Color(0xFF0B1220),
        onBackground = androidx.compose.ui.graphics.Color(0xFFE8EEF7),
        surface = androidx.compose.ui.graphics.Color(0xFF131C2E),
        onSurface = androidx.compose.ui.graphics.Color(0xFFE8EEF7),
        surfaceVariant = androidx.compose.ui.graphics.Color(0xFF1B2438),
        onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFF8CA3BF),
        error = androidx.compose.ui.graphics.Color(0xFFFF3344),
    ) else lightColorScheme(
        primary = androidx.compose.ui.graphics.Color(0xFF2196F3),
        onPrimary = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
        background = androidx.compose.ui.graphics.Color(0xFFF6F8FB),
        onBackground = androidx.compose.ui.graphics.Color(0xFF0E1A2B),
        surface = androidx.compose.ui.graphics.Color(0xFFFFFFFF),
        onSurface = androidx.compose.ui.graphics.Color(0xFF0E1A2B),
        surfaceVariant = androidx.compose.ui.graphics.Color(0xFFE3EAF3),
        onSurfaceVariant = androidx.compose.ui.graphics.Color(0xFF5B718C),
        error = androidx.compose.ui.graphics.Color(0xFFFF3344),
    )
    MaterialTheme(
        colorScheme = colorScheme,
        typography = Typography(
            titleLarge = material3.titleLarge.copy(fontWeight = FontWeight.Bold),
            titleMedium = material3.titleMedium.copy(fontWeight = FontWeight.Bold),
            titleSmall = material3.titleSmall.copy(fontWeight = FontWeight.Bold)
        ),
        //shapes = Shapes(),
        content = content
    )
}

const val previewDark = true
