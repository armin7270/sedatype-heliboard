// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.settings.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import helium314.keyboard.latin.R
import helium314.keyboard.settings.SearchSettingsScreen
import helium314.keyboard.settings.preferences.Preference
import helium314.keyboard.settings.preferences.PreferenceCategory

/**
 * مرکز کنترل صدای من — SedaType control center (stage 1+2 skeleton).
 * Voice layer (tinyasr/Shenava) lands here in stage 3; for now it shows
 * the fixed SedaType rules so Armin can see the state at a glance.
 */
@Composable
fun ControlCenterScreen(
    onClickBack: () -> Unit,
) {
    SearchSettingsScreen(
        onClickBack = onClickBack,
        title = stringResource(R.string.sedatype_control_center),
        settings = emptyList(),
    ) {
        Scaffold(contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)) { innerPadding ->
            Column(
                Modifier.verticalScroll(rememberScrollState()).then(Modifier.padding(innerPadding))
            ) {
                PreferenceCategory(title = stringResource(R.string.sedatype_cc_voice))
                Preference(
                    name = stringResource(R.string.sedatype_cc_voice_status),
                    description = stringResource(R.string.sedatype_cc_voice_status_desc),
                    onClick = { },
                    icon = R.mipmap.ic_launcher_round
                )
                PreferenceCategory(title = stringResource(R.string.sedatype_cc_typing))
                Preference(
                    name = stringResource(R.string.sedatype_cc_latin_digits),
                    description = stringResource(R.string.sedatype_cc_latin_digits_desc),
                    onClick = { },
                )
                Preference(
                    name = stringResource(R.string.sedatype_cc_fa_dict),
                    description = stringResource(R.string.sedatype_cc_fa_dict_desc),
                    onClick = { },
                )
                PreferenceCategory(title = stringResource(R.string.sedatype_cc_brand))
                Preference(
                    name = stringResource(R.string.sedatype_cc_brand_name),
                    description = stringResource(R.string.sedatype_cc_brand_desc),
                    onClick = { },
                    icon = R.mipmap.ic_launcher_round
                )
            }
        }
    }
}
