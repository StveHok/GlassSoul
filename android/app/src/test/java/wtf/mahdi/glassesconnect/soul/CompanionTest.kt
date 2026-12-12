package wtf.mahdi.glassesconnect.soul

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import wtf.mahdi.glassesconnect.soul.companion.*
import wtf.mahdi.glassesconnect.soul.asr.encodePcm16MonoWav
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient

class CompanionTest {
    @get:Rule val folder=TemporaryFolder()
    private fun store()=PrivateBook(folder.newFolder())

    @Test fun posterNeedsExplicitYearAndValidTime() {
        assertTrue(SightRules.dates("2月3日 14:00").isEmpty())
        assertTrue(SightRules.dates("2027年2月29日 14:00").isEmpty())
        assertEquals(listOf("2028-02-29 15:30","2028-03-02 10:00"),
            SightRules.dates("2028年2月29日 下午3点半\n2028/03/02 10:00"))
        assertFalse(SightRules.needsImage("明天上午九点提醒我开会"))
        assertTrue(SightRules.needsImage("这场活动提前半小时提醒我"))
    }

    @Test fun selectCorrectAndConfirmOnce() {
        val events=mutableListOf<Long>()
        val desk=Sight(store(),{"分享会\n2098-12-31 18:30\n2099年1月1日 00:15"},{_,_->error("offline")},{_,_,t->events+=t},{})
        desk.photo(byteArrayOf(1),"看这张海报提前半小时提醒我",false)
        assertNull(desk.draft.value!!.alarm)
        desk.answerDraft("第二场")
        desk.answerDraft("改成提前一个小时")
        val draft=desk.draft.value!!
        assertEquals("2098-12-31 23:15",dateText(draft.alarm!!))
        desk.answerDraft("好的。")
        desk.confirm(draft)
        assertEquals(listOf(draft.alarm),events)
        desk.photo(byteArrayOf(2),"设提醒",false)
        desk.answerDraft("取消")
        assertNull(desk.draft.value)
    }

    @Test fun cachedTextAndExplicitTopicChanges() {
        var count=0
        val desk=Sight(store(),{count++; "周末讲座"},{_,_->"model"},{_,_,_->},{})
        val bytes=byteArrayOf(1,2)
        desk.photo(bytes,"读文字",false)
        assertTrue(desk.canFollow("那地点在哪呢"))
        assertFalse(desk.canFollow("重新拍一张"))
        assertFalse(desk.canFollow("明天会下雨吗？"))
        assertFalse(desk.canFollow("现在几点了"))
        desk.photo(bytes,"继续读文字",false)
        assertEquals(1,count)
        desk.reset()
        assertFalse(desk.canFollow("那地点在哪呢"))
        desk.photo(byteArrayOf(3),"读文字",false)
        assertEquals(2,count)
    }

    @Test fun noImplicitSavingAndNoCrossTalkBetweenObjects() {
        val book=store()
        val desk=Sight(book,{"数字 083"},{_,_->"窗边"},{_,_,_->},{})
        desk.photo(byteArrayOf(1),"记住我把钥匙放这了",true)
        assertTrue(desk.entries().isEmpty())
        desk.confirm(desk.draft.value!!.copy(title="家门钥匙"))
        desk.photo(byteArrayOf(2),"记住车钥匙放这里",true)
        desk.answerDraft("确认")
        assertTrue(desk.lookup("钥匙在哪")!!.contains("多条"))
        assertTrue(desk.lookup("车钥匙在哪里")!!.contains("窗边"))
        desk.photo(byteArrayOf(3),"记住取件码",false)
        assertTrue(desk.confirm(desk.draft.value!!.copy(detail="008",expires="2000-01-01 00:00")).contains("未来"))
        assertEquals(2,desk.entries().size)
    }

    @Test fun pickupPreservesZeroAndRejectsAmbiguity() {
        assertEquals("003-092",SightRules.pickup("取件码：003-092"))
        assertNull(SightRules.pickup("取件码 0001\n取件码 0002"))
        assertNull(SightRules.pickup("客服电话 13211111111"))
    }

    @Test fun replacementDoesNotResurrectOldSpot() {
        val data=store()
        var number="088"
        val desk=Sight(data,{""},{_,_->"蓝区 $number"},{_,_,_->},{})
        desk.photo(byteArrayOf(1),"记住我车停这儿",true)
        desk.answerDraft("是083，不是088")
        desk.answerDraft("确认")
        assertTrue(desk.lookup("车停哪了")!!.contains("083"))
        number="007"
        desk.photo(byteArrayOf(2),"记住我车停这儿",true)
        desk.answerDraft("确认")
        assertTrue(desk.lookup("我的车在哪里")!!.contains("007"))
        assertEquals(1,desk.entries().count { it.getBoolean("active") })
        val id=desk.entries().first().getString("id")
        desk.remove(id,true)
        assertFalse(desk.lookup("车停在哪")!!.contains("083"))
        assertFalse(data.root.resolve("$id.jpg").exists())
    }

    @Test fun filtersPrivateEventsAndCrossYearWeeks() {
        val start=weekStart(SightRules.parse("2027-01-01 13:00")!!)
        assertEquals("2026-12-28 00:00",dateText(start))
        val moments=listOf("小明散步","取件码 2003","今天去爬山","今天去爬山！","新年快乐","会议录音","听音乐").mapIndexed { i,t ->
            Moment("m$i",start+1000*i,t)
        }
        assertEquals(listOf("m2","m4"),selectWeek(moments,start,setOf("m6"),listOf("小明")).map { it.key })
        assertTrue(selectWeek(moments,start,setOf("2026-12-28"),emptyList()).isEmpty())
    }

    @Test fun autoWeekStaysOfflineAndDoesNotOverwriteEdits() = runBlocking {
        val start=weekStart(System.currentTimeMillis())
        val sources=listOf(Moment("abc",start,"下周计划爬山"),Moment("def",start+8000,"一起去图书馆"))
        val week=Weeks(store(),this,{SoulSettings()},OpenAiCompatClient(OkHttpClient()),{})
        suspend fun refresh() {
            week.generate(sources,start,true)
            withTimeout(3000) { week.busy.first { !it } }
        }
        refresh()
        week.update(start,"abc","新的计划")
        refresh()
        assertEquals("新的计划",week.read(start).getJSONArray("cards").getJSONObject(0).getString("line"))
        week.exclude(start,"abc")
        refresh()
        assertEquals("def",week.read(start).getJSONArray("cards").getJSONObject(0).getString("key"))
        week.delete(start)
        refresh()
        assertEquals(0,week.read(start).getJSONArray("cards").length())
    }

    @Test fun hourOfPcmHasContiguousMarkersAndNoDrift() {
        var last=0L
        var count=0
        val s=Segmenter { i,from,to,data ->
            assertEquals(count++,i)
            assertEquals(last,from)
            assertEquals(320000,data.size)
            last=to
        }
        repeat(3600*16000) { s.sample(100,16000) }
        s.flush()
        assertEquals(180,count)
        assertEquals(3600000L,last)
    }

    @Test fun handlesTailAndDifferentSampleRates() {
        for(hz in listOf(8000,44100,48000)) {
            var end=0L
            val s=Segmenter { _,_,to,_-> end=to }
            repeat(21*hz+hz/2) { s.sample(-100,hz) }
            s.flush()
            assertEquals(21500L,end)
        }
    }

    @Test fun perMeetingAuthorizationRetryAndResumption() = runBlocking {
        val server=MockWebServer()
        server.start()
        try {
            val store=store()
            var s=SoulSettings(asrBaseUrl=server.url("/v1").toString(),llmBaseUrl=server.url("/v1").toString(),
                llmApiKey="test",asrApiKey="test",llmModel="example")
            val service=Meetings({null},store,this,{s},OkHttpClient(),{},{_,_->},
                decode={ _,_,consume ->
                    repeat(2) { i-> consume(i,i*20000L,(i+1)*20000L,encodePcm16MonoWav(ShortArray(16000){42})) }
                })
            val a="meeting_a"
            val b="meeting_b"
            listOf(a,b).forEach { id->store.update(id) { it.put("id",id).put("duration",40000L) } }
            suspend fun runMeeting(id:String) {
                service.run(id)
                withTimeout(6000) { service.busy.first { it==null } }
            }
            runMeeting(a)
            assertEquals(0,server.requestCount)
            service.approve(a,s)
            server.enqueue(MockResponse().setBody("""{"text":"我们一起复习"}"""))
            server.enqueue(MockResponse().setResponseCode(500))
            runMeeting(a)
            assertEquals(2,server.requestCount)
            assertFalse(store.get(a).optBoolean("complete"))
            server.enqueue(MockResponse().setBody("""{"text":"周五交作业"}"""))
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"{\"items\":[{\"i\":1,\"text\":\"周五交作业\"},{\"i\":999,\"text\":\"invalid\"}],\"todos\":[]}"},"finish_reason":"stop"}]}"""))
            runMeeting(a)
            assertEquals(4,server.requestCount)
            val facts=store.get(a).getJSONArray("summary")
            assertEquals(1,facts.length())
            assertEquals(20000L,facts.getJSONObject(0).getLong("from"))
            repeat(3) { assertTrue(server.takeRequest().path!!.endsWith("audio/transcriptions")) }
            val req=server.takeRequest()
            assertTrue(req.path!!.endsWith("chat/completions"))
            assertTrue(req.body.readUtf8().contains("周五交作业"))
            runMeeting(b)
            s=s.copy(asrModel="changed")
            runMeeting(a)
            assertEquals(4,server.requestCount)
        } finally { server.shutdown() }
    }
}
