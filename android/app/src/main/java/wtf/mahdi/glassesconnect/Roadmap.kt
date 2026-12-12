package wtf.mahdi.glassesconnect

/** GlassSoul 镜灵应用内功能清单。 */
object Roadmap {
    enum class Status(val label: String) { Done("已完成"), Untested("已实现（待实机验证）"), Todo("计划中") }
    data class Item(val title: String, val status: Status, val note: String)

    val items = listOf(
        Item("四底栏陪伴主页与 Q 版大肥鱼三态舞台", Status.Done, "默认首页直达镜灵（镜灵 / 回忆 / 眼镜 / 设置），支持展开/紧凑/极简三态自适应、摸鱼互动与整碗庆祝动效。"),
        Item("Phone-First 开箱跳过眼镜配对", Status.Done, "首次启动可直接点「先用手机养鱼，稍后再连眼镜」体验手机打字与发图陪伴，随时再绑定眼镜。"),
        Item("手机直连独立主脑（DeepSeek / 兼容 OpenAI）", Status.Done, "零电脑、零公网域名，支持 SSE 流式回复、Function Calling 工具循环、自定义视觉回退与统一相册问图。"),
        Item("小米 MiMo-V2.5-TTS 真流式 PCM16 语音合成", Status.Done, "默认使用 mimo_default，可切换官方音色，支持 24 kHz PCM16 流式播放和自适应缓冲。"),
        Item("多引擎 TTS 与无污染草稿试听", Status.Done, "支持小米 MiMo、BreezeBlue、自定义 HTTP（含硅基流动 CosyVoice2 一键预设）与离线系统 TTS，试听不误存草稿。"),
        Item("本地 SQLite FTS4 活记忆、视觉相册与《镜灵日记》", Status.Done, "中文分词毫秒召回、第一视角拍照记忆、夜间自动去重整理与梦境碎片。"),
        Item("3 维心境引擎、干饭账本与严格防社死主动陪伴", Status.Done, "精力/余温/心情联动语气、白饭消耗账本与余额查询、未知佩戴与路由变动保守降级静默通知。"),
        Item("可选 PC 插件（扫码 / mDNS）与双向增量同步", Status.Done, "电脑关机不影响手机独立运行；连上后可调用桌面工具、高危确认横幅与双向同步记忆。"),
        Item("语音链路延迟遥测（P50 / P95）", Status.Done, "按回合记录 VAD / ASR / LLM 首字 / TTS 首包 / 全回合耗时并在开发者页实时统计。"),
        Item("经典蓝牙 RFCOMM（SPP UUID 1101）与加密会话", Status.Done, "WearTransport（CRC16/ACK/NAK）、WearAuthV2 双向认证与 AES-CTR 会话加密。"),
        Item("应用内获取小米云端 encrypt_key 与全新绑定", Status.Done, "内置小米账号登录、二次验证、设备列表读取与免官方 App 重置绑定。"),
        Item("电量、佩戴状态与眼镜硬件设置读写", Status.Done, "主动与被动上报电量/佩戴态，可视化修改相机/手势/语音唤醒等设置并回读校验。"),
        Item("纯 Kotlin mSBC 语音解码与 AI 蓝牙快拍", Status.Done, "无需原生 so 库解码 16kHz 眼镜语音，支持 Aivs MultiModal 快速抓拍识图并熄灯。"),
        Item("Wi-Fi Direct 全尺寸眼镜相册与录音同步", Status.Done, "常驻收进「眼镜」页，手机建热点高速拉取原图、MP4 与 Opus 录音，不删眼镜原文件。"),
        Item("RTMP 直播推流与手机端实时预览", Status.Done, "内置纯 Kotlin RTMP 接收端（:1935）与硬件解码预览，支持配置眼镜 Wi-Fi。"),
        Item("后台常驻服务与断线自动重连", Status.Done, "前台服务、退避重连、蓝牙唤醒、伴随设备关联与唤醒锁保活。"),
        Item("媒体文件摘要", Status.Untested, "Media id 14 摘要接口。"),
        Item("SPP v1 协议帧与 AES-CCM", Status.Todo, "仅当旧固件回报协议 v1 时需要。"),
        Item("多帧合成照片（MFNR / LLHDR）与陀螺仪防抖", Status.Todo, "当前保留单帧原图与原始 MP4，未在手机端执行多帧融合或 EIS。"),
        Item("固件更新（OTA）", Status.Todo, "风险较高，暂不提供刷写，建议关闭自动升级。"),
    )
}
