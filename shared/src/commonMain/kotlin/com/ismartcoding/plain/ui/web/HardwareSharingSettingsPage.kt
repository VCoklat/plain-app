package com.ismartcoding.plain.ui.web

import com.ismartcoding.plain.ui.components.TextFieldDialog
import com.ismartcoding.plain.ui.base.VerticalSpace
import com.ismartcoding.plain.platform.media.ScreenMirrorSettings
import com.ismartcoding.plain.lib.screenmirror.ScreenMirrorProfile
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.navigation.NavHostController
import com.ismartcoding.plain.Prefs
import com.ismartcoding.plain.platform.system.Capability
import com.ismartcoding.plain.platform.system.getDeviceCapabilities
import com.ismartcoding.plain.features.web.AccessFeature
import com.ismartcoding.plain.i18n.*
import com.ismartcoding.plain.ui.base.BottomSpace
import com.ismartcoding.plain.ui.base.PCard
import com.ismartcoding.plain.ui.base.PListItem
import com.ismartcoding.plain.ui.base.PScaffold
import com.ismartcoding.plain.ui.base.PTopAppBar
import com.ismartcoding.plain.ui.base.TopSpace
import com.ismartcoding.plain.ui.components.PSwitch
import com.ismartcoding.plain.ui.media.extensions.collectAsStateValue
import com.ismartcoding.plain.ui.state.launchSafe
import com.ismartcoding.plain.ui.theme.PlainTheme
import com.ismartcoding.plain.ui.tools.HematText
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HardwareSharingSettingsPage(navController: NavHostController) {
    val state = remember { AccessSettingsState() }
    val scope = rememberCoroutineScope()
    val access = Prefs.apiAccessFeatures.collectAsStateValue()
    val capabilities = getDeviceCapabilities()

    PScaffold(topBar = {
        PTopAppBar(
            onNavigateBack = { navController.navigateUp() },
            title = stringResource(Res.string.hardware_sharing),
        )
    }) { paddingValues ->
        LazyColumn(modifier = Modifier.padding(top = paddingValues.calculateTopPadding())) {
            item {
                TopSpace()
                PCard(modifier = Modifier.padding(horizontal = PlainTheme.PAGE_HORIZONTAL_MARGIN)) {
                    for (feature in AccessFeature.hardware) {
                        if (Capability.valueOf(feature.name) !in capabilities) continue
                        val enabled = feature in access
                        val toggle = { scope.launchSafe { state.setEnabled(setOf(feature), !enabled) }; Unit }
                        val description = when (feature) {
                            AccessFeature.HARDWARE_MICROPHONE -> Res.string.hardware_microphone_description
                            AccessFeature.HARDWARE_CAMERA -> Res.string.hardware_camera_description
                            else -> Res.string.hardware_speaker_access_description
                        }
                        PListItem(
                            modifier = Modifier.clickable(enabled = !state.busy, onClick = toggle),
                            title = feature.getText(),
                            subtitle = stringResource(description),
                            showMore = false,
                        ) {
                            PSwitch(checked = enabled, enabled = !state.busy, onCheckedChange = { toggle() })
                        }
                    }
                }
            }
            if (Capability.SCREEN_MIRROR in capabilities) item { ScreenMirrorFpsCard() }
            item { BottomSpace(paddingValues) }
        }
    }
}

@Composable
private fun ScreenMirrorFpsCard() {
    val fps = ScreenMirrorSettings.fps.collectAsStateValue()
    var editing by remember { mutableStateOf(false) }
    val automatic = HematText.fpsAutomatic
    VerticalSpace(dp = 16.dp)
    PCard(modifier = Modifier.padding(horizontal = PlainTheme.PAGE_HORIZONTAL_MARGIN)) {
        PListItem(
            modifier = Modifier.clickable { editing = true },
            title = HematText.fps,
            subtitle = HematText.fpsDescription,
            value = if (fps == 0) automatic else "$fps fps",
            showMore = true,
        )
        val superSaver = ScreenMirrorSettings.superSaver.collectAsStateValue()
        PListItem(
            modifier = Modifier.clickable { ScreenMirrorSettings.setSuperSaver(!superSaver) },
            title = HematText.superSaver,
            subtitle = HematText.superSaverDescription,
            action = { PSwitch(checked = superSaver, onCheckedChange = { ScreenMirrorSettings.setSuperSaver(it) }) },
        )
        val ultra = ScreenMirrorSettings.ultra.collectAsStateValue()
        PListItem(
            modifier = Modifier.clickable { ScreenMirrorSettings.setUltra(!ultra) },
            title = HematText.ultra,
            subtitle = HematText.ultraDescription,
            action = { PSwitch(checked = ultra, onCheckedChange = { ScreenMirrorSettings.setUltra(it) }) },
        )
        val screenOff = ScreenMirrorSettings.screenOff.collectAsStateValue()
        PListItem(
            modifier = Modifier.clickable { ScreenMirrorSettings.setScreenOff(!screenOff) },
            title = HematText.screenOff,
            subtitle = HematText.screenOffDescription,
            action = { PSwitch(checked = screenOff, onCheckedChange = { ScreenMirrorSettings.setScreenOff(it) }) },
        )
        val followMotion = ScreenMirrorSettings.followMotion.collectAsStateValue()
        PListItem(
            modifier = Modifier.clickable { ScreenMirrorSettings.setFollowMotion(!followMotion) },
            title = HematText.followMotion,
            subtitle = HematText.followMotionDescription,
            action = { PSwitch(checked = followMotion, onCheckedChange = { ScreenMirrorSettings.setFollowMotion(it) }) },
        )
        val restDiscovery = ScreenMirrorSettings.restDiscovery.collectAsStateValue()
        PListItem(
            modifier = Modifier.clickable { ScreenMirrorSettings.setRestDiscovery(!restDiscovery) },
            title = HematText.restDiscovery,
            subtitle = HematText.restDiscoveryDescription,
            action = { PSwitch(checked = restDiscovery, onCheckedChange = { ScreenMirrorSettings.setRestDiscovery(it) }) },
        )
        PListItem(title = HematText.pinch, subtitle = HematText.pinchDescription)
    }
    if (editing) TextFieldDialog(
        title = HematText.fps,
        description = HematText.fpsInput,
        value = if (fps == 0) "" else fps.toString(),
        placeholder = automatic,
        allowEmpty = true,
        validator = { text -> text.isBlank() || text.trim().toIntOrNull()?.let { it == 0 || it in ScreenMirrorProfile.MIN_FPS..ScreenMirrorProfile.MAX_FPS } == true },
        validationErrorText = HematText.fpsInput,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        onDismissRequest = { editing = false },
        onConfirm = {
            ScreenMirrorSettings.setFps(it.trim().toIntOrNull() ?: 0)
            editing = false
        },
    )
}
