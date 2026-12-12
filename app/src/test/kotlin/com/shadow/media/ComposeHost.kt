package com.shadow.media

import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** App variants use their own packaged manifest. Keep the Compose host inside Robolectric. */
internal fun createMediaComposeRule() = createAndroidComposeRule<ComponentActivity>().also {
    val app = RuntimeEnvironment.getApplication()
    shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
        applicationInfo = app.applicationInfo
        packageName = app.packageName
        name = ComponentActivity::class.java.name
        theme = android.R.style.Theme_Material_Light_NoActionBar
        exported = true
    })
}
