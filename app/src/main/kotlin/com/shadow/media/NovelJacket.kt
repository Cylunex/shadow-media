package com.shadow.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage

internal data class NovelJacket(val art: Int, val paper: Color, val ink: Color, val vertical: Boolean = false)

// Same ordering and Unicode code-point hash as Shadow Novel's app/web/js/cover.js.
private val jackets = listOf(
    NovelJacket(R.drawable.novel_stars, Color(0xff173453), Color(0xfffff5dd)),
    NovelJacket(R.drawable.novel_snow, Color(0xfff8f1df), Color(0xff1a283c)),
    NovelJacket(R.drawable.novel_mist, Color(0xffdce9e5), Color(0xff163b3b)),
    NovelJacket(R.drawable.novel_lilac, Color(0xfff5eceb), Color(0xff35284a), true),
    NovelJacket(R.drawable.novel_plum, Color(0xff8d2322), Color(0xffffeab8)),
    NovelJacket(R.drawable.novel_sakura, Color(0xffffeee1), Color(0xff662d3c), true),
    NovelJacket(R.drawable.novel_gold, Color(0xff143e42), Color(0xffffe1ab)),
    NovelJacket(R.drawable.novel_bamboo, Color(0xffe9e0bb), Color(0xff183632), true),
    NovelJacket(R.drawable.novel_jade, Color(0xff092f31), Color(0xfffff0cc)),
    NovelJacket(R.drawable.novel_dusk, Color(0xff97352c), Color(0xfffff2d5)),
    NovelJacket(R.drawable.novel_leaf, Color(0xffffe9b9), Color(0xff6b2920), true),
    NovelJacket(R.drawable.novel_haze, Color(0xff553858), Color(0xfffff5e3)),
)

internal fun novelJacket(title: String): NovelJacket {
    val points = title.trim().ifBlank { "书" }.codePoints().toArray()
    val hash = points.fold(0) { value, point -> value * 31 + point }
    val jacket = jackets[Integer.remainderUnsigned(hash xor (hash ushr 16), jackets.size)]
    return jacket.copy(vertical = jacket.vertical && points.size <= 8 &&
        points.all { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN })
}

@Composable
internal fun NovelFallbackCover(title: String, author: String) {
    val name = title.trim().ifBlank { "书" }
    val jacket = remember(name) { novelJacket(name) }
    // The adjacent title and author are already accessible. Decorative typography stays out of TalkBack.
    BoxWithConstraints(Modifier.fillMaxSize().clearAndSetSemantics {}.background(jacket.paper)) {
        AsyncImage(model = jacket.art, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        val count = name.codePointCount(0, name.length)
        val vertical = jacket.vertical
        val scale = when {
            vertical -> minOf(.13f, .58f / count)
            count <= 3 -> .21f
            count <= 4 -> .18f
            count <= 8 -> .15f
            count <= 12 -> .12f
            else -> .095f
        }
        val size = (maxWidth.value * scale).coerceIn(7f, 32f)
        val width = maxWidth.value
        Column(Modifier.fillMaxWidth().padding(horizontal = maxWidth * .07f).padding(top = maxWidth * .11f),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (vertical) name.codePoints().toArray().joinToString("\n") { String(Character.toChars(it)) } else name,
                modifier = if (vertical) Modifier.background(jacket.paper.copy(alpha = .78f), RoundedCornerShape(3.dp))
                    .padding(horizontal = 2.dp, vertical = 1.dp) else Modifier,
                fontSize = size.sp, lineHeight = (size * 1.15f).sp, color = jacket.ink, fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Serif, textAlign = TextAlign.Center, maxLines = if (vertical) 8 else 2, overflow = TextOverflow.Ellipsis)
            if (!vertical && author.isNotBlank()) Text(author, maxLines = 1, overflow = TextOverflow.Ellipsis,
                fontSize = (width * .075f).coerceIn(8f, 14f).sp, lineHeight = (width * .12f).sp, color = jacket.ink)
        }
    }
}
