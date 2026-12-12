package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shadow.media.model.UnifiedMediaItem
import org.json.JSONObject

@Composable
internal fun MdcActorCard(person: MdcPerson, loader: MdcImageLoader?, open: () -> Unit) {
    Card(onClick = open) {
        if (loader != null) MdcArtwork(person.imageUrl, person.name, loader,
            Modifier.fillMaxWidth().aspectRatio(.86f), "暂无头像")
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(person.displayName, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            if (person.aliases.isNotEmpty()) Text(person.aliases.joinToString(" / "), maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            Text("${person.workCount} 部作品", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun MdcActorHeader(
    profile: JSONObject, portrait: String, loader: MdcImageLoader?, filters: MdcFilters, change: (MdcFilters) -> Unit,
) {
    val name = profile.optString("name")
    val aliases = profile.optJSONArray("aliases")
    val years = profile.optJSONArray("years")
    val bio = profile.optString("biography").takeUnless { it == "null" }.orEmpty()
    var expanded by rememberSaveable(filters.actor) { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (loader != null) MdcArtwork(portrait, name, loader, Modifier.width(90.dp).aspectRatio(.8f), "暂无头像")
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(name, style = MaterialTheme.typography.titleLarge)
            if (aliases != null && aliases.length() > 0) Text((0 until aliases.length()).joinToString(" / ") {
                aliases.optString(it)
            }, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            val summary = listOfNotNull(profile.optJSONArray("work_ids")?.let { "${it.length()} 部作品" },
                years?.takeIf { it.length() > 0 }?.let {
                    if (it.length() == 1) it.optString(0) else "${it.optString(it.length() - 1)}–${it.optString(0)}"
                }).joinToString(" · ")
            if (summary.isNotBlank()) Text(summary, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
    }
    if (bio.isNotBlank()) Text(bio, maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
    if (bio.isNotBlank() || (aliases?.length() ?: 0) > 0) {
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起演员资料" else "完整演员资料") }
    }
    MdcOptions("常合作演员 · 共同出演", remember(profile) { profile.choices("collaborators") }, filters.otherActors.keys) {
        change(filters.collaboration(it.id, it.name))
    }
    MdcOptions("合作机构", remember(profile) { profile.choices("organizations") }, setOf(filters.studio)) {
        change(filters.copy(studio = if (filters.studio == it.id) "" else it.id))
    }
    MdcOptions("参演系列", remember(profile) { profile.choices("series") }, setOf(filters.series)) {
        change(filters.copy(series = if (filters.series == it.id) "" else it.id))
    }
}

internal fun UnifiedMediaItem.mdcRatingLabel(): String? {
    val score = rating ?: return null
    val scale = ratingMax?.takeIf { it >= score && it > 0 } ?: return score.toString()
    return "$score/" + scale.toString().removeSuffix(".0")
}

@Composable
internal fun MdcCatalogCard(work: UnifiedMediaItem, loader: MdcImageLoader?, list: Boolean, open: () -> Unit) {
    val poster: @Composable (Modifier) -> Unit = { modifier ->
        if (loader != null) MdcArtwork(work.posterUrl, work.title, loader, modifier.aspectRatio(.75f))
    }
    val summary: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(work.title, maxLines = if (list) 3 else 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            if (!work.subtitle.isNullOrBlank()) Text(work.subtitle.orEmpty(), maxLines = if (list) 2 else 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            val facts = listOfNotNull(work.year?.toString(), work.durationMs?.takeIf { it > 0 }?.let {
                "${(it / 60_000L).coerceAtLeast(1L)} 分钟"
            }, work.mdcRatingLabel()?.let { "★ $it" })
            if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary)
        }
    }
    Card(onClick = open, modifier = Modifier.fillMaxWidth()) {
        if (list) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            poster(Modifier.width(88.dp))
            summary(Modifier.weight(1f))
        } else {
            poster(Modifier.fillMaxWidth())
            summary(Modifier.fillMaxWidth())
        }
    }
}
