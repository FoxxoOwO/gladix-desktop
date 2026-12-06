package dev.gladix.desktop

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.gladix.desktop.core.PrefsSettings
import dev.gladix.desktop.core.ThemePreference
import dev.gladix.desktop.core.platform.AppIdentity
import dev.gladix.desktop.core.platform.WindowChrome
import dev.gladix.desktop.ui.App
import dev.gladix.desktop.ui.AppState
import dev.gladix.desktop.ui.GladixTheme
import dev.gladix.desktop.ui.LocalTypingFocus
import dev.gladix.desktop.ui.TypingFocus
import dev.gladix.desktop.ui.text.Lang
import dev.gladix.desktop.ui.text.UiStrings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

fun main() {
    // Must happen before the first window exists, otherwise the taskbar and the
    // media flyout keep showing "Unknown app".
    AppIdentity.install()
    // The UI language is read before the first composition so the very first
    // frame already renders in the selected language.
    runCatching {
        val stored = PrefsSettings().getStringOrDefault(PrefsSettings.KEY_UI_LANG, Lang.Cs.code)
        UiStrings.load(stored)
    }
    launchUi()
}

private fun launchUi() = application {
    val context = remember { AppContext() }
    var ready by remember { androidx.compose.runtime.mutableStateOf(false) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { runCatching { context.init() } }
        ready = true
    }

    val state = remember { AppState(context) }
    // Set while a text field has the focus, so Space types instead of pausing.
    val typing = remember { TypingFocus() }

    fun shutdown() {
        runCatching { context.player.stop() }
        runCatching { context.player.systemMedia.close() }
        runCatching { context.scope.cancel() }
    }

    // An update only installs itself once this process is gone, so it needs a
    // way to close the window from the settings screen.
    LaunchedEffect(context) {
        context.updates.onExitRequest = {
            shutdown()
            exitApplication()
        }
    }

    Window(
        onKeyEvent = { event ->
            // Window level, not preview: a focused text field gets the key first,
            // but Compose still bubbles the character here, so the fields report
            // their focus and typing never toggles playback.
            event.type == KeyEventType.KeyDown && !typing.active && state.handleShortcut(
                event.key,
                event.isCtrlPressed,
                event.isShiftPressed,
                event.isAltPressed
            )
        },
        onCloseRequest = {
            shutdown()
            // A prepared update is swapped in after the process exits, so the
            // next start is already on the new version.
            runCatching { context.updates.applyOnExit() }
            exitApplication()
        },
        title = "Gladix",
        icon = windowIcon(),
        state = rememberWindowState(width = 1280.dp, height = 820.dp)
    ) {
        window.minimumSize = java.awt.Dimension(980, 620)
        // The native caption is repainted in the app colours; without this the
        // dark UI sits under a light system title bar. It follows the theme, and
        // is re-applied whenever the palette changes.
        val dark = ThemePreference.isDark(state.theme, isSystemInDarkTheme())
        LaunchedEffect(dark) { WindowChrome.applyFrame(window, dark, "Gladix") }
        GladixTheme(useDark = dark) {
            CompositionLocalProvider(LocalTypingFocus provides typing) {
                if (ready) {
                    App(state)
                }
            }
        }
    }
}

/**
 * Window/taskbar icon, read from the PNG that is baked into the jar by
 * `desktop/icons/IconGenerator.java`. Returns null if the resource is missing,
 * so a stripped build still starts.
 */
private fun windowIcon(): Painter? = runCatching {
    val bytes = IconResource::class.java.getResourceAsStream("/icon.png")!!.use { it.readBytes() }
    BitmapPainter(org.jetbrains.skia.Image.makeFromEncoded(bytes).toComposeImageBitmap())
}.getOrNull()

private object IconResource