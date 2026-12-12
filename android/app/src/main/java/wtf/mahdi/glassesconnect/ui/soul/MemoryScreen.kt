package wtf.mahdi.glassesconnect.ui.soul

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import org.json.JSONObject
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.R
import wtf.mahdi.glassesconnect.SoulUiState
import wtf.mahdi.glassesconnect.soul.memory.DiaryEntryRecord
import wtf.mahdi.glassesconnect.soul.memory.FlashNoteRecord
import wtf.mahdi.glassesconnect.soul.memory.MarkdownMemoryMerger
import wtf.mahdi.glassesconnect.soul.memory.MemoryRecord
import wtf.mahdi.glassesconnect.soul.memory.ReminderRecord
import wtf.mahdi.glassesconnect.soul.memory.SoulModelUtils
import wtf.mahdi.glassesconnect.soul.memory.TodoRecord
import wtf.mahdi.glassesconnect.soul.memory.VisualMemoryRecord
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.Route
import wtf.mahdi.glassesconnect.ui.companion.SceneArt
import wtf.mahdi.glassesconnect.ai.AiTurn
import java.text.SimpleDateFormat
import java.util.Date
import wtf.mahdi.glassesconnect.ui.components.AppBar
import wtf.mahdi.glassesconnect.ui.components.ChipRow
import wtf.mahdi.glassesconnect.ui.components.IconBtn
import wtf.mahdi.glassesconnect.ui.components.Pill
import wtf.mahdi.glassesconnect.ui.components.SectionLabel
import wtf.mahdi.glassesconnect.ui.components.Segmented
import wtf.mahdi.glassesconnect.ui.components.Tone
import wtf.mahdi.glassesconnect.ui.components.XButton
import wtf.mahdi.glassesconnect.ui.components.XCard
import wtf.mahdi.glassesconnect.ui.components.XIcon
import wtf.mahdi.glassesconnect.ui.components.XSheet
import wtf.mahdi.glassesconnect.ui.components.XTextField
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import java.io.File
import java.util.Locale

@Composable
fun MemoryScreen() {
    val controller = LocalController.current
    val nav = LocalNav.current
    val soul by controller.soulUi.collectAsStateWithLifecycle()
    val selectedTab by controller.memorySelectedTab.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { controller.refreshSoulData() }
    Column(Modifier.fillMaxSize().imePadding()) {
        AppBar("回忆") {
            IconBtn(R.drawable.ic_refresh, "刷新数据", { controller.refreshSoulData() })
        }

        Segmented(
            options = listOf("足迹", "记忆", "相册", "清单"),
            selected = selectedTab.coerceIn(0, 3),
            onSelect = controller::setMemorySelectedTab,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
        )

        when (selectedTab) {
            0 -> DiaryTab(
                soul = soul,
                onGenerateNow = { controller.generateTodayDiaryNow() },
                onDeleteDiary = { controller.deleteDiary(it) },
                resolvePhoto = { controller.getVisualPhotoFile(it) },
                onOpenPhoto = { nav.go(Route.AiPhoto(it)) },
            )
            1 -> ProfileAndMemoryTab(
                soul = soul,
                controller = controller,
            )
            2 -> VisualAlbumTab(
                visuals = soul.visualMemories,
                resolvePhoto = { controller.getVisualPhotoFile(it) },
                onOpenPhoto = { nav.go(Route.AiPhoto(it)) },
                onDeleteVisual = { controller.deleteVisualMemory(it) },
            )
            else -> TodoNoteReminderTab(
                soul = soul,
                controller = controller,
            )
        }
    }
}

// ---------------------------------------------------------------------
// Tab 0: 《镜灵日记》
// ---------------------------------------------------------------------

@Composable
private fun DiaryTab(
    soul: SoulUiState,
    onGenerateNow: () -> Unit,
    onDeleteDiary: (String) -> Unit,
    resolvePhoto: (String) -> File?,
    onOpenPhoto: (String) -> Unit,
) {
    val c = Xiao.colors
    val controller = LocalController.current
    val nav = LocalNav.current
    val turns by controller.aiHistory.turns.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableIntStateOf(0) }
    val groups = remember(turns, filter) {
        val formatter = SimpleDateFormat("yyyy 年 M 月 d 日", Locale.CHINA)
        turns.asReversed().filter { turn ->
            turn.answer.isNotBlank() && when (filter) {
                1 -> turn.photo != null
                2 -> turn.source == AiTurn.SOURCE_GLASSES
                else -> true
            }
        }.groupBy { formatter.format(Date(it.time)) }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "companion") { wtf.mahdi.glassesconnect.soul.companion.Footprints(controller,soul,turns) }
        item(key = "cover") {
            XCard(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    SceneArt(if (c.isDark) 1 else 2, Modifier.size(88.dp).clip(RoundedCornerShape(18.dp)))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("和" + soul.activePersona.name + "的足迹", style = MaterialTheme.typography.titleLarge)
                        Text("${turns.size} 轮对话  ·  ${soul.diaries.size} 篇日记", color = c.muted, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        item(key = "category") {
            Box(Modifier.horizontalScroll(rememberScrollState())) {
                ChipRow(listOf("最近", "照片", "语音", "偏好", "日记"), filter) { filter = it }
            }
        }
        if (filter == 3) {
            val preferences = soul.memories.filter { it.kind == MemoryRecord.KIND_PREFERENCE }
            if (preferences.isEmpty()) item { Text("还没有记录偏好，可在「记忆」中添加。", color = c.muted) }
            items(preferences, key = { "pref-" + it.id }) { mem ->
                MemoryItemCard(mem, onDelete = { controller.deleteMemory(mem.id) })
            }
        } else if (filter != 4) {
            if (groups.isEmpty()) item { Text("这里还没有对话。和镜灵聊上几句，就能在这里重温。", color = c.muted) }
            groups.forEach { (date, records) ->
                item { SectionLabel(date) }
                items(records) { turn ->
                    XCard(Modifier.fillMaxWidth().clickable {
                        controller.openHistoryAt(turn.time)
                        nav.go(Route.Ai)
                    }) {
                        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            turn.photo?.takeIf { File(it).isFile }?.let { path ->
                                AsyncImage(File(path), null, Modifier.size(68.dp).clip(RoundedCornerShape(14.dp)), contentScale = ContentScale.Crop)
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(turn.question.ifBlank { "主动陪伴" }, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(turn.answer, style = MaterialTheme.typography.bodyMedium, color = c.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            }
                            Text("›", color = c.accent)
                        }
                    }
                }
            }
        } else {
        item(key = "generate_btn") {
            XButton(
                text = if (soul.diaryGenerating) "正在整理今日记忆…" else "写一篇今日日记",
                onClick = onGenerateNow,
                modifier = Modifier.fillMaxWidth(),
                icon = R.drawable.ic_auto_awesome,
                enabled = !soul.diaryGenerating,
                tone = Tone.Accent,
                big = true,
            )
        }
        if (soul.diaries.isEmpty()) {
            item(key = "empty_diary") {
                XCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("还没有《镜灵日记》", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "每天夜间会自动汇总今日对话、视觉相册照片、完成待办与白饭消耗，用第一视角写一篇日记并附带梦境碎片。你也可以点击上方按钮立刻生成今日日记。",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                        )
                    }
                }
            }
        }
        items(soul.diaries, key = { it.id }) { diary ->
            DiaryCard(
                diary = diary,
                resolvePhoto = resolvePhoto,
                onOpenPhoto = onOpenPhoto,
                onDelete = { onDeleteDiary(diary.id) },
            )
        }
        }
    }
}

@Composable
private fun DiaryCard(
    diary: DiaryEntryRecord,
    resolvePhoto: (String) -> File?,
    onOpenPhoto: (String) -> Unit,
    onDelete: () -> Unit,
) {
    val c = Xiao.colors
    val chips = remember(diary.moodSnapshotJson, diary.statsJson) { buildDiaryChips(diary) }
    val photoFiles = remember(diary.photoIds) {
        diary.photoIds.mapNotNull { id -> resolvePhoto(id)?.takeIf { it.isFile } }
    }

    XCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(diary.dateStr, style = MaterialTheme.typography.labelMedium, color = c.accent)
                    Text(
                        diary.title.ifBlank { "${diary.dateStr} · 镜灵日记" },
                        style = MaterialTheme.typography.titleMedium,
                        color = c.text,
                    )
                }
                IconBtn(R.drawable.ic_delete_sweep, "删除日记", onDelete, tint = c.muted)
            }

            Text(diary.body, style = MaterialTheme.typography.bodyMedium, color = c.text)

            if (diary.dreamFragment.isNotBlank()) {
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.accentSoft)
                        .border(1.dp, c.accent.copy(alpha = 0.3f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    XIcon(R.drawable.ic_auto_awesome, tint = c.accent, size = 18.dp)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("梦境碎片", style = MaterialTheme.typography.labelSmall, color = c.accent)
                        Text(diary.dreamFragment, style = MaterialTheme.typography.bodySmall, color = c.text)
                    }
                }
            }

            if (photoFiles.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    photoFiles.forEach { file ->
                        AsyncImage(
                            model = file,
                            contentDescription = "日记视觉照片",
                            modifier = Modifier.size(84.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.Image) { onOpenPhoto(file.absolutePath) },
                            contentScale = ContentScale.Crop,
                        )
                    }
                }
            }

            if (chips.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    chips.forEach { label ->
                        Pill(label, fg = c.muted, bg = c.surface2)
                    }
                }
            }
        }
    }
}

private fun buildDiaryChips(diary: DiaryEntryRecord): List<String> = buildList {
    runCatching { JSONObject(diary.statsJson) }.getOrNull()?.let { st ->
        if (st.has("rice_bowls")) {
            add(String.format(Locale.US, "干饭 %.1f 碗", st.optDouble("rice_bowls", 0.0)))
        }
        val photos = st.optInt("photos_count", 0)
        if (photos > 0) add("照片 $photos 张")
        val todos = st.optInt("completed_todos_count", 0)
        if (todos > 0) add("完成待办 $todos")
    }
    runCatching { JSONObject(diary.moodSnapshotJson) }.getOrNull()?.let { md ->
        if (md.has("energy")) add("精力 ${md.optInt("energy")}")
        if (md.has("mood")) {
            val m = md.optInt("mood")
            add("心情 ${if (m >= 0) "+$m" else "$m"}")
        }
    }
}

// ---------------------------------------------------------------------
// Tab 1: Markdown Profiles & FTS4 Living Memory
// ---------------------------------------------------------------------

@Composable
private fun ProfileAndMemoryTab(
    soul: SoulUiState,
    controller: GlassesController,
) {
    val c = Xiao.colors
    var profileDraft by rememberSaveable(soul.userProfileMd) { mutableStateOf(soul.userProfileMd) }
    var notesDraft by rememberSaveable(soul.personaNotesMd) { mutableStateOf(soul.personaNotesMd) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showAddMemory by rememberSaveable { mutableStateOf(false) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "md_profile") {
            SectionLabel("关于我")
            Spacer(Modifier.height(6.dp))
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    XTextField(
                        value = profileDraft,
                        onChange = { profileDraft = it },
                        label = "手动资料与 ## 自动沉淀",
                        minLines = 5,
                    )
                    XButton(
                        text = "保存 user_profile.md",
                        onClick = { controller.saveMarkdownDoc(MarkdownMemoryMerger.FILE_USER_PROFILE, profileDraft) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = profileDraft != soul.userProfileMd,
                        tone = Tone.Accent,
                    )
                }
            }
        }

        item(key = "md_notes") {
            SectionLabel("镜灵的笔记")
            Spacer(Modifier.height(6.dp))
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    XTextField(
                        value = notesDraft,
                        onChange = { notesDraft = it },
                        label = "互动约定与常用梗",
                        minLines = 4,
                    )
                    XButton(
                        text = "保存 persona_notes.md",
                        onClick = { controller.saveMarkdownDoc(MarkdownMemoryMerger.FILE_PERSONA_NOTES, notesDraft) },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = notesDraft != soul.personaNotesMd,
                        tone = Tone.Ghost,
                    )
                }
            }
        }

        item(key = "mem_search") {
            SectionLabel("长期记忆 (${soul.memories.size})")
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                XTextField(
                    value = searchQuery,
                    onChange = { searchQuery = it },
                    label = "中文关键词检索（如：门禁卡 / 冰美式 / 周三开会）",
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    XButton(
                        text = "FTS 检索",
                        onClick = { controller.searchMemories(searchQuery) },
                        modifier = Modifier.weight(1f),
                        tone = Tone.Accent,
                    )
                    XButton(
                        text = "重置",
                        onClick = {
                            searchQuery = ""
                            controller.searchMemories("")
                        },
                        modifier = Modifier.weight(0.7f),
                        tone = Tone.Ghost,
                    )
                    XButton(
                        text = "手动添加",
                        onClick = { showAddMemory = true },
                        modifier = Modifier.weight(1f),
                        icon = R.drawable.ic_add,
                        tone = Tone.Ghost,
                    )
                }
            }
        }

        if (soul.memories.isEmpty()) {
            item(key = "mem_empty") {
                Text(
                    "暂无匹配的长期记忆。戴眼镜说“记住……”或聊天后会自动提炼沉淀在这里。",
                    Modifier.fillMaxWidth().padding(vertical = 16.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = c.muted,
                )
            }
        }

        items(soul.memories, key = { it.id }) { mem ->
            MemoryItemCard(mem = mem, onDelete = { controller.deleteMemory(mem.id) })
        }
    }

    if (showAddMemory) {
        AddMemorySheet(
            onDismiss = { showAddMemory = false },
            onSave = { content, kind, tags ->
                controller.addManualMemory(content, kind, tags)
                showAddMemory = false
            },
        )
    }
}

@Composable
private fun MemoryItemCard(mem: MemoryRecord, onDelete: () -> Unit) {
    val c = Xiao.colors
    val kindLabel = when (mem.kind) {
        MemoryRecord.KIND_PREFERENCE -> "偏好"
        MemoryRecord.KIND_EPISODE -> "经历"
        MemoryRecord.KIND_VISUAL -> "视觉"
        else -> "事实"
    }
    val dateLabel = remember(mem.updatedAtMs) {
        SoulModelUtils.formatLocalShortDateTime(if (mem.updatedAtMs > 0L) mem.updatedAtMs else mem.createdAtMs)
    }

    XCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Pill(kindLabel, fg = c.accent, bg = c.accentSoft)
                Text(
                    String.format(Locale.US, "衰减 %.2f · 召回 %d 次", mem.decayScore, mem.accessCount),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = c.muted,
                )
                IconBtn(R.drawable.ic_delete_sweep, "删除记忆", onDelete, tint = c.muted)
            }
            Text(mem.content, style = MaterialTheme.typography.bodyMedium, color = c.text)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (mem.tags.isEmpty()) "无标签" else mem.tags.joinToString(" · "),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (dateLabel.isNotEmpty()) {
                    Text(dateLabel, style = MaterialTheme.typography.labelSmall, color = c.muted)
                }
            }
        }
    }
}

@Composable
private fun AddMemorySheet(
    onDismiss: () -> Unit,
    onSave: (content: String, kind: String, tags: List<String>) -> Unit,
) {
    var content by rememberSaveable { mutableStateOf("") }
    var tagsRaw by rememberSaveable { mutableStateOf("") }
    var kindIdx by rememberSaveable { mutableIntStateOf(0) }
    val kinds = listOf(
        MemoryRecord.KIND_FACT to "事实",
        MemoryRecord.KIND_PREFERENCE to "偏好",
        MemoryRecord.KIND_EPISODE to "经历",
    )

    XSheet(onDismiss = onDismiss, title = "手动添加长期记忆") {
        ChipRow(kinds.map { it.second }, kindIdx) { kindIdx = it }
        XTextField(content, { content = it }, "记忆内容", minLines = 3, placeholder = "例如：我的门禁卡放在客厅玄关柜第二个抽屉")
        XTextField(tagsRaw, { tagsRaw = it }, "标签（可选，逗号分隔）", placeholder = "钥匙, 门禁卡")
        XButton(
            text = "写入记忆库",
            onClick = {
                val tags = tagsRaw.split(Regex("[,，\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
                onSave(content.trim(), kinds[kindIdx].first, tags)
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = content.trim().length >= 2,
            big = true,
        )
    }
}

// ---------------------------------------------------------------------
// Tab 2: 视觉相册 (2-Column Grid)
// ---------------------------------------------------------------------

@Composable
private fun VisualAlbumTab(
    visuals: List<VisualMemoryRecord>,
    resolvePhoto: (String) -> File?,
    onOpenPhoto: (String) -> Unit,
    onDeleteVisual: (String) -> Unit,
) {
    val c = Xiao.colors
    val rows = remember(visuals) { visuals.chunked(2) }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "saved_spots") { wtf.mahdi.glassesconnect.soul.companion.SavedSpots(LocalController.current) }
        if (visuals.isEmpty()) {
            item(key = "empty_visuals") {
                XCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("视觉记忆相册还是空的", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "戴着眼镜说“帮我记住我把钥匙放这了”或“拍下来记住这个白板”，眼镜会自动拍照并建立可检索的第一视角记忆。",
                            style = MaterialTheme.typography.bodySmall,
                            color = c.muted,
                        )
                    }
                }
            }
        }
        items(rows, key = { pair -> pair.joinToString("_") { it.id } }) { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                pair.forEach { vis ->
                    VisualAlbumCard(
                        vis = vis,
                        photoFile = resolvePhoto(vis.id),
                        onOpenPhoto = onOpenPhoto,
                        onDelete = { onDeleteVisual(vis.id) },
                        modifier = Modifier.weight(1f),
                    )
                }
                if (pair.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun VisualAlbumCard(
    vis: VisualMemoryRecord,
    photoFile: File?,
    onOpenPhoto: (String) -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Xiao.colors
    val capTime = remember(vis.capturedAtMs) { SoulModelUtils.formatLocalShortDateTime(vis.capturedAtMs) }

    XCard(modifier) {
        Box(
            Modifier.fillMaxWidth()
                .aspectRatio(4f / 3f)
                .background(c.surface2)
                .clickable(enabled = photoFile?.isFile == true, role = Role.Image) {
                    photoFile?.let { onOpenPhoto(it.absolutePath) }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (photoFile != null && photoFile.isFile) {
                AsyncImage(
                    model = photoFile,
                    contentDescription = vis.title.ifBlank { "视觉记忆" },
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    XIcon(R.drawable.ic_photo_camera, tint = c.muted, size = 26.dp)
                    Text("等待照片同步", style = MaterialTheme.typography.labelSmall, color = c.muted)
                }
            }
            Box(
                Modifier.align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(c.bg.copy(alpha = 0.72f))
                    .clickable(role = Role.Button, onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                XIcon(R.drawable.ic_delete_sweep, tint = c.text, size = 16.dp)
            }
        }

        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                vis.title.ifBlank { "第一视角画面" },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (vis.summary.isNotBlank()) {
                Text(
                    vis.summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = c.muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (vis.locationHint.isNotBlank()) {
                Text("位置：${vis.locationHint}", style = MaterialTheme.typography.labelSmall, color = c.accent, maxLines = 1)
            }
            if (vis.objects.isNotEmpty()) {
                Text(
                    vis.objects.take(3).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = c.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (capTime.isNotEmpty()) {
                Text(capTime, style = MaterialTheme.typography.labelSmall, color = c.muted)
            }
        }
    }
}

// ---------------------------------------------------------------------
// Tab 3: 待办、闪念与定时提醒
// ---------------------------------------------------------------------

@Composable
private fun TodoNoteReminderTab(
    soul: SoulUiState,
    controller: GlassesController,
) {
    val c = Xiao.colors
    var todoInput by rememberSaveable { mutableStateOf("") }
    var todoPrioIdx by rememberSaveable { mutableIntStateOf(1) }
    val prios = listOf(TodoRecord.PRIORITY_LOW to "低", TodoRecord.PRIORITY_NORMAL to "普通", TodoRecord.PRIORITY_HIGH to "高")

    var noteInput by rememberSaveable { mutableStateOf("") }
    var noteTagsInput by rememberSaveable { mutableStateOf("") }

    var remMsgInput by rememberSaveable { mutableStateOf("") }
    var remTimeInput by rememberSaveable { mutableStateOf("") }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- Todos ----
        item(key = "todo_section") {
            SectionLabel("待办事项 (${soul.todos.count { !it.completed }} 未完成)")
            Spacer(Modifier.height(6.dp))
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    XTextField(todoInput, { todoInput = it }, "新待办标题", placeholder = "例如：明天提交实验报告")
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        ChipRow(prios.map { it.second }, todoPrioIdx) { todoPrioIdx = it }
                        XButton(
                            "添加",
                            onClick = {
                                controller.addTodo(todoInput.trim(), priority = prios[todoPrioIdx].first)
                                todoInput = ""
                            },
                            enabled = todoInput.isNotBlank(),
                        )
                    }
                    if (soul.todos.isNotEmpty()) {
                        HorizontalDivider(color = c.line)
                        soul.todos.forEach { todo ->
                            TodoRow(
                                todo = todo,
                                onComplete = { controller.completeTodo(todo.id) },
                                onDelete = { controller.deleteTodo(todo.id) },
                            )
                        }
                    }
                }
            }
        }

        // ---- Reminders ----
        item(key = "reminder_section") {
            SectionLabel("语音定时提醒 (${soul.reminders.count { !it.fired }} 待触发)")
            Spacer(Modifier.height(6.dp))
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    XTextField(remMsgInput, { remMsgInput = it }, "提醒事项", placeholder = "例如：喝水 / 开会")
                    XTextField(remTimeInput, { remTimeInput = it }, "触发时间", placeholder = "如：20分钟后 / 明天上午9点 / 每天早上8点")
                    XButton(
                        text = "添加提醒",
                        onClick = {
                            controller.addReminder(remMsgInput.trim(), remTimeInput.trim())
                            remMsgInput = ""
                            remTimeInput = ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                        icon = R.drawable.ic_timer,
                        enabled = remMsgInput.isNotBlank() && remTimeInput.isNotBlank(),
                    )
                    if (soul.reminders.isNotEmpty()) {
                        HorizontalDivider(color = c.line)
                        soul.reminders.forEach { rem ->
                            ReminderRow(rem = rem, onDelete = { controller.deleteReminder(rem.id) })
                        }
                    }
                }
            }
        }

        // ---- Flash Notes ----
        item(key = "notes_section") {
            SectionLabel("闪念笔记 (${soul.notes.size})")
            Spacer(Modifier.height(6.dp))
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    XTextField(noteInput, { noteInput = it }, "快速记下灵感", minLines = 2, placeholder = "写一条随身闪念…")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        XTextField(noteTagsInput, { noteTagsInput = it }, "标签（可选）", modifier = Modifier.weight(1f), placeholder = "灵感, 工作")
                        XButton(
                            "记录",
                            onClick = {
                                val tags = noteTagsInput.split(Regex("[,，\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
                                controller.addNote(noteInput.trim(), tags)
                                noteInput = ""
                                noteTagsInput = ""
                            },
                            enabled = noteInput.isNotBlank(),
                        )
                    }
                    if (soul.notes.isNotEmpty()) {
                        HorizontalDivider(color = c.line)
                        soul.notes.forEach { note ->
                            FlashNoteRow(note = note, onDelete = { controller.deleteNote(note.id) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TodoRow(todo: TodoRecord, onComplete: () -> Unit, onDelete: () -> Unit) {
    val c = Xiao.colors
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconBtn(
            id = if (todo.completed) R.drawable.ic_check_circle_fill else R.drawable.ic_radio_button_unchecked,
            description = if (todo.completed) "已完成" else "标记完成",
            onClick = { if (!todo.completed) onComplete() },
            tint = if (todo.completed) c.ok else c.accent,
        )
        Column(Modifier.weight(1f)) {
            Text(
                todo.title,
                style = MaterialTheme.typography.bodyMedium.copy(
                    textDecoration = if (todo.completed) TextDecoration.LineThrough else TextDecoration.None,
                ),
                color = if (todo.completed) c.muted else c.text,
            )
            if (todo.priority == TodoRecord.PRIORITY_HIGH) {
                Text("高优先级", style = MaterialTheme.typography.labelSmall, color = c.warn)
            }
        }
        IconBtn(R.drawable.ic_delete_sweep, "删除待办", onDelete, tint = c.muted)
    }
}

@Composable
private fun ReminderRow(rem: ReminderRecord, onDelete: () -> Unit) {
    val c = Xiao.colors
    val timeText = remember(rem.triggerAtMs) { SoulModelUtils.formatLocalShortDateTime(rem.triggerAtMs) }
    val repeatText = when (rem.repeatRule) {
        "daily" -> "每天"
        "weekdays" -> "工作日"
        "weekly" -> "每周"
        else -> ""
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        XIcon(R.drawable.ic_timer, tint = if (rem.fired) c.muted else c.accent, size = 20.dp)
        Column(Modifier.weight(1f)) {
            Text(rem.message, style = MaterialTheme.typography.bodyMedium, color = if (rem.fired) c.muted else c.text)
            val sub = buildString {
                append(timeText)
                if (repeatText.isNotEmpty()) append(" · $repeatText")
                if (rem.fired) append(" · 已触发")
            }
            Text(sub, style = MaterialTheme.typography.labelSmall, color = c.muted)
        }
        IconBtn(R.drawable.ic_delete_sweep, "删除提醒", onDelete, tint = c.muted)
    }
}

@Composable
private fun FlashNoteRow(note: FlashNoteRecord, onDelete: () -> Unit) {
    val c = Xiao.colors
    val created = remember(note.createdAtMs) { SoulModelUtils.formatLocalShortDateTime(note.createdAtMs) }
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(note.content, style = MaterialTheme.typography.bodyMedium, color = c.text)
            val meta = buildString {
                if (note.tags.isNotEmpty()) append(note.tags.joinToString(" · "))
                if (created.isNotEmpty()) {
                    if (isNotEmpty()) append(" · ")
                    append(created)
                }
            }
            if (meta.isNotEmpty()) Text(meta, style = MaterialTheme.typography.labelSmall, color = c.muted)
        }
        IconBtn(R.drawable.ic_delete_sweep, "删除闪念", onDelete, tint = c.muted)
    }
}
