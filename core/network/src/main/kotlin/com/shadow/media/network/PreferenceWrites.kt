package com.shadow.media.network

import android.annotation.SuppressLint
import android.content.SharedPreferences
import androidx.annotation.CheckResult

/** KTX edit(commit = true) returns Unit. These callers must detect failed commits. */
@SuppressLint("UseKtx")
@CheckResult
inline fun SharedPreferences.commitChanges(update: SharedPreferences.Editor.() -> Unit): Boolean {
    val editor = edit()
    editor.update()
    return editor.commit()
}
