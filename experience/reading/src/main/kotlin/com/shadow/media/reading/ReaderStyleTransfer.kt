package com.shadow.media.reading

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*
import org.json.JSONObject

/** Deliberately independent of the keys in SharedPreferences. No book, account or device fields. */
private fun ReaderSettings.portable() = JSONObject().put("schema", 1)
    .put("size", fontSize.toDouble()).put("line", lineHeight.toDouble())
    .put("spacing", paragraphSpacing.toDouble()).put("tracking", letterSpacing.toDouble())
    .put("margin", margins.toDouble()).put("vertical", verticalMargins.toDouble())
    .put("font", font.name).put("bold", bold).put("indent", indent).put("indentSize", indentSize)
    .put("justify", justify).put("width", comfortableWidth).put("title", showChapterTitle)
    .put("titleSize", titleScale.toDouble()).put("titleSpacing", titleSpacing.toDouble())
    .put("alignment", titleAlignment.name).put("paper", paper.name).put("mode", pageMode.name)
    .put("texture", paperTexture.toDouble()).put("custom", customFontId.isNotEmpty())

private fun ReaderSettings.withStyle(data: JSONObject): ReaderSettings {
    val template = portable()
    require(data.opt("schema") == 1 && data.length() == template.length())
    template.keys().forEach { key ->
        val value = data.get(key)
        when (template.get(key)) {
            is Number -> require(value is Number && value.toDouble().isFinite())
            is Boolean -> require(value is Boolean)
            else -> require(value is String)
        }
    }
    fun number(key: String) = data.getDouble(key).toFloat()
    val next = copy(fontSize = number("size"), lineHeight = number("line"), paragraphSpacing = number("spacing"),
        letterSpacing = number("tracking"), margins = number("margin"), verticalMargins = number("vertical"),
        font = ReaderFont.valueOf(data.getString("font")), bold = data.getBoolean("bold"), indent = data.getBoolean("indent"),
        indentSize = data.getInt("indentSize"), justify = data.getBoolean("justify"), comfortableWidth = data.getBoolean("width"),
        showChapterTitle = data.getBoolean("title"), titleScale = number("titleSize"), titleSpacing = number("titleSpacing"),
        titleAlignment = ReaderTitleAlignment.valueOf(data.getString("alignment")), paper = ReaderPaper.valueOf(data.getString("paper")),
        pageMode = ReaderPageMode.valueOf(data.getString("mode")), paperTexture = number("texture"),
        customFontId = "", customFontName = "")
    require(next == next.normalized().copy(lastDayPaper = next.lastDayPaper) && data.getDouble("indentSize") == next.indentSize.toDouble())
    return next.normalized()
}

@Composable internal fun ReaderStyleTransfer(style: ReaderSettings, update: (ReaderSettings) -> Unit) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<JSONObject?>(null) }
    var previous by remember { mutableStateOf<ReaderSettings?>(null) }
    var payload by remember { mutableStateOf("") }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null && payload.isNotEmpty()) scope.launch {
            try {
                withContext(Dispatchers.IO) { requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(payload.toByteArray()) } }
                message = "已导出排版样式"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "写入样式失败" }
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val data = withContext(Dispatchers.IO) {
                    requireNotNull(resolver.openInputStream(uri)).bufferedReader().use { reader ->
                        val text = StringBuilder()
                        while (true) {
                            val c = reader.read()
                            if (c < 0) break
                            require(text.length < 16384)
                            text.append(c.toChar())
                        }
                        val parser = org.json.JSONTokener(text.toString())
                        val json = parser.nextValue() as JSONObject
                        require(parser.nextClean() == 0.toChar())
                        json
                    }
                }
                style.withStyle(data)
                pending = data
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "文件无效或版本不兼容，原排版已保留" }
        }
    }
    Row {
        TextButton(onClick = { payload = style.portable().toString(2); export.launch("reader-style.json") }) { Text("导出样式") }
        TextButton(onClick = { load.launch(arrayOf("application/json", "text/plain")) }) { Text("导入样式") }
        previous?.let { old ->
            TextButton(onClick = {
                update(style.withStyle(old.portable()).copy(customFontId = old.customFontId, customFontName = old.customFontName,
                    lastDayPaper = old.lastDayPaper))
                previous = null; message = "已恢复原排版"
            }) { Text("撤销") }
        }
    }
    if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
    pending?.let { data ->
        val next = style.withStyle(data)
        val before = style.portable()
        val count = data.keys().asSequence().count { data.opt(it)?.toString() != before.opt(it)?.toString() }
        AlertDialog(onDismissRequest = { pending = null }, title = { Text("应用到当前阅读排版") }, text = {
            Text("共 $count 项差异\n字号 ${style.fontSize}% → ${next.fontSize}%\n行距 ${style.lineHeight} → ${next.lineHeight}\n纸张 ${style.paper.label} → ${next.paper.label}\n翻页 ${style.pageMode.label} → ${next.pageMode.label}\n保留本机亮度、手势和墨水屏设置。自定义字体不随文件传输，将使用内置字体。")
        }, confirmButton = { TextButton(onClick = { previous = style; update(next); pending = null; message = "样式已应用" }) { Text("应用") } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } })
    }
}
