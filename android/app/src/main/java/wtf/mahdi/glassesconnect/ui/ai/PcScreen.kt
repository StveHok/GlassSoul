package wtf.mahdi.glassesconnect.ui.ai

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import wtf.mahdi.glassesconnect.ui.LocalController
import wtf.mahdi.glassesconnect.ui.LocalNav
import wtf.mahdi.glassesconnect.ui.components.*
import wtf.mahdi.glassesconnect.ui.theme.Xiao
import wtf.mahdi.glassesconnect.soul.pc.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val permissions=mapOf("read" to "读取与取回文件","manage" to "整理、移动与回收文件",
    "jobs" to "后台分析与新建报告","sync" to "双向同步记忆、相册记录与清单","photos" to "同步相册原图")

@Composable private fun Tick(text:String, checked:Boolean, click:(Boolean)->Unit) {
    Row(verticalAlignment=Alignment.CenterVertically) {
        Checkbox(checked,click)
        Text(text,style=MaterialTheme.typography.bodyMedium)
    }
}

@Composable fun PcScreen() {
    val c=LocalController.current
    val nav=LocalNav.current
    val ui by c.soulUi.collectAsStateWithLifecycle()
    val s=ui.settings
    val office=c.office
    val route by office.route.collectAsState()
    val caps by office.caps.collectAsState()
    val note by office.note.collectAsState()
    val source by office.source.collectAsState()
    val ready by office.ready.collectAsState()
    val scope=rememberCoroutineScope()
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var invite by remember { mutableStateOf<JSONObject?>(null) }
    var roles by remember { mutableStateOf(setOf<String>()) }
    var roots by remember { mutableStateOf(setOf<String>()) }
    var mode by remember { mutableStateOf("lan") }
    var query by remember { mutableStateOf("") }
    var task by remember { mutableStateOf("") }
    var files by remember(s.pcPluginToken) { mutableStateOf(listOf<JSONObject>()) }
    var selected by remember(s.pcPluginToken) { mutableStateOf(setOf<String>()) }
    var jobs by remember(s.pcPluginToken) { mutableStateOf(listOf<JSONObject>()) }
    var agent by remember { mutableStateOf("") }
    var pending by remember(s.pcPluginToken) { mutableStateOf<JSONObject?>(null) }
    var showSource by remember { mutableStateOf(false) }
    var forget by remember { mutableStateOf(false) }
    val live=s.pcPluginUrl==PeerOffice.BASE && ui.pcConnected
    val allowed=caps.optJSONArray("roles").strings()
    DisposableEffect(Unit) {
        onDispose { office.session=java.util.UUID.randomUUID().toString() }
    }
    val scan=rememberLauncherForActivityResult(ScanContract()) { answer ->
        val raw=answer.contents ?: return@rememberLauncherForActivityResult
        runCatching {
            val qr=JSONObject(raw)
            require(qr.optString("app")=="glasssoul" && qr.optInt("v")==2) { "请使用新版镜灵电脑客户端生成的二维码" }
            require(qr.getString("mode")==mode) { "当前模式与电脑不一致，请选择相同配对方式" }
            roles=emptySet(); roots=emptySet(); invite=qr; error=""
        }.onFailure { error=it.message.orEmpty() }
    }
    fun runTask(block:suspend ()->Unit) {
        if(busy) return
        scope.launch {
            busy=true
            error=""
            try { block() } catch(e:Exception) { error=e.message ?: "操作失败" }
            finally { busy=false }
        }
    }
    fun tool(name:String,args:JSONObject=JSONObject())=runTask {
        val r=withContext(Dispatchers.IO){office.tool(name,args)}
        when {
            r.has("confirmation_id") -> pending=r
            r.has("excerpts") -> office.note.value=withContext(Dispatchers.IO){office.answer(r,r.getString("question"))}
            r.has("files") -> { files=r.optJSONArray("files").objects();selected=emptySet()
                if(files.isEmpty()) error="未找到文件，请更换关键词或检查授权目录" }
            r.has("jobs") -> { jobs=r.optJSONArray("jobs").objects();if(jobs.isEmpty()) error="还没有任务" }
            r.has("sha256") -> {
                office.ready.value=r
                if(r.getLong("size")<10L*1024*1024) withContext(Dispatchers.IO) { office.download(r) }
            }
            else -> office.note.value="任务状态 · "+r.optString("status")
        }
    }
    fun scanPc(type:String) {
        mode=type
        scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setBeepEnabled(false)
            .setOrientationLocked(false).setPrompt("扫描镜灵电脑客户端的配对码"))
    }
    Column(Modifier.fillMaxSize()) {
        AppBar("我的电脑",onBack=nav::back)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            XCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Text(s.pcPluginName.ifBlank { "连接你的电脑" },style=MaterialTheme.typography.titleLarge)
                    Text(when {
                        live -> "已连接 · $route"
                        !s.isPcPluginConfigured -> "在电脑上打开镜灵，选择相同方式扫码。"
                        ui.pcConnected -> "旧版局域网连接，请扫码更新配对"
                        else -> ui.pcError.ifBlank { "正在连接电脑…" }
                    },color=if(live) Xiao.colors.accent else Xiao.colors.muted)
                    Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        XButton("局域网配对",{scanPc("lan")},Modifier.weight(1f),enabled=!busy)
                        XButton("P2P 配对",{scanPc("p2p")},Modifier.weight(1f),enabled=!busy)
                    }
                    Text("局域网仅限同一内网。外出使用流量时选 P2P，直连困难时可经加密中继。",style=MaterialTheme.typography.bodySmall)
                    if(s.isPcPluginConfigured) {
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            XButton("重新检测",c::refreshPcPlugin,Modifier.weight(1f),tone=Tone.Ghost)
                            XButton("解除配对",{forget=true},Modifier.weight(1f),tone=Tone.Ghost)
                        }
                    }
                }
            }
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if(error.isNotBlank()) Text(error,color=Xiao.colors.warn)
            if(note.isNotBlank()) Text(note)
            if(source.isNotBlank()) {
                TextButton({showSource=!showSource}) {Text(if(showSource)"收起原文" else "查看引用原文")}
                if(showSource) Text(source,style=MaterialTheme.typography.bodySmall)
            }
            ready?.let { info ->
                Text(info.getString("file")+" · "+info.getLong("size")/1024+" KB，下载可能消耗移动流量")
                XButton("下载或续传",{runTask { withContext(Dispatchers.IO){ office.download(info) } }},enabled=live&&!busy)
            }
            if(live) {
                SectionLabel("本机权限")
                Text(allowed.mapNotNull { permissions[it] }.joinToString(" · ").ifEmpty { "仅连接" })
                Text(caps.optJSONArray("allowed_roots").strings().joinToString("  /  "),color=Xiao.colors.muted)
                if("sync" in allowed) {
                    Tick("自动同步",s.pcSyncEnabled) { c.setSoulSettings(s.copy(pcSyncEnabled=it)) }
                    XButton(if(ui.syncStatus.syncing) "同步中" else "立即同步",{c.syncWithPcNow(true)},enabled=!ui.syncStatus.syncing)
                    if(ui.syncStatus.lastError.isNotBlank()) Text(ui.syncStatus.lastError,color=Xiao.colors.warn)
                }
                if("read" in allowed) {
                    SectionLabel("电脑文件")
                    XTextField(query,{query=it},"文件名关键词",Modifier.fillMaxWidth(),placeholder="留空查看最近文件")
                    XButton("查找文件",{tool("search_workspace_files",JSONObject().put("query",query))},enabled=!busy)
                    files.forEach { file ->
                        val path=file.getString("path")
                        val date=SimpleDateFormat("MM-dd HH:mm",Locale.CHINA).format(Date(file.getLong("modified")*1000))
                        Tick(path+"\n"+date+" · "+file.getLong("size")/1024+" KB",path in selected) {
                            selected=if(it) selected+path else selected-path
                        }
                    }
                    if(selected.isNotEmpty()) {
                        if(selected.size==1) XButton("取回原件",{tool("send_file_to_phone",JSONObject().put("path",selected.first()))},enabled=!busy)
                        XTextField(task,{task=it},"问题或任务",Modifier.fillMaxWidth(),placeholder="总结主要结论，标出出处",minLines=2)
                        if(selected.size==1) XButton("阅读并提问",{
                            tool("read_document_summary",JSONObject().put("path",selected.first()).put("question",task.ifBlank{"概述主要内容"}))
                        },enabled=!busy)
                        if("jobs" in allowed) {
                            Text("后台助手 · 默认 "+caps.optString("default_agent").ifEmpty{"未配置"})
                            caps.optJSONArray("agents").strings().forEach { engine ->
                                Tick(engine,(agent.ifBlank { caps.optString("default_agent") })==engine) { agent=engine }
                            }
                            XButton("提交后台分析",{
                                tool("submit_background_task",JSONObject().put("paths",JSONArray(selected)).put("agent",agent).put("instruction",task))
                            },enabled=!busy&&task.isNotBlank())
                        }
                    }
                }
                if("jobs" in allowed) {
                    SectionLabel("电脑任务")
                    XButton("刷新任务进度",{tool("check_background_tasks")},enabled=!busy,tone=Tone.Ghost)
                    jobs.forEach { job ->
                        Text(job.optString("title")+" · "+job.optString("agent")+" · "+job.optInt("progress")+"%\n"+job.optString("summary"))
                        if(job.has("file")) XButton("取回报告",{tool("send_file_to_phone",JSONObject().put("path",job.getString("file")))},enabled=!busy)
                        if(job.optString("status") in listOf("queued","running")) TextButton({
                            tool("cancel_background_task",JSONObject().put("job_id",job.getString("job_id")))
                        }) {Text("取消任务")}
                    }
                }
            }
        }
    }
    invite?.let { qr ->
        val missing = when {
            roles.isEmpty() -> "请至少选择一项权限"
            "photos" in roles && "sync" !in roles -> "同步原图还需勾选双向同步"
            ("jobs" in roles || "manage" in roles) && "read" !in roles -> "文件管理和后台任务还需勾选读取文件"
            "read" in roles && roots.isEmpty() -> "请至少选择一个可访问目录"
            else -> ""
        }
        AlertDialog(onDismissRequest={if(!busy) invite=null},title={Text("连接 "+qr.optString("name"))},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("选择允许此手机使用的功能。未选中的权限保持关闭。")
                if(s.isPcPluginConfigured) Text("确认后会替换手机上的旧连接。旧设备可在电脑上撤销。",color=Xiao.colors.warn)
                qr.optJSONArray("roles").strings().forEach { r ->
                    Tick(permissions[r] ?: r,r in roles) { roles=if(it) roles+r else roles-r }
                }
                Text("可访问的目录")
                qr.optJSONArray("roots").strings().forEach { root ->
                    Tick(root,root in roots){ roots=if(it) roots+root else roots-root }
                }
                if(missing.isNotEmpty()) Text(missing,style=MaterialTheme.typography.bodySmall)
                else if(error.isNotBlank()) Text(error,color=Xiao.colors.warn)
                if(busy) LinearProgressIndicator()
            }},
            confirmButton={TextButton({runTask {
                val next=withContext(Dispatchers.IO){office.pair(qr,roles,roots)}
                c.setSoulSettings(next)
                invite=null
            }},enabled=!busy && missing.isEmpty()){Text("确认配对")}},
            dismissButton={TextButton({invite=null},enabled=!busy){Text("取消")}})
    }
    pending?.let { p ->
        fun decide(yes:Boolean) {
            pending=null
            runTask {
                val path="/v1/plugin/confirmations/"+p.getString("confirmation_id")+(if(yes) "/approve" else "/reject")
                val result=withContext(Dispatchers.IO){office.call(path)}.optJSONObject("result")
                if(result?.has("excerpts")==true) office.note.value=withContext(Dispatchers.IO){office.answer(result,result.getString("question"))}
                else if(yes) office.note.value="已提交，可在电脑任务中查看进度"
            }
        }
        AlertDialog(onDismissRequest={decide(false)},title={Text("本次资料授权")},
            text={Text(p.getString("summary"),Modifier.verticalScroll(rememberScrollState()))},
            confirmButton={TextButton({decide(true)}){Text("同意并开始")}},
            dismissButton={TextButton({decide(false)}){Text("拒绝")}})
    }
    if(forget) AlertDialog(onDismissRequest={forget=false},title={Text("解除配对？")},
        text={Text("删除本机连接密钥。可在电脑端撤销设备和停止运行中的任务。")},
        confirmButton={TextButton({
            forget=false
            c.setSoulSettings(s.copy(pcPluginEnabled=false,pcPluginToken="",pcPluginUrl="",pcPluginName="",pcSyncEnabled=false,pcLastSyncMs=0))
            scope.launch(Dispatchers.IO) {
                if(live) runCatching { office.call("/unpair",JSONObject(),s.pcPluginToken) }
                office.disconnect(s.pcPluginToken,true)
            }
        }){Text("解除")}},dismissButton={TextButton({forget=false}){Text("取消")}})
}
