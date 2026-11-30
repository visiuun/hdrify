package dev.vis.hdr.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ColorLens
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Gavel
import androidx.compose.material.icons.rounded.HdrOn
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Update
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.vis.hdr.BuildConfig
import dev.vis.hdr.data.Accent
import dev.vis.hdr.data.ThemeMode
import dev.vis.hdr.data.UpdateManager
import dev.vis.hdr.data.Updater
import dev.vis.hdr.ui.components.ConnectedChoice
import dev.vis.hdr.ui.components.SettingsAction
import dev.vis.hdr.ui.components.SettingsBlock
import dev.vis.hdr.ui.components.SettingsGroup
import dev.vis.hdr.ui.components.SettingsSwitch
import dev.vis.hdr.ui.components.SubScreen
import dev.vis.hdr.video.Quality

@Composable
fun SettingsScreen(vm: HdrViewModel) {
    val s by vm.settings.collectAsStateWithLifecycle()
    val support by vm.support.collectAsStateWithLifecycle()
    val updates by UpdateManager.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    SubScreen("Settings", onBack = null) { m ->
        item {
            SettingsGroup("Converting", m) {
                SettingsBlock("Default quality", "Higher keeps more detail and makes bigger files", Icons.Rounded.Videocam, MaterialShapes.Cookie9Sided, 0, 3) {
                    ConnectedChoice(Quality.entries, s.quality, { it.label }, { q -> vm.updateSettings { it.copy(quality = q) } }, Modifier.fillMaxWidth())
                }
                SettingsSwitch("Keep the sound", "Copies the original audio track as it is", Icons.Rounded.MusicNote, MaterialShapes.Clover4Leaf, 1, 3, s.keepAudio) { v ->
                    vm.updateSettings { it.copy(keepAudio = v) }
                }
                SettingsSwitch("HDR preview", "Show real HDR highlights in the preview on screens that support it", Icons.Rounded.HdrOn, MaterialShapes.Sunny, 2, 3, s.hdrPreview) { v ->
                    vm.updateSettings { it.copy(hdrPreview = v) }
                }
            }
        }
        item {
            val dyn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            val accents = Accent.entries.filter { dyn || it != Accent.WALLPAPER }
            SettingsGroup("Look & feel", m) {
                SettingsBlock("Theme", null, Icons.Rounded.Palette, MaterialShapes.Sunny, 0, 3) {
                    ConnectedChoice(ThemeMode.entries, s.theme, { it.name.lowercase().replaceFirstChar(Char::uppercase) }, { v -> vm.updateSettings { it.copy(theme = v) } }, Modifier.fillMaxWidth())
                }
                SettingsBlock("Accent colour", s.accent.label, Icons.Rounded.ColorLens, MaterialShapes.Clover4Leaf, 1, 3) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        accents.forEach { a -> AccentSwatch(a, a == s.accent) { vm.updateSettings { it.copy(accent = a) } } }
                    }
                }
                SettingsSwitch("OLED black", "Pure black backgrounds in dark mode", Icons.Rounded.DarkMode, MaterialShapes.Cookie12Sided, 2, 3, s.oled) { v ->
                    vm.updateSettings { it.copy(oled = v) }
                }
            }
        }
        item {
            SettingsGroup("This phone", m) {
                SettingsAction("GPU", support.gpu.ifBlank { "Checking…" }, Icons.Rounded.Memory, MaterialShapes.Cookie6Sided, 0, 2, onClick = null)
                SettingsAction(
                    "HDR video encoder",
                    support.encoder ?: if (support.checked) "None found" else "Checking…",
                    Icons.Rounded.Videocam, MaterialShapes.Gem, 1, 2, onClick = null,
                )
            }
        }
        item {
            SettingsGroup("Updates", m) {
                SettingsSwitch("Check automatically", "Looks for new releases on GitHub when the app starts", Icons.Rounded.Update, MaterialShapes.Cookie7Sided, 0, 2, s.autoUpdate) { v ->
                    vm.updateSettings { it.copy(autoUpdate = v) }
                }
                SettingsAction(
                    "Check for updates",
                    when {
                        updates.checking -> "Checking…"
                        updates.message != null -> updates.message
                        else -> "You have ${Updater.currentVersion}"
                    },
                    Icons.Rounded.SystemUpdate, MaterialShapes.Arch, 1, 2,
                ) { UpdateManager.check(context) }
            }
        }
        item {
            SettingsGroup("About", m) {
                SettingsAction("HDRify ${BuildConfig.VERSION_NAME}", "Turns videos into HDR10+ and photos into Ultra HDR. Everything runs on this phone.", Icons.Rounded.Info, MaterialShapes.Cookie9Sided, 0, 4, onClick = null)
                SettingsAction(
                    "AI model: HDRTVNet++ (AGCM)",
                    "By Xiangyu Chen, Hoven Li et al. · MIT licence. Runs as GPU shaders.",
                    Icons.Rounded.AutoAwesome, MaterialShapes.Flower, 1, 4, chevron = true,
                ) { openUrl(context, "https://github.com/xiaom233/HDRTVNet-plus") }
                SettingsAction("Source code", "github.com/${Updater.REPO}", Icons.Rounded.Code, MaterialShapes.Clover8Leaf, 2, 4, chevron = true) {
                    openUrl(context, Updater.REPO_URL)
                }
                SettingsAction("Licence", "CC BY-NC 4.0 · Google Sans Flex under the SIL Open Font License", Icons.Rounded.Gavel, MaterialShapes.Pentagon, 3, 4, chevron = true) {
                    openUrl(context, "${Updater.REPO_URL}/blob/main/LICENSE")
                }
            }
        }
    }
}

@Composable
private fun AccentSwatch(accent: Accent, selected: Boolean, onClick: () -> Unit) {
    val fill = if (accent == Accent.WALLPAPER) Brush.sweepGradient(listOf(Color(0xFFE0457B), Color(0xFFF0A824), Color(0xFF2E9E5B), Color(0xFF3F7FD9), Color(0xFF8E5BD9), Color(0xFFE0457B)))
    else SolidColor(Color(accent.seed))
    Box(
        Modifier
            .size(44.dp)
            .clip(MaterialShapes.Cookie9Sided.toShape())
            .background(fill)
            .clickable(onClickLabel = accent.label, onClick = onClick)
            .semantics { contentDescription = accent.label; this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        if (selected) Icon(Icons.Rounded.Check, null, tint = Color.White, modifier = Modifier.size(22.dp))
    }
}
