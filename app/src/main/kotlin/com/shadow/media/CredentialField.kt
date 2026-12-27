package com.shadow.media

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.drop

/** Keep credentials in memory only. Read the current text synchronously when submitting. */
@Composable
internal fun CredentialField(
    state: TextFieldState,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: @Composable (() -> Unit)? = null,
    onEdit: (() -> Unit)? = null,
) {
    if (onEdit != null) {
        val notifyEdit by rememberUpdatedState(onEdit)
        LaunchedEffect(state) {
            snapshotFlow { state.text }.drop(1).collect { notifyEdit() }
        }
    }
    OutlinedSecureTextField(
        state = state,
        label = { Text(label) },
        enabled = enabled,
        modifier = modifier,
        leadingIcon = leadingIcon,
        textObfuscationMode = TextObfuscationMode.Hidden,
    )
}
