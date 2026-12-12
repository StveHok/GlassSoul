package wtf.mahdi.glassesconnect.soul.companion

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import wtf.mahdi.glassesconnect.GlassesController
import wtf.mahdi.glassesconnect.SoulUiState
import wtf.mahdi.glassesconnect.ai.AiTurn
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.Route
import wtf.mahdi.glassesconnect.ui.components.*
import wtf.mahdi.glassesconnect.ui.theme.Xiao

@Composable internal fun Footprints(c: GlassesController,soul:SoulUiState,turns:List<AiTurn>) {
    val all=remember(soul.diaries,soul.visualMemories,turns) { moments(soul,turns) }
    val last=weekStart(System.currentTimeMillis(),-1)
    var start by remember { mutableLongStateOf(last) }
    val weeks=c.week
    val rev by c.privateBook.revision.collectAsStateWithLifecycle()
    val busy by weeks.busy.collectAsStateWithLifecycle()
    val doc=remember(start,rev) { weeks.read(start) }
    val sources=remember(doc,all) { weeks.available(doc,all,start) }
    val cards=doc.optJSONArray("cards").objects().mapNotNull { entry ->
        val source=sources.find { it.key==entry.optString("key") && digest(it.text)==entry.optString("hash") }
        source?.let { it to entry.optString("line") }
    }
    var deleting by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    val nav=LocalNav.current
    var reading by remember { mutableStateOf<Moment?>(null) }
    var editing by remember { mutableStateOf<Pair<Moment,String>?>(null) }
    Stack {
        Head("大肥鱼的每周回忆")
        Note(if(cards.isEmpty()) "从照片、对话和日记中，留住这一周的三个瞬间。" else cards.first().second.take(78))
        Links {
            XLink("翻开周记",{open=true})
            MeetingEntry(c)
        }
    }
    if(open) Sheet("大肥鱼的每周回忆",{open=false}) {
        Links {
            XLink("前一周",{start=weekStart(start,-1)},enabled=!busy)
            Head(dateText(start,"MM.dd")+" — "+dateText(weekStart(start,1)-1,"MM.dd"))
            XLink("后一周",{start=weekStart(start,1)},enabled=!busy && start<weekStart(System.currentTimeMillis()))
        }
        var names by remember(start,doc.optString("names")) { mutableStateOf(doc.optString("names")) }
        var hide by remember(start) { mutableStateOf(false) }
        if(cards.isEmpty()) Note("这周有 ${sources.size} 个可用片段。已删除的来源不会展示。")
        if (cards.isNotEmpty()) {
            Note(if(doc.optBoolean("generated")) "大肥鱼整理 · 点时间查看出处" else "本机摘录 · 点时间查看出处")
            XButton("听大肥鱼读周记",{c.replayChatAloud(cards.joinToString("。") { it.second })},Modifier.fillMaxWidth())
        }
        cards.forEach { (source,line) ->
            Stack {
                val image=source.photo?.let { if(it.startsWith("visual:")) c.getVisualPhotoFile(it.substringAfter(':')) else File(it) }
                if(image?.isFile==true) AsyncImage(image,"来源照片",Modifier.fillMaxWidth().height(150.dp)
                    .clip(RoundedCornerShape(16.dp)).clickable { nav.go(Route.AiPhoto(image.absolutePath)) },contentScale=ContentScale.Crop)
                Text(line)
                Links {
                    XLink(dateText(source.time,"MM-dd HH:mm"),{
                        if(source.key.startsWith("chat_")) {c.openHistoryAt(source.time);nav.go(Route.Ai)}
                        else reading=source
                    })
                    XLink("编辑",{editing=source to line})
                    XLink("隐藏",{weeks.exclude(start,source.key)})
                }
            }
        }
        if(cards.isNotEmpty()) XLink("删除这篇周记",{deleting=true},enabled=!busy)
        XLink(if(hide) "收起排除设置" else "排除人物、日期和片段",{hide=!hide})
        if(hide) {
            XTextField(names,{names=it},"人物名或关键词，用逗号分隔")
            Links {
                XLink("应用排除",{weeks.filter(start,names)})
                XLink("清空本周排除",{names="";weeks.filter(start,"",true)})
            }
            Note("人物按文字匹配。更改排除设置后可重新生成。")
            all.filter { it.time in start until weekStart(start,1) }.map { dateText(it.time,"yyyy-MM-dd") }.distinct().forEach { date ->
                if(date !in doc.optJSONArray("hidden").strings()) XLink("排除 $date",{weeks.exclude(start,date)})
            }
            sources.forEach { m -> XLink("排除 · "+m.text.take(24),{weeks.exclude(start,m.key)}) }
        }
        Note(if(soul.settings.isLlmConfigured) "手动生成会把所选片段的文字交给当前大模型。自动整理仅在本机进行。" else "未配置大模型，将使用本机摘录。")
        XButton(if(busy) "正在整理…" else if(cards.isEmpty()) "生成周记" else "重新生成周记",{
            weeks.generate(all,start)
        },Modifier.fillMaxWidth(),enabled=!busy && sources.isNotEmpty() && names==doc.optString("names"))
    }
    if(deleting) Confirm("删除本周周记？","将保留原日记、照片和对话。本周不会再自动生成。","删除",{deleting=false}) {
        weeks.delete(start);deleting=false
    }
    reading?.let { m -> Sheet("回忆出处",{reading=null}) { Note(dateText(m.time));Text(m.text) } }
    editing?.let { (source,line) ->
        var value by remember { mutableStateOf(line) }
        Sheet("编辑周记",{editing=null}) {
            XTextField(value,{value=it},"这段回忆",minLines=3)
            XButton("保存",{weeks.update(start,source.key,value);editing=null},enabled=value.isNotBlank())
        }
    }
}

@Composable internal fun AutoWeek(c:GlassesController) {
    val s by c.soulUi.collectAsStateWithLifecycle()
    val turns by c.aiHistory.turns.collectAsStateWithLifecycle()
    val start=weekStart(System.currentTimeMillis(),-1)
    LaunchedEffect(start,s.settings.memoryEnabled,s.diaries,s.visualMemories,turns) {
        if(s.settings.memoryEnabled) {
            delay(1500)
            c.week.generate(moments(s,turns),start,automatic=true)
        }
    }
}
