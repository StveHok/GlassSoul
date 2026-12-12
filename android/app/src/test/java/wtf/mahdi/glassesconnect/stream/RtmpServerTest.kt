package wtf.mahdi.glassesconnect.stream

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class RtmpServerTest {
    @Test fun amf0RoundTrip() {
        val bytes = Amf0.encode("connect", 1, mapOf("app" to "live", "n" to 2.5, "ok" to true), null)
        assertEquals(listOf("connect", 1.0, mapOf("app" to "live", "n" to 2.5, "ok" to true), null), Amf0.decode(bytes))
    }

    @Test fun flvAvcConfigAndFrame() {
        val sps = byteArrayOf(0x67, 1, 2); val pps = byteArrayOf(0x68, 3)
        val record = byteArrayOf(1, 0x64, 0, 0x1f, 0xff.toByte(), 0xe1.toByte(), 0, 3) + sps + byteArrayOf(1, 0, 2) + pps
        val cfg = Flv.parseVideo(byteArrayOf(0x17, 0, 0, 0, 0) + record) as Flv.Config
        assertEquals(Flv.Codec.AVC, cfg.codec); assertEquals(4, cfg.lengthSize)
        assertArrayEquals(sps, cfg.nalus[0]); assertArrayEquals(pps, cfg.nalus[1])
        val frame = Flv.parseVideo(byteArrayOf(0x17, 1, 0, 0, 0, 0, 0, 0, 2, 0x65, 9)) as Flv.Frame
        assertTrue(frame.key)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 9), Flv.annexB(frame.data, 4))
    }

    @Test fun flvAacConfigFrameAndUnsupported() {
        // 0xAF = AAC (10), 44kHz flag, 16-bit, stereo; 0x00 = AudioSpecificConfig; 0x11 0x90 = AAC-LC, 48 kHz, stereo.
        val cfg = Flv.parseAudio(byteArrayOf(0xaf.toByte(), 0x00, 0x11, 0x90.toByte())) as Flv.AudioConfig
        assertEquals(48_000, cfg.sampleRate)
        assertEquals(2, cfg.channels)
        assertArrayEquals(byteArrayOf(0x11, 0x90.toByte()), cfg.specConfig)

        val frame = Flv.parseAudio(byteArrayOf(0xaf.toByte(), 0x01, 0x21, 0x00, 0x49)) as Flv.AudioFrame
        assertArrayEquals(byteArrayOf(0x21, 0x00, 0x49), frame.data)

        // soundFormat 2 = MP3 (unsupported)
        val unsup = Flv.parseAudio(byteArrayOf(0x2f, 0x00, 0x01)) as Flv.UnsupportedAudio
        assertEquals("codec id 2", unsup.what)

        assertNull(Flv.parseAudio(byteArrayOf(0xaf.toByte())))
        assertNull(Flv.parseAudio(byteArrayOf(0xaf.toByte(), 0x01)))
    }

    /** Real client: ffmpeg pushes a short H.264 (legacy FLV) or H.265 (enhanced RTMP) test stream. Skipped without ffmpeg. */
    private fun pushWithFfmpeg(port: Int, encoder: String, withAudio: Boolean = false): Triple<List<String>, List<Flv.Video>, List<Flv.Audio>> {
        val ffmpeg = listOfNotNull(
            System.getenv("FFMPEG_BINARY")?.takeIf { it.isNotBlank() },
            "/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg", "/usr/bin/ffmpeg",
        ).firstOrNull { java.io.File(it).run { isAbsolute && isFile && canExecute() } }
        assumeTrue("Set FFMPEG_BINARY to the full path of ffmpeg to run RTMP tests", ffmpeg != null)
        val events = CopyOnWriteArrayList<String>()
        val videos = CopyOnWriteArrayList<Flv.Video>()
        val audios = CopyOnWriteArrayList<Flv.Audio>()
        val server = RtmpServer(port, object : RtmpServer.Listener {
            override fun onLog(line: String) { println(line) }
            override fun onPublish(client: String, app: String, stream: String) { events += "publish $app/$stream" }
            override fun onMetadata(values: Map<String, Any?>) { events += "meta ${values["width"]}x${values["height"]}" }
            override fun onVideo(timestamp: Long, data: ByteArray) { Flv.parseVideo(data)?.let(videos::add) }
            override fun onAudio(timestamp: Long, data: ByteArray) { Flv.parseAudio(data)?.let(audios::add) }
            override fun onDisconnect() { events += "disconnect" }
        })
        server.start()
        try {
            val cmd = mutableListOf(ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=15")
            if (withAudio) cmd += listOf("-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-ac", "2", "-c:a", "aac")
            cmd += listOf("-t", "2", "-c:v", encoder, "-g", "15", "-pix_fmt", "yuv420p", "-f", "flv", "rtmp://127.0.0.1:$port/live/test")
            val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val output = p.inputStream.bufferedReader().readText()
            assertTrue("ffmpeg timeout", p.waitFor(30, TimeUnit.SECONDS))
            assertEquals("ffmpeg failed: $output", 0, p.exitValue())
            Thread.sleep(300)
        } finally { server.stop() }
        return Triple(events, videos, audios)
    }

    @Test fun ffmpegPublishesH264() {
        val (events, videos, audios) = pushWithFfmpeg(19350, "libx264", withAudio = true)
        assertTrue(events.toString(), "publish live/test" in events)
        assertTrue(events.toString(), "meta 320.0x240.0" in events)
        val cfg = videos.filterIsInstance<Flv.Config>().first()
        assertEquals(Flv.Codec.AVC, cfg.codec)
        assertEquals(listOf(7, 8), cfg.nalus.map { it[0].toInt() and 31 })
        val frames = videos.filterIsInstance<Flv.Frame>()
        assertEquals(30, frames.size)
        assertTrue(frames.first().key)
        val annexB = Flv.annexB(frames.first().data, cfg.lengthSize)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1), annexB.copyOfRange(0, 4))

        val audioCfg = audios.filterIsInstance<Flv.AudioConfig>().first()
        assertEquals(48_000, audioCfg.sampleRate)
        assertEquals(2, audioCfg.channels)
        assertTrue("expected AAC frames", audios.filterIsInstance<Flv.AudioFrame>().size > 20)
    }

    @Test fun ffmpegPublishesH265() {
        val (_, videos, _) = pushWithFfmpeg(19351, "libx265")
        val cfg = videos.filterIsInstance<Flv.Config>().first()
        assertEquals(Flv.Codec.HEVC, cfg.codec)
        // VPS 32, SPS 33, PPS 34 (x265 also adds a prefix SEI 39).
        assertEquals(listOf(32, 33, 34), cfg.nalus.map { (it[0].toInt() shr 1) and 63 }.take(3))
        assertEquals(30, videos.filterIsInstance<Flv.Frame>().size)
    }
}
