package dev.vis.hdr.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.vis.hdr.data.UpdateManager
import dev.vis.hdr.gpu.PreviewEngine
import dev.vis.hdr.ui.components.LocalBottomInset
import dev.vis.hdr.ui.components.PillNav
import dev.vis.hdr.ui.components.PillNavHeight
import dev.vis.hdr.ui.components.PillNavItem
import dev.vis.hdr.ui.theme.HdrTheme

@Composable
fun HdrApp(vm: HdrViewModel) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val tab by vm.tab.collectAsStateWithLifecycle()
    val selected by vm.selected.collectAsStateWithLifecycle()
    val updates by UpdateManager.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(Unit) { UpdateManager.checkIfDue(context, settings.autoUpdate) }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it, withDismissAction = true) } }

    // The preview shows real HDR highlights only while the window asks the display for HDR.
    val hdrWindow = settings.hdrPreview && tab == Tab.CONVERT && selected != null
    DisposableEffect(hdrWindow) {
        val window = (context as? Activity)?.window
        window?.colorMode = if (hdrWindow) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
        onDispose { window?.colorMode = ActivityInfo.COLOR_MODE_DEFAULT }
    }
    // How much brighter than SDR white this screen can show (1 on SDR screens or with HDR preview off).
    LaunchedEffect(settings.hdrPreview) {
        val display = (context as? Activity)?.display
        @Suppress("DEPRECATION")
        val peak = display?.takeIf { it.isHdr }?.hdrCapabilities?.desiredMaxLuminance ?: 0f
        vm.setHeadroom(if (settings.hdrPreview && peak > 0f) (peak / PreviewEngine.SDR_WHITE_NITS.toFloat()).coerceIn(1f, 8f) else 1f)
    }

    HdrTheme(settings) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            BackHandler(tab != Tab.CONVERT) { vm.showTab(Tab.CONVERT) }
            BackHandler(tab == Tab.CONVERT && selected != null) { vm.clearSelection() }
            Box(Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalBottomInset provides PillNavHeight + 40.dp) {
                    AnimatedContent(
                        tab,
                        transitionSpec = {
                            val dir = if (targetState.ordinal > initialState.ordinal) 1 else -1
                            (slideInHorizontally { dir * it / 5 } + fadeIn()) togetherWith (slideOutHorizontally { -dir * it / 5 } + fadeOut())
                        },
                        label = "tab",
                    ) { t ->
                        when (t) {
                            Tab.CONVERT -> ConvertScreen(vm)
                            Tab.LIBRARY -> LibraryScreen(vm)
                            Tab.SETTINGS -> SettingsScreen(vm)
                        }
                    }
                }
                AnimatedVisibility(
                    visible = true,
                    modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 14.dp),
                    enter = slideInVertically { it * 2 } + fadeIn(),
                    exit = slideOutVertically { it * 2 } + fadeOut(),
                ) {
                    PillNav(
                        listOf(
                            PillNavItem("Convert", Icons.Rounded.AutoAwesome, tab == Tab.CONVERT) { vm.showTab(Tab.CONVERT) },
                            PillNavItem("Library", Icons.Rounded.PhotoLibrary, tab == Tab.LIBRARY) { vm.showTab(Tab.LIBRARY) },
                            PillNavItem("Settings", Icons.Rounded.Settings, tab == Tab.SETTINGS) { vm.showTab(Tab.SETTINGS) },
                        ),
                    )
                }
                SnackbarHost(
                    snackbar,
                    Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = PillNavHeight + 24.dp),
                )
            }
            UpdateDialog(updates, onUpdate = { UpdateManager.install(context) }, onLater = { UpdateManager.dismiss() })
        }
    }
}
