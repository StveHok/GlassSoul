# GlassSoul 镜灵

**给小米 AI 眼镜养一条会记事的鱼。** 镜灵是一款 Android 陪伴应用，主角「大肥鱼」会在海边的窗台上等你。没戴眼镜时，可以用手机发图、记车位、看周记。配好眼镜和语音服务后，还可以边走边聊、看图提问。电脑插件按需安装。

<p align="center">
  <img src="docs/images/day.webp" width="31%" alt="白天，镜灵首页的大肥鱼向你挥手">
  <img src="docs/images/glasses.webp" width="31%" alt="眼镜页，未配对时显示设置入口和操作按钮">
  <img src="docs/images/night.webp" width="31%" alt="夜晚，大肥鱼抱着鲸鱼玩偶坐在窗边">
</p>

<p align="center"><sub>1.1.0 · Android 模拟器截图 · 眼镜尚未连接</sub></p>

[手机上手](android/README.md) · [连接电脑](pc/README.md) · [工作原理](docs/architecture.md) · [数据与授权](docs/privacy.md) · [版本与验证](CHANGELOG.md) · [许可与来源](NOTICE.md)

## 先试一件身边的小事

打开镜灵，在引导页选「先用手机养鱼，稍后再连眼镜」。准备一张只含楼层和车位号的照片，试着让大肥鱼记住它。

1. 在「镜灵」页点输入框左侧的图片按钮，选图后点「记车位」，再点发送。
2. 点「核对」，看清楼层和编号，必要时手动改正，然后「确认保存」。
3. 回来时在输入框问「车停在哪？」。点「详情」能看到当时的照片。也可从「回忆 → 相册 → 停车与找物」查找、修正或标记已取走。

没有配置视觉服务时，这个流程可以用本机中英文识字。它查找你保存的记录，不会跟踪车辆。自由聊天、语音识别和云端看图需要自行配置相应服务。

## 按需要接入

| 想做的事 | 从哪里开始 | 需要准备 |
| --- | --- | --- |
| 摸一下大肥鱼、切换昼夜、管理清单、看本机摘录 | 镜灵、回忆 | Android 7.0 或更高版本 |
| 聊天、切换人格、总结日记 | 设置 → 大模型、视觉与语音合成 | DeepSeek 或兼容 OpenAI 的服务 |
| 朗读答复、戴眼镜对话 | 设置 → 语音合成、语音识别 | 系统 TTS 或自选语音服务。眼镜语音输入另需 ASR |
| 第一视角拍摄、媒体同步、看图提问 | 眼镜 → 去设置 | 兼容的小米 AI 眼镜、配对密钥和必要权限。看图问答另需视觉模型 |
| 给录音标重点、生成纪要、提取待办 | 眼镜 → 会议与学习 | 本机音频或眼镜录音。转写和总结需授权 ASR 和大模型 |
| 从电脑取原件、阅读文档、提交后台分析 | 设置 → 我的电脑 | 可选 Windows 插件。按任务授权目录、权限与服务 |

大肥鱼的「干饭」按模型用量折算，和账单金额分开。主动陪伴可暂停，手动试听和重播可能经手机扬声器播放。录音、拍摄和处理他人资料前，请先取得同意。

## 从源码运行

下载或克隆本仓库后，使用 Android Studio 打开 [android/](android/)，或从仓库根目录在 PowerShell 执行以下命令。需要 Android SDK 37 和可用的 JDK，首次构建还会下载 Gradle 工具链与依赖。

```powershell
Set-Location android
.\build_local.ps1 :app:assembleDebug
adb install .\app\build\outputs\apk\debug\app-debug.apk
```

包名为 `com.glasssoul.app`。已有同包名版本时，请先核对签名并备份需要的资料。仓库不提供原作者个人签名密钥。更多环境设置、macOS / Linux 命令和故障排查见[构建指南](android/README.md#从源码构建)。

## 可选的 Windows 插件

在电脑上只选择愿意分享的文件夹，生成一次性配对码。手机扫码后再次选择目录和权限。局域网取文件无需模型账号。P2P 可以尝试跨网连接，可用性取决于两端网络与中继。详见[首次配对和撤销授权](pc/README.md)。

<details>
<summary>查看 Windows 配对界面</summary>

![Windows 插件的连接方式、目录和权限，未显示任何配对码](docs/images/windows.png)

</details>

## 项目状态

这里是 **1.1.0 的私有整理版**，尚无公开下载或正式签名发布。Android 客户端基于 [XiaoLink](https://github.com/mahdi-malv/xiaolink) 开发，沿用 [GPL v3](android/LICENSE)。Windows 插件、角色图、字体、模型和音色的来源与许可分别记录在 [NOTICE.md](NOTICE.md)。欢迎先阅读[贡献和测试说明](CONTRIBUTING.md)。

镜灵是独立的社区项目，与小米公司没有官方关联。设备通信代码用于互操作。眼镜功能可能受固件、地区、权限和系统后台策略影响，请勿让多个应用同时接管同一副眼镜。
