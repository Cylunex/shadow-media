package com.shadow.media

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.shadow.media.ui.theme.ShadowMediaTheme

class MainActivity : ComponentActivity() {
    internal val pipPlayback = PictureInPicturePlayback(::refreshPictureInPicture)
    private var autoEnterConfigured = false
    var inPictureInPicture by androidx.compose.runtime.mutableStateOf(false)
        private set

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPictureInPicture = isInPictureInPictureMode
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as ShadowMediaApplication).container
        if (savedInstanceState == null || intent?.data?.localMediaLink() == null) container.handoffInbox.offer(intent?.data)
        setContent {
            ShadowMediaTheme {
                val viewModel: MainViewModel = viewModel(factory = MainViewModel.factory(container))
                ShadowMediaRoot(viewModel, container)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        (application as ShadowMediaApplication).container.handoffInbox.offer(intent.data)
    }

    private fun supportsPictureInPicture(): Boolean =
        !isFinishing && !isDestroyed &&
            resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK != Configuration.UI_MODE_TYPE_TELEVISION &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun pipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9))
        val bounds = pipPlayback.bounds
        if (bounds != null) {
            builder.setSourceRectHint(Rect(bounds.left, bounds.top, bounds.right, bounds.bottom))
        } else {
            val visible = Rect()
            if (window.decorView.getGlobalVisibleRect(visible)) builder.setSourceRectHint(visible)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(pipPlayback.playing)
        return builder.build()
    }

    private fun refreshPictureInPicture() {
        if (!supportsPictureInPicture()) return
        autoEnterConfigured = runCatching { setPictureInPictureParams(pipParams()) }.isSuccess &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    }

    internal fun enterVideoPictureInPicture() {
        if (supportsPictureInPicture() && !isInPictureInPictureMode) {
            // System policy may revoke PiP access between the feature check and entry.
            runCatching { enterPictureInPictureMode(pipParams()) }.getOrDefault(false)
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (pipPlayback.playing && !autoEnterConfigured) enterVideoPictureInPicture()
    }
}
