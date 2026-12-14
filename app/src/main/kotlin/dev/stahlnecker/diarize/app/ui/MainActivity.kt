package dev.stahlnecker.diarize.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.stahlnecker.diarize.app.service.DiarizeForegroundService

private enum class AppTab(val label: String, val badgeGlyph: String) {
    LIVE("Live", "●"),
    RECORDINGS("Sessions", "☰"),
    SPEAKERS("Speakers", "☺"),
    SETUP("Setup", "⚙"),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiarizeForegroundService.loadInitialOrigins(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    DiarizeAppShell()
                }
            }
        }
    }
}

@Composable
private fun DiarizeAppShell() {
    val ctx = LocalContext.current
    val state by DiarizeForegroundService.uiState.collectAsState()
    val modelState by remember { DiarizeForegroundService.sharedModelManager(ctx).state }.collectAsState()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.LIVE) }

    LaunchedEffect(Unit) {
        DiarizeForegroundService.loadInitialOrigins(ctx)
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val wide = maxWidth >= 680.dp

        if (wide) {
            // Samsung DeX / Tablet NavigationRail shell
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail {
                    AppTab.entries.forEach { tab ->
                        NavigationRailItem(
                            selected = currentTab == tab,
                            onClick = { currentTab = tab },
                            icon = {
                                TabIcon(tab = tab, isRecording = state.isRecording, count = when (tab) {
                                    AppTab.RECORDINGS -> state.recordingCount
                                    AppTab.SPEAKERS -> state.speakerCount
                                    else -> 0
                                })
                            },
                            label = { Text(tab.label) },
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    TabContent(
                        tab = currentTab,
                        state = state,
                        modelState = modelState,
                        wide = true,
                        ctx = ctx,
                        onJumpToSetup = { currentTab = AppTab.SETUP },
                    )
                }
            }
        } else {
            // Phone Portrait Bottom NavigationBar shell
            Scaffold(
                bottomBar = {
                    NavigationBar {
                        AppTab.entries.forEach { tab ->
                            NavigationBarItem(
                                selected = currentTab == tab,
                                onClick = { currentTab = tab },
                                icon = {
                                    TabIcon(tab = tab, isRecording = state.isRecording, count = when (tab) {
                                        AppTab.RECORDINGS -> state.recordingCount
                                        AppTab.SPEAKERS -> state.speakerCount
                                        else -> 0
                                    })
                                },
                                label = { Text(tab.label) },
                            )
                        }
                    }
                },
            ) { padding ->
                Box(modifier = Modifier.fillMaxSize().padding(padding)) {
                    TabContent(
                        tab = currentTab,
                        state = state,
                        modelState = modelState,
                        wide = false,
                        ctx = ctx,
                        onJumpToSetup = { currentTab = AppTab.SETUP },
                    )
                }
            }
        }
    }
}

@Composable
private fun TabIcon(tab: AppTab, isRecording: Boolean, count: Int) {
    if (tab == AppTab.LIVE && isRecording) {
        BadgedBox(badge = { Badge { Text("REC") } }) {
            Text(tab.badgeGlyph)
        }
    } else if (count > 0) {
        BadgedBox(badge = { Badge { Text(count.toString()) } }) {
            Text(tab.badgeGlyph)
        }
    } else {
        Text(tab.badgeGlyph)
    }
}

@Composable
private fun TabContent(
    tab: AppTab,
    state: dev.stahlnecker.diarize.app.service.CompanionUiState,
    modelState: dev.stahlnecker.diarize.app.models.ModelManagerState,
    wide: Boolean,
    ctx: android.content.Context,
    onJumpToSetup: () -> Unit,
) {
    when (tab) {
        AppTab.LIVE -> LiveTab(state = state, modelState = modelState, ctx = ctx, onJumpToSetup = onJumpToSetup)
        AppTab.RECORDINGS -> RecordingsTab(state = state, wide = wide, ctx = ctx)
        AppTab.SPEAKERS -> SpeakersTab(state = state, ctx = ctx)
        AppTab.SETUP -> SetupTab(state = state, modelState = modelState, wide = wide, ctx = ctx)
    }
}
