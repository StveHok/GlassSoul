package wtf.mahdi.glassesconnect.soul.companion

import wtf.mahdi.glassesconnect.RecorderPhase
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

import wtf.mahdi.glassesconnect.soul.SoulSettings
import wtf.mahdi.glassesconnect.ui.gallery.rememberRecordingPlayer
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items

@Composable internal fun MeetingEntry(c:GlassesController=LocalController.current, uri: Uri?=null,name:String="") {
    val service=c.meetings
    var show by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<Uri?>(null) }
    val marks by service.marks.collectAsStateWithLifecycle()
    val importer=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { chosen ->
        if(chosen!=null) pending=chosen
    }
    XLink(if(uri==null) "会议与学习" else "转写",{show=true; service.selected.value=null; pending=uri})
    if (!show) return
    val selected by service.selected.collectAsStateWithLifecycle()
    val busy by service.busy.collectAsStateWithLifecycle()
    val status by service.status.collectAsStateWithLifecycle()
    val rev by c.privateBook.revision.collectAsStateWithLifecycle()
    val list by produceState<List<JSONObject>>(emptyList(),rev) {
        value=withContext(Dispatchers.IO) { service.list() }
    }
    val current=list.find { it.optString("id")==selected }
    if(current==null) Sheet("会议与学习",{show=false}) {
        Note("导入只在手机上保存副本。眼镜录音结束后，请先在相册同步到手机，再点录音旁的「转写」。")
        XButton("导入本机录音",{importer.launch(arrayOf("audio/*"))},Modifier.fillMaxWidth(),enabled=busy==null)
        if(status.isNotBlank()) Note(status)
        if (busy!=null) XLink("暂停处理",service::pause)
        list.forEach { row ->
            val id=row.getString("id")
            ListRow(row.getString("title"),dateText(row.getLong("created"))+" · "+stamp(row.getLong("duration")),
                value=when { busy==id -> "处理中"; row.has("summary") -> "查看纪要"; row.has("parts")->"继续";else->"本机" },
                onClick={service.selected.value=id})
        }
    } else key(selected) { MeetingDetail(c,current) { service.selected.value=null } }
    pending?.let { source ->
        var title by remember(source) { mutableStateOf(name.ifBlank { "会议 "+dateText(System.currentTimeMillis()) }) }
        var include by remember(source) { mutableStateOf(false) }
        Sheet("保存到本机",{pending=null}) {
            XTextField(title,{title=it},"录音名称")
            if(marks.isNotEmpty()) {
                SwitchRow("关联最近的眼镜标记","请确认与本次录音对应",include) {include=it}
                Note(marks.joinToString(" · ") { stamp(it.toLong()) })
            }
            XButton("导入，不上传",{service.load(source,title,include);pending=null},enabled=busy==null)
        }
    }
}

@Composable private fun MeetingDetail(c:GlassesController,row:JSONObject,close:()->Unit) {
    val service=c.meetings
    val id=row.getString("id")
    val soul by c.soulUi.collectAsStateWithLifecycle()
    val busy by service.busy.collectAsStateWithLifecycle()
    val status by service.status.collectAsStateWithLifecycle()
    val statusId by service.statusId.collectAsStateWithLifecycle()
    var consent by remember { mutableStateOf<SoulSettings?>(null) }
    var question by remember { mutableStateOf("") }
    var requested by remember { mutableStateOf("") }
    var study by remember { mutableStateOf(row.optBoolean("study")) }
    var erase by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf<String?>(null) }
    var expanded by remember { mutableStateOf(false) }
    val player=rememberRecordingPlayer()
    val uri=remember(id) { Uri.fromFile(service.audio(id)) }
    LifecycleResumeEffect(Unit) { onPauseOrDispose { player.pause() } }
    val duration=row.getLong("duration")
    val parts=remember(row) {row.optJSONArray("parts").objects()}
    val approved=remember(row,soul.settings) {service.isApproved(row,soul.settings)}
    fun jump(ms:Long) {
        if(!player.playing) player.toggle(uri)
        player.seek(ms.coerceIn(0,duration))
    }
    fun run(q:String) {
        requested=q
        if(service.isApproved(row,soul.settings)) service.run(id,q,study) else consent=soul.settings
    }
    XSheet(close,"会议与学习") {
        Head(row.getString("title"))
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            XLink(if(player.playing) "暂停" else "播放",{player.toggle(uri)})
            Slider(player.position.toFloat().coerceIn(0f,duration.toFloat()),{jump(it.toLong())},Modifier.weight(1f),
                valueRange=0f..duration.toFloat())
            Note(stamp(player.position)+" / "+stamp(duration))
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f,fill=false).imePadding(),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            item {
                val marked=row.optJSONArray("marks").strings()
                if(marked.isNotEmpty()) Links { marked.forEach { time -> XLink("★ "+stamp(time.toLong()),{jump(time.toLong())}) } }
                SwitchRow("学习模式","整理知识点和复习问题",study,enabled=busy==null) {study=it}
                if (busy==id) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Links { Note(status); XLink("暂停",service::pause) }
                } else {
                    Note(if(!approved) "尚未授权当前接收服务" else if (statusId == id) status else "已授权本场会议")
                    XButton(when {
                        row.has("summary") -> "重新整理"
                        parts.isNotEmpty() -> "继续处理"
                        else -> "转写并生成"+if(study) "学习笔记" else "会议纪要"
                    },{run("")},Modifier.fillMaxWidth(),enabled=busy==null)
                }
            }
            if(row.has("summary")) {
                item { Head(if(row.optBoolean("study")) "学习笔记" else "会议纪要") }
                items(row.optJSONArray("summary").objects()) { fact -> Fact(fact,::jump) }
                val tasks=row.optJSONArray("todos").strings()
                if(tasks.isNotEmpty()) item { Head("待办草稿");SyncHint(c) }
                items(tasks) { title ->
                    val done=row.optBoolean(digest("$id\n$title"))
                    Stack { Text(title); XLink(if(done) "已添加" else "加入清单",{adding=title},enabled=!done) }
                }
                item {
                    XTextField(question,{question=it},"问问这段录音",placeholder="例如，最后确定的时间是哪天？")
                    XLink("核对原文并回答",{run(question.trim())},enabled=busy==null && question.isNotBlank())
                }
                if(row.has("answer")) {
                    item { Head(row.optString("question"));if(row.getJSONArray("answer").length()==0) Note("没有找到相关依据。") }
                    items(row.optJSONArray("answer").objects()) { fact -> Fact(fact,::jump) }
                }
            }
            if(parts.isNotEmpty()) {
                item { XLink(if(expanded) "收起原文" else "查看转写 · ${parts.size} 段",{expanded=!expanded}) }
                if(expanded) items(parts) { p ->
                    Column {
                        XLink(stamp(p.getLong("from"))+" — "+stamp(p.getLong("to")),{jump(p.getLong("from"))})
                        Text(if(p.optBoolean("failed")) "此段转写失败，请继续处理" else p.optString("text").ifBlank { "没有识别出文字" })
                    }
                }
            }
            item { Links { XLink("返回列表",close); XLink("删除本机副本",{erase=true},enabled=busy==null) } }
        }
    }
    consent?.let { snapshot ->
        val ready=snapshot.isAsrConfigured && snapshot.isLlmConfigured
        Confirm("仅授权本场会议？",
            row.getString("title")+" · "+stamp(duration)+"\n\n"+
            "录音将分段发送到 "+serviceHost(snapshot.asrBaseUrl)+"（"+snapshot.asrModel+"）。\n\n"+
            "转写文字和追问将发送到 "+serviceHost(snapshot.llmBaseUrl)+"（"+snapshot.llmModel+"），用于总结和问答。\n\n"+
            if(ready) "请确认已获参会者同意。同场重试不会再次询问。" else "请先在设置配置语音识别和大模型。",
            if(ready) "同意并开始" else "知道了",{consent=null},"仅保存在本机") {
            consent=null
            if(ready && grantId(id,snapshot)==grantId(id,soul.settings)) {
                service.approve(id,snapshot)
                service.run(id,requested,study)
            }
        }
    }
    adding?.let { title -> Confirm("确认加入清单？",title,"确认",{adding=null}) {service.addTodo(id,title);adding=null} }
    if(erase) Confirm("删除这场会议？","删除本机副本、转写、纪要和标记。保留导入前的原始文件及已确认的待办。","删除",{erase=false}) {
        player.pause(); service.erase(id);erase=false
    }
}

@Composable private fun Fact(fact:JSONObject,jump:(Long)->Unit) {
    Stack {
        Text(fact.getString("text"))
        val time=fact.getLong("from")
        XLink("回听约 "+stamp(time),{ jump(time) })
    }
}

@Composable internal fun RecordGuard(recording:Boolean,onRecord:()->Unit,slot:@Composable (()->Unit)->Unit) {
    var confirm by remember { mutableStateOf(false) }
    val c=LocalController.current
    val state by c.ui.collectAsStateWithLifecycle()
    val phase = state.recorder.phase
    slot {
        when {
            !state.ready || state.recorder.busy -> Unit
            phase == RecorderPhase.UNKNOWN -> c.refreshRecording()
            recording && phase == RecorderPhase.ACTIVE -> onRecord()
            !recording && phase == RecorderPhase.IDLE -> confirm = true
        }
    }
    LaunchedEffect(phase, state.ready) {
        if (!state.ready || phase != RecorderPhase.IDLE) confirm = false
    }
    if(confirm && !recording && state.ready && phase == RecorderPhase.IDLE) Confirm("开始眼镜录音？","请先取得参会者同意。录音期间可在手机上标重点，结束后从眼镜相册同步录音。","已获同意，开始",{confirm=false}) {
        confirm=false
        onRecord()
    }
    val since=state.audioSince
    if(since!=null) XLink("标重点",{c.meetings.mark(since)})
}
