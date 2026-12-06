package app.navi.sadatv

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Rational
import android.view.Display
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.navi.sadatv.designsystem.SadaTvTheme
import app.navi.sadatv.navigation.TiviNavHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordinates Picture-in-Picture transitions between [MainActivity] and active playback UI.
 */
class PipLifecycleBridge {
    private val _isInPictureInPicture = MutableStateFlow(false)
    val isInPictureInPicture: StateFlow<Boolean> = _isInPictureInPicture.asStateFlow()

    var autoEnterPipProvider: (() -> Rational?)? = null
    var requestPipHandler: ((Rational) -> Boolean)? = null

    fun requestPip(aspectRatio: Rational = Rational(16, 9)): Boolean {
        return requestPipHandler?.invoke(aspectRatio) ?: false
    }

    internal fun onPipModeChanged(inPip: Boolean) {
        _isInPictureInPicture.value = inPip
    }
}

val LocalPipBridge = staticCompositionLocalOf { PipLifecycleBridge() }

class MainActivity : ComponentActivity() {

    val pipBridge = PipLifecycleBridge()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        preferHighRefreshRate()

        val app = application as SadaTvApp
        pipBridge.requestPipHandler = { ratio -> requestPictureInPicture(ratio) }

        setContent {
            val settings by app.appSettings.collectAsStateWithLifecycle()
            val playlists by app.playlists.collectAsStateWithLifecycle()
            val isEngineReady by app.isEngineReady.collectAsStateWithLifecycle()
            val isSystemDark = isSystemInDarkTheme()
            val useDark = isSystemDark || settings.amoledBlack

            LaunchedEffect(useDark, settings.amoledBlack) {
                val barColor = if (settings.amoledBlack) android.graphics.Color.BLACK else android.graphics.Color.TRANSPARENT
                enableEdgeToEdge(
                    statusBarStyle = if (useDark) {
                        SystemBarStyle.dark(barColor)
                    } else {
                        SystemBarStyle.light(barColor, android.graphics.Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (useDark) {
                        SystemBarStyle.dark(barColor)
                    } else {
                        SystemBarStyle.light(barColor, android.graphics.Color.TRANSPARENT)
                    },
                )
            }

            CompositionLocalProvider(LocalPipBridge provides pipBridge) {
                SadaTvTheme(
                    darkTheme = useDark,
                    amoledBlack = settings.amoledBlack,
                ) {
                    TiviNavHost(
                        app = app,
                        hasPlaylists = playlists.isNotEmpty(),
                        isEngineReady = isEngineReady,
                        pipBridge = pipBridge,
                    )
                }
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val aspectRatio = pipBridge.autoEnterPipProvider?.invoke() ?: return
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(aspectRatio)
            .build()
        runCatching { enterPictureInPictureMode(params) }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pipBridge.onPipModeChanged(isInPictureInPictureMode)
        (application as? SadaTvApp)
            ?.runtimeRegistry
            ?.getOrNull(app.navi.sadatv.core.player.PlayerController::class.java)
            ?.setPictureInPicture(isInPictureInPictureMode)
    }

    fun requestPictureInPicture(aspectRatio: Rational = Rational(16, 9)): Boolean {
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(aspectRatio)
            .build()
        return runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
    }

    private fun preferHighRefreshRate() {
        val activeDisplay = display
            ?: getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: return
        val currentMode = activeDisplay.mode
        val preferred = activeDisplay.supportedModes
            .filter {
                it.physicalWidth == currentMode.physicalWidth &&
                    it.physicalHeight == currentMode.physicalHeight
            }
            .maxByOrNull { it.refreshRate }
            ?: return

        if (preferred.modeId != currentMode.modeId && preferred.refreshRate > currentMode.refreshRate) {
            window.attributes = window.attributes.apply {
                preferredDisplayModeId = preferred.modeId
            }
        }
    }
}
