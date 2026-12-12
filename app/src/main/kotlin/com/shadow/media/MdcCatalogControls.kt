package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject

private val sortNames = linkedMapOf("added" to "最近入库", "newest" to "最新发行", "oldest" to "最早发行",
    "title" to "片名", "code" to "番号", "ranked" to "榜单热度", "random" to "随机")
private val categories = linkedMapOf("Japan" to "JAV", "China" to "国产", "Korea" to "韩国", "Europe" to "欧美", "Other" to "其他")
private val durations = linkedMapOf("under30" to "30 分钟以下", "30to60" to "30–60 分钟", "60to120" to "60–120 分钟",
    "over120" to "120 分钟及以上", "unknown" to "时长待补")
private val gaps = linkedMapOf("any" to "任一资料缺项", "plot" to "缺简介", "cover" to "缺封面记录",
    "tags" to "缺标签", "year" to "缺发行年份", "duration" to "缺时长")

@Composable
internal fun MdcSearchField(value: String, label: String, change: (String) -> Unit, submit: () -> Unit) {
    val focus = LocalFocusManager.current
    val search = { focus.clearFocus(); submit() }
    OutlinedTextField(value, { change(it.take(200)) }, modifier = Modifier.fillMaxWidth(), singleLine = true,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) }, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { search() }),
        leadingIcon = { IconButton(onClick = search) { Icon(Icons.Default.Search, "搜索") } },
        trailingIcon = { if (value.isNotEmpty()) IconButton(onClick = { change("") }) { Icon(Icons.Default.Close, "清空搜索") } })
}

@Composable
internal fun MdcWorkControls(
    filters: MdcFilters, facets: JSONObject, count: Int, total: Int,
    expanded: Boolean, toggle: () -> Unit, change: (MdcFilters) -> Unit, clear: () -> Unit, save: (() -> Unit)? = null,
) {
    var choosing by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("$count / $total 部", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box {
            TextButton(onClick = { choosing = true }) { Text(sortNames[filters.sort].orEmpty() + " ▾") }
            DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                sortNames.forEach { (id, name) ->
                    DropdownMenuItem(text = { Text(name) }, onClick = {
                        choosing = false
                        change(if (id == "random") filters.reshuffle() else filters.copy(sort = id, seed = 0))
                    })
                }
            }
        }
        TextButton(onClick = toggle) { Text(if (expanded) "收起筛选" else "分类与筛选") }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (filters.sort == "random") item { OutlinedButton(onClick = { change(filters.reshuffle()) }) { Text("换一批") } }
        item { FilterChip(filters.status == "all" && filters.wanted == null, {
            change(filters.copy(status = "all", wanted = null))
        }, { Text("全部媒体") }) }
        items(listOf("files" to "有文件", "metadata" to "仅资料")) { (id, name) ->
            FilterChip(filters.status == id, { change(filters.copy(status = if (filters.status == id) "all" else id)) }, { Text(name) })
        }
        item { FilterChip(filters.wanted == true, { change(filters.copy(wanted = if (filters.wanted == true) null else true)) }, { Text("想看") }) }
        items(listOf("emby" to "已关联 Emby", "undownloaded" to "无文件")) { (id, name) ->
            FilterChip(filters.status == id, { change(filters.copy(status = if (filters.status == id) "all" else id)) }, { Text(name) })
        }
        item { FilterChip(filters.wanted == false, { change(filters.copy(wanted = if (filters.wanted == false) null else false)) }, { Text("未标记想看") }) }
    }
    val active = remember(filters, facets) { filters.activeChoices(facets) }
    if (save != null || active.isNotEmpty() || expanded || filters.status != "all" || filters.wanted != null) LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (save != null) item { TextButton(onClick = save) { Text("保存为动态片单") } }
        item { TextButton(onClick = clear) { Text("清除条件") } }
        items(active) { (name, afterRemoval) -> InputChip(true, { change(afterRemoval) }, { Text("$name ×") }) }
    }
}

private fun MdcFilters.activeChoices(facets: JSONObject) = buildList {
    if (actor.isNotBlank()) add(actorName.ifBlank { "当前演员" } to copy(actor = "", actorName = "", actorsAll = actorsAll && otherActors.size > 1))
    otherActors.forEach { (id, name) -> add(name to toggleActor(id, name)) }
    terms.forEach { (field, values) -> values.forEach { (id, name) -> add(name to toggleTerm(field, id, name)) } }
    tags.forEach { (id, name) -> add(name to toggleTag(id, name)) }
    excludeTags.forEach { (id, name) -> add("排除 $name" to toggleTag(id, name, true)) }
    categories[category]?.let { add(it to copy(category = "all")) }
    durations[duration]?.let { add(it to copy(duration = "")) }
    gaps[missing]?.let { add(it to copy(missing = "")) }
    if (year.isNotBlank() || decade.isNotBlank() || unknownYear) {
        val label = when { unknownYear -> "发行年待补"; year.isNotBlank() -> "$year 年"; else -> "$decade 年代" }
        add(label to copy(year = "", decade = "", unknownYear = false))
    }
    if (studio.isNotBlank()) add(facets.label("organizations", studio, "制作机构") to copy(studio = ""))
    if (series.isNotBlank()) add(facets.label("series", series, "系列") to copy(series = ""))
    if (platform.isNotBlank()) add(facets.label("platforms", platform, "发布平台") to copy(platform = ""))
    if (label.isNotBlank()) add(facets.label("labels", label, "厂牌") to copy(label = ""))
}

private fun JSONObject.label(key: String, id: String, fallback: String): String {
    val rows = optJSONArray(key) ?: return fallback
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        if (row.optString("id") == id) return row.optString("name", fallback)
    }
    return fallback
}

internal data class MdcChoice(val id: String, val name: String, val count: Int? = null)
internal fun mdcYears(values: List<MdcChoice>, decade: String): List<MdcChoice> {
    val start = decade.toIntOrNull()
    return values.filter { choice ->
        val year = choice.id.toIntOrNull() ?: return@filter false
        start == null || year in start..start + 9
    }.sortedByDescending { it.id.toInt() }
}

internal fun JSONObject.choices(key: String): List<MdcChoice> {
    val rows = optJSONArray(key) ?: return emptyList()
    return (0 until rows.length()).mapNotNull { i ->
        val row = rows.optJSONObject(i) ?: return@mapNotNull null
        val id = row.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        MdcChoice(id, row.optString("name", id), row.optInt("count"))
    }
}

@Composable
internal fun MdcOptions(title: String, choices: List<MdcChoice>, selected: Set<String>, choose: (MdcChoice) -> Unit) {
    if (choices.isEmpty()) return
    Text(title, style = MaterialTheme.typography.titleSmall)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(choices) { value ->
            FilterChip(value.id in selected, { choose(value) }, { Text(value.name + (value.count?.let { " · $it" } ?: "")) })
        }
    }
}

@Composable
internal fun MdcAdvancedFilters(provider: MdcMediaProvider, filters: MdcFilters, facets: JSONObject, change: (MdcFilters) -> Unit) {
    val groups = remember(facets) {
        (mdcDimensions.keys + listOf("years", "decades", "durations", "organizations", "series", "labels", "platforms"))
            .associateWith(facets::choices)
    }
    fun toggle(current: String, option: MdcChoice) = if (option.id == current) "" else option.id
    MdcOptions("片库分区", categories.map { MdcChoice(it.key, it.value) }, setOf(filters.category)) {
        change(filters.copy(category = if (it.id == filters.category) "all" else it.id))
    }
    val bands = groups["durations"].orEmpty().filter { it.id in durations }
    MdcOptions("时长", bands.ifEmpty { durations.map { MdcChoice(it.key, it.value) } }, setOf(filters.duration)) {
        change(filters.copy(duration = toggle(filters.duration, it)))
    }
    MdcOptions("资料待补", gaps.map { MdcChoice(it.key, it.value) }, setOf(filters.missing)) {
        change(filters.copy(missing = toggle(filters.missing, it)))
    }
    MdcOptions("年代", groups["decades"].orEmpty().filter { it.id != "unknown" }, setOf(filters.decade)) {
        change(filters.copy(decade = toggle(filters.decade, it), year = "", unknownYear = false))
    }
    val allYears = groups["years"].orEmpty()
    val years = mdcYears(allYears, filters.decade) +
        MdcChoice("unknown", "发行年待补", allYears.find { it.id == "unknown" }?.count)
    MdcOptions("发行年份", years, setOf(if (filters.unknownYear) "unknown" else filters.year)) {
        change(filters.copy(year = if (it.id == "unknown") "" else toggle(filters.year, it),
            decade = "", unknownYear = it.id == "unknown" && !filters.unknownYear))
    }
    if (allYears.isEmpty()) {
        var year by remember(filters.year) { mutableStateOf(filters.year) }
        OutlinedTextField(year, { input ->
            year = input.filter(Char::isDigit).take(4)
            if (year.isEmpty() || year.length == 4) change(filters.copy(year = year, decade = "", unknownYear = false))
        }, modifier = Modifier.fillMaxWidth(), label = { Text("输入发行年份") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
    }
    MdcOptions("制作机构", groups["organizations"].orEmpty(), setOf(filters.studio)) { change(filters.copy(studio = toggle(filters.studio, it))) }
    MdcOptions("作品系列", groups["series"].orEmpty(), setOf(filters.series)) { change(filters.copy(series = toggle(filters.series, it))) }
    MdcOptions("厂牌", groups["labels"].orEmpty(), setOf(filters.label)) { change(filters.copy(label = toggle(filters.label, it))) }
    MdcOptions("发布平台", groups["platforms"].orEmpty(), setOf(filters.platform)) { change(filters.copy(platform = toggle(filters.platform, it))) }
    mdcDimensions.forEach { (key, name) ->
        MdcOptions(name, groups[key].orEmpty(), filters.terms[key].orEmpty().keys) { change(filters.toggleTerm(key, it.id, it.name)) }
    }
    MdcTagFilters(facets.optJSONArray("tags"), filters, change)
    MdcActorPicker(provider, filters, change)
}

@Composable
internal fun MdcActorPicker(provider: MdcMediaProvider, filters: MdcFilters, change: (MdcFilters) -> Unit) {
    var term by remember { mutableStateOf("") }
    var submission by remember { mutableIntStateOf(0) }
    MdcSearchField(term, "追加演员或别名", { term = it }) { submission++ }
    val query = MdcPeopleQuery(term.trim())
    // Keep this pager independent of the actor directory. A new search cancels pending pages.
    if (query.text.isNotEmpty()) key(provider, query, submission) {
        val scope = rememberCoroutineScope()
        val results = remember { MdcCatalogState(scope, null) }
        LaunchedEffect(results) { results.loadPeople(provider, query, debounce = true) }
        if (results.loadedPeople == query && results.people.isEmpty() && !results.peopleBusy && results.peopleError == null) {
            Text("没有匹配的演员")
        }
        if (results.peopleBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            items(results.people, key = { it.id }) { person ->
                FilterChip(person.id in filters.otherActors || person.id == filters.actor,
                    { change(filters.toggleActor(person.id, person.name)) }, { Text(person.displayName) }, enabled = person.id != filters.actor)
            }
            val next = results.peopleCursor
            if (next != null || results.peopleError != null) item {
                TextButton(enabled = !results.peopleBusy, onClick = { results.loadPeople(provider, query, next) }) {
                    Text(if (results.peopleError == null) "加载更多演员" else "重试演员搜索")
                }
            }
        }
    }
    if (filters.otherActors.size > 1 || filters.actor.isNotBlank() && filters.otherActors.isNotEmpty()) {
        FilterChip(filters.actorsAll, { change(filters.copy(actorsAll = !filters.actorsAll)) }, { Text("共同出演") })
    }
}

internal val MdcPerson.displayName: String get() = if (sameName) "$name · 档案 ${id.takeLast(6)}" else name
