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

@Composable internal fun Note(text: String) = Text(text,style=MaterialTheme.typography.bodySmall,color=Xiao.colors.muted)
@Composable internal fun Head(text: String) = Text(text,style=MaterialTheme.typography.titleMedium,color=Xiao.colors.text)
@Composable internal fun Stack(content: @Composable ColumnScope.()->Unit) {
    XCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(9.dp),content=content)
    }
}
@Composable internal fun Links(content: @Composable RowScope.()->Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(16.dp),
        verticalAlignment=Alignment.CenterVertically,content=content)
}
@Composable internal fun Sheet(title:String, close:()->Unit, body:@Composable ColumnScope.()->Unit) {
    XSheet(close,title) {
        Column(Modifier.fillMaxWidth().weight(1f,fill=false).imePadding().verticalScroll(rememberScrollState()),
            verticalArrangement=Arrangement.spacedBy(12.dp),content=body)
    }
}

@Composable internal fun SyncHint(c: GlassesController) {
    val soul by c.soulUi.collectAsStateWithLifecycle()
    if (soul.settings.pcSyncEnabled && soul.settings.isPcPluginConfigured)
        Note("确认加入清单后，清单正文将按已有设置同步到电脑。")
}

@Composable internal fun SightPanel(c: GlassesController) {
    val desk=c.sight
    val d by desk.draft.collectAsStateWithLifecycle()
    val reply by desk.response.collectAsStateWithLifecycle()
    val found by desk.result.collectAsStateWithLifecycle()
    if (d==null && reply==null && found==null) return
    var open by remember { mutableStateOf(false) }
    val summary = d?.let { it.title+" · "+it.preview } ?: reply ?: "查看本机记录"
    Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=4.dp).clip(RoundedCornerShape(18.dp))
        .background(Xiao.colors.accentSoft).clickable { open=true }.padding(horizontal=14.dp, vertical=9.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        Text(summary, Modifier.weight(1f),maxLines=2,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
        XLink(if(d!=null) "核对" else "详情",{open=true})
        XLink(if(d!=null) "取消" else "收起",{desk.reset()})
    }
    if(open) Sheet(d?.let { "核对"+it.kind } ?: "这一刻",{open=false}) {
        val draft=d
        if(draft!=null) DraftEditor(c,draft) { open=false }
        else {
            reply?.let { Text(it) }
            found?.let { id -> desk.entries().find { it.optString("id")==id }?.let { Spot(c,it) } }
        }
    }
}

@Composable private fun DraftEditor(c: GlassesController,d: SightDraft,close:()->Unit) {
    var edit by remember(d) { mutableStateOf(d) }
    val scope=rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    d.image?.let { AsyncImage(it,"原始图片",Modifier.fillMaxWidth().height(145.dp),contentScale=ContentScale.Fit) }
    if(d.original.isNotBlank()) Note(d.original.take(450))
    XTextField(edit.title,{edit=edit.copy(title=it)},when(d.kind) {
        "提醒" -> "活动名称"; "取件码" -> "快递名称"; else -> "物品名称，同名会更新位置"
    })
    XTextField(edit.detail,{edit=edit.copy(detail=it)},if(d.kind=="提醒") "地点" else d.kind,minLines=if(d.kind=="位置") 2 else 1)
    if(d.kind=="提醒") {
        if(d.choices.size>1) d.choices.forEachIndexed { i,t -> XLink("第${i+1}场 · $t",{ edit=edit.copy(event=t) }) }
        XTextField(edit.event,{edit=edit.copy(event=it)},"活动时间  yyyy-MM-dd HH:mm")
        var lead by remember(d) { mutableStateOf(d.before.toString()) }
        XTextField(lead,{lead=it.filter(Char::isDigit).take(6);edit=edit.copy(before=lead.toIntOrNull() ?: 0)},"提前多少分钟")
        Note(edit.preview)
        SyncHint(c)
    } else if(d.kind=="取件码") {
        XTextField(edit.expires,{edit=edit.copy(expires=it)},"失效时间（选填） yyyy-MM-dd HH:mm")
    }
    if(error.isNotBlank()) Text(error,color=Xiao.colors.rec)
    Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        XButton("取消",{c.sight.reset();close()},tone=Tone.Ghost,enabled=!saving)
        XButton("确认保存",{
            saving=true
            scope.launch {
                val message=withContext(Dispatchers.IO) { runCatching { c.sight.confirm(edit) }.getOrDefault("保存失败，请重试") }
                saving=false
                if(c.sight.draft.value==null) { c.sight.response.value=message;close();c.notices.post(message) }
                else error=message
            }
        },Modifier.weight(1f),enabled=!saving)
    }
}

@Composable private fun Spot(c: GlassesController,row: JSONObject) {
    val id=row.getString("id")
    val image=File(c.privateBook.root,"$id.jpg")
    val nav=LocalNav.current
    val active=row.optBoolean("active")
    val isLocation=row.getString("kind")=="位置"
    var ask by remember(id) { mutableStateOf(false) }
    var editing by remember(id) { mutableStateOf(false) }
    Stack {
        Head(row.getString("name")+if(active) "" else " · 历史")
        Note(dateText(row.getLong("time"))+if(row.has("expires")) " · 失效 "+dateText(row.getLong("expires")) else "")
        Text(row.getString("detail"))
        if(image.exists()) AsyncImage(image,"查看记录原图",Modifier.fillMaxWidth().height(154.dp).clip(RoundedCornerShape(14.dp))
            .clickable { nav.go(Route.AiPhoto(image.absolutePath)) },contentScale=ContentScale.Crop)
        Links {
            if(active) XLink(if(!isLocation) "已取件" else "已取走",{ c.sight.remove(id,!isLocation) })
            if(isLocation) XLink("换位置",{ c.sight.changeSpot(row);editing=true })
            XLink("删除",{ask=true})
        }
    }
    if(editing) c.sight.draft.value?.let { d ->
        Sheet("换位置",{editing=false;c.sight.reset()}) { DraftEditor(c,d) { editing=false } }
    }
    if(ask) Confirm("删除这条记录？","本机记录和专用照片将一起删除。","删除",{ask=false}) {
        c.sight.remove(id,true);ask=false
    }
}

@Composable internal fun Confirm(title:String,message:String,yes:String,no:()->Unit,negative:String="取消",accept:()->Unit) {
    AlertDialog(onDismissRequest=no,title={Text(title)},text={Text(message)},
        confirmButton={TextButton(onClick=accept){Text(yes)}},
        dismissButton={TextButton(onClick=no){Text(negative)}})
}

@Composable internal fun SavedSpots(c:GlassesController) {
    val revision by c.privateBook.revision.collectAsStateWithLifecycle()
    var view by remember { mutableStateOf(false) }
    var past by remember { mutableStateOf(false) }
    var minute by remember { mutableLongStateOf(0L) }
    LaunchedEffect(view) { while(view) { minute=System.currentTimeMillis()/60000; delay(15000) } }
    val all=remember(revision,minute) { c.sight.entries() }
    Stack {
        Head("停车与找物")
        Note("说「帮我记住钥匙放这儿」或「车停在哪？」。位置和取件码只保存在本机。")
        XLink("查看记录 · ${all.count { it.optBoolean("active") }} 条有效",{view=true})
    }
    if(view) Sheet("位置和取件码",{view=false}) {
        SwitchRow("查看历史",checked=past) { past=it }
        val rows=all.filter { it.optBoolean("active")!=past }
        if(rows.isEmpty()) Note("这里还没有记录")
        rows.forEach { row->key(row.getString("id")) { Spot(c,row) } }
    }
}

@Composable internal fun SightChips(onPick:(String)->Unit) {
    Links {
        XLink("读文字",{onPick("提取文字")})
        XLink("设提醒",{onPick("这场活动提前半小时提醒我")})
        XLink("记车位",{onPick("记住我的车位")})
        XLink("取件码",{onPick("记住取件码")})
    }
}
