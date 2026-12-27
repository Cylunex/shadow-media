package com.shadow.media

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun Context.hasLocalNetworkAccess() = Build.VERSION.SDK_INT < 37 ||
    checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

/** Classify explicit LAN addresses without DNS requests while typing. */
internal fun isLocalServer(address: String): Boolean {
    val value = address.trim()
    val url = if ("://" in value) value else "http://$value"
    val host = url.toHttpUrlOrNull()?.host?.trimEnd('.') ?: return false
    if (host == "localhost" || host == "::1" || host == "::") return false
    if (':' in host) {
        val prefix = host.substringBefore(':').toIntOrNull(16) ?: return false
        return prefix in 0xfc00..0xfdff || prefix in 0xfe80..0xfebf
    }
    if (host.endsWith(".local") || '.' !in host) return true
    val parts = host.split('.')
    if (parts.size != 4 || parts.any { (it.toIntOrNull() ?: -1) !in 0..255 }) return false
    val first = parts[0].toInt()
    val second = parts[1].toInt()
    return first == 10 || (first == 172 && second in 16..31) ||
        (first == 192 && second == 168) || (first == 169 && second == 254)
}

@Composable
internal fun localNetworkGranted(): Boolean {
    val context = LocalContext.current
    var granted by remember(context) { mutableStateOf(context.hasLocalNetworkAccess()) }
    LifecycleResumeEffect(context) {
        granted = context.hasLocalNetworkAccess()
        onPauseOrDispose {}
    }
    return granted
}

@Composable
internal fun LocalNetworkRequest(modifier: Modifier = Modifier) {
    if (Build.VERSION.SDK_INT < 37) return
    val context = LocalContext.current
    var denied by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { denied = !it }
    Column(modifier) {
        Text("访问家中服务器、发现设备和投屏需要局域网权限。", style = MaterialTheme.typography.bodySmall)
        Row {
            TextButton(onClick = { launcher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK) }) {
                Text("允许访问局域网")
            }
            if (denied) {
                val settings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
                TextButton(onClick = { context.startActivity(settings) }) { Text("应用设置") }
            }
        }
    }
}
