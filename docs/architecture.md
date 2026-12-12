# 镜灵的工作原理

[项目首页](../README.md) · [手机设置](../android/README.md) · [电脑配对](../pc/README.md)

手机是主入口。日常使用无需在电脑启动网关。下图中的每条网络路径都对应一种独立能力。

```mermaid
flowchart LR
    G["小米 AI 眼镜"] <-->|"蓝牙控制、音频与 Wi-Fi 媒体"| M["Android · 镜灵"]
    M -->|"文字、图片或音频，按功能选择"| S["已配置的模型、ASR、TTS 服务"]
    M <-->|"本机读写"| L["记忆、日记、清单、专用记录"]
    M <-->|"局域网或 P2P 配对"| P["Windows 插件"]
    P -->|"用户授权的文件夹"| F["文档和下载原件"]
    P -->|"用户确认的任务摘录"| A["电脑助手或兼容 API"]
```

## 三条值得先读的调用路径

**文字和眼镜对话。** [GlassesController](../android/app/src/main/java/wtf/mahdi/glassesconnect/GlassesController.kt) 管理连接、界面状态和服务生命周期。[StandaloneBrain](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/StandaloneBrain.kt) 处理输入，决定是否执行本地指令或请求模型。眼镜语音还经过 [ASR](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/asr/)。需要播报时，按当前人格及全局配置选用 [TTS](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/tts/)。

**照片和位置。** [Sight](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/companion/Sight.kt) 解析「记车位」等意图，按配置使用本机识字或视觉服务，生成可编辑草稿。确认后的找物记录由 [PrivateBook](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/companion/PrivateBook.kt) 管理，与普通相册和聊天历史分开。周记与会议也在 [companion](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/companion/) 内实现。记忆、人格和日常检索见 [memory](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/memory/)。

**电脑伴读。** [Android 配对与传输](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/pc/) 连接 [Windows Link](../pc/app/link/)。扫码建立身份，电脑限定可选范围，手机确认具体权限。取文件按偏移传输，完成后校验摘要。伴读把选中的摘录交给手机模型。电脑后台任务经 [jobs.py](../pc/app/link/jobs.py) 交给所选助手，结果写进授权目录。

## 其他入口

| 路径 | 用途 |
| --- | --- |
| [ui](../android/app/src/main/java/wtf/mahdi/glassesconnect/ui/) | Compose 页面、海窗角色动画、设置和导航 |
| [bluetooth](../android/app/src/main/java/wtf/mahdi/glassesconnect/bluetooth/) 与 [protocol](../android/app/src/main/java/wtf/mahdi/glassesconnect/protocol/) | 眼镜蓝牙链路、加密会话和设备指令 |
| [SoulSettings](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/SoulSettings.kt) | 服务地址、凭据处理、音色、主动陪伴和持久化配置 |
| [proactive](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/proactive/) | 主动陪伴触发、免打扰和音频输出条件 |
| [pc/mirror.pyw](../pc/mirror.pyw) | Windows 桌面入口 |
| [pc/app/main.py](../pc/app/main.py) | 历史 HTTP 网关兼容入口。与桌面插件分开启动，配对码不通用 |

变更数据结构时，请同时检查两端的同步字段、删除标记和权限。设备专用资料默认不属于普通记录同步范围，新增字段时须单独判断。
