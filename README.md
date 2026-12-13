# GlassSoul 镜灵

**在小米 AI 眼镜里，养一条会记事的大肥鱼。**

出门拍日落，双手正忙着收相机，镜腿里传来一句「提醒时间到了，带上备用电池」。到了车站，你看着站牌问她末班车几点。周日翻开周记，还能听她读起那天的海。

镜灵装在 Android 手机上。眼镜负责收音、拍摄和播报，手机负责对话、记忆和提醒。你可以自己选模型和声音，也可以把手机留在口袋里，接着上一句往下聊。

**日常管理眼镜，镜灵可以替代官方的「小米眼镜」App。** 你可以把眼镜里的照片、视频和录音直接导入手机，也能调整录像时长、拍摄按键和录音手势，无需配置 AI 模型。

| [下载 Android APK](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul.apk) | [下载 Windows 安装版](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul-PC-Setup-x64.exe) | [下载 Windows 便携版](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul-PC-Portable-x64.zip) |
| :---: | :---: | :---: |
| Android 7.0 及以上 · 装在手机上 | Windows 10 / 11 x64 · 安装向导 | Windows 10 / 11 x64 · 完整解压运行 |

**日常使用只需下载 Android 版。** 想取电脑文件或提交后台任务，再任选一个 Windows 版本，无需安装 Python。

[最新版本与校验文件](https://github.com/StveHok/GlassSoul/releases/latest) · [更新记录](CHANGELOG.md)

<p align="center">
  <img src="docs/images/day.webp" width="31%" alt="白天的海窗和镜灵对话入口">
  <img src="docs/images/glasses.webp" width="31%" alt="眼镜页的连接状态、拍摄与常用操作">
  <img src="docs/images/night.webp" width="31%" alt="夜晚的大肥鱼抱着小鲸鱼">
</p>

<p align="center"><sub>Android 模拟器截图 · 截图时未连接眼镜 · 眼镜通过声音反馈</sub></p>

[安装与配对](#安装与配对) · [眼镜相册与设置](#眼镜相册与设置) · [对话和声音](#对话和声音) · [戴上眼镜试一周](#戴上眼镜试一周) · [镜灵 PC](#镜灵-pc) · [常见问题](#常见问题) · [开发与许可](#开发与许可)

## 安装与配对

准备一部 **Android 7.0 或更高版本**的手机、兼容的小米 AI 眼镜和绑定这副眼镜的小米账号。聊天和云端语音服务需要自备 API Key。日常使用无需电脑。

1. **安装镜灵。** 用手机打开[最新发行版](https://github.com/StveHok/GlassSoul/releases/latest)，展开 **Assets**，点 `GlassSoul.apk`，核对应用名 **GlassSoul 镜灵** 后安装。带 `.sha256` 后缀的文件用于校验，Source code 是源码。
2. **配对蓝牙。** 眼镜开机，在手机系统蓝牙里完成配对。先断开其他正在接管眼镜的应用。
3. **选中眼镜。** 首次打开镜灵，点「登录小米账号」，按提示完成验证。核对设备名，在账号设备列表中选择这副眼镜。已有配对密钥可手动填写。跳过引导后从「眼镜 → 去设置」返回。
4. **允许连接。** 到「后台保活与权限」授予附近设备和通知权限。较旧的 Android 版本可能提示位置权限。点「立即连接」，回「眼镜」页确认「接管眼镜」已开启，状态显示「已连接」。

> **装过早期调试包？** 从 v1.1.1 开始，GitHub 发行包使用独立签名。与早期调试包同名但签名不同，无法直接覆盖。卸载可能清除聊天、记忆和设置。请先保留需要的数据，或用另一台设备体验。

<details>
<summary>对照截图找入口 · 登录、后台权限、MiMo 音色</summary>

<p align="center">
  <img src="docs/images/login.png" width="31%" alt="小米登录与已有密钥入口">
  <img src="docs/images/permissions.png" width="31%" alt="选择眼镜、附近设备与通知权限、忽略电池优化">
  <img src="docs/images/mimo.png" width="31%" alt="小米 MiMo 切换音色，已选 mimo_default">
</p>

</details>

## 眼镜相册与设置

连接后，打开「眼镜」页就能查看电量，也能用手机控制眼镜拍照、录像和录音。

- **导入照片、视频和录音。** 点「同步到手机」，眼镜里的原文件会保留。打开「眼镜相册」查看照片和视频，切到「录音」就能回听。同步需要 **Android 10 或更高版本**，手机还需支持 Wi-Fi 直连（Wi-Fi Direct）。
- **修改眼镜设置。** 在「常用设置」里调整单次录像时长，或把拍摄键改成「单击录像 / 长按拍照」。点「全部设置」还能调整录音手势、麦克风收音方向和佩戴检测。可用选项随眼镜固件而异。

## 对话和声音

以下是教程使用的一组配置，可以逐项替换。每家服务的密钥只填在对应服务里。**先试文字，再试语音**，哪一步没通很容易分辨。

| 在「设置」中打开 | 选择与填写 | 怎么验证 |
| --- | --- | --- |
| 大模型、视觉与语音合成 | 选 [DeepSeek](https://platform.deepseek.com/api_keys)，LLM Base URL 填 `https://api.deepseek.com`，主模型名称手动填 `deepseek-flash`，填入 LLM API Key，开启「主模型原生支持识图」 | 点「保存全部设置」，回首页发「给我的海边相册起个四字名字」 |
| 语音识别 | 选 [硅基流动](https://cloud.siliconflow.cn/account/ak)，ASR Base URL 填 `https://api.siliconflow.cn/v1`，模型填 `FunAudioLLM/SenseVoiceSmall`，语言填 `zh`，填入 ASR API Key | 保存后触发镜腿收音，说一句话，查看手机上的转写 |
| 语音合成 | 选[小米 MiMo](https://mimo.mi.com/)，填入 MiMo API Key，在「切换音色」里选 `mimo_default`。应用使用 `mimo-v2.5-tts` | 点「试听」，听到声音后保存设置 |

- **想连续追问**，在大模型设置页打开「连续对话」。戴好眼镜，按设备支持的手势触发收音，等大肥鱼答完再接着说。
- **换了模型**，先查[模型的图片输入能力](https://api-docs.deepseek.com/zh-cn/quick_start/pricing/)。纯文字模型请关闭原生识图，另填「视觉回退模型」。如果看见旧预设 `deepseek-chat`，可在名称框手动改成上表的示例。
- **换个声音**，可以用 Android 系统 TTS，或选择 [BreezeBlue](https://breezeblue.ai/) 并填写 API Key 和 Voice ID，也支持自定义 HTTP。BreezeBlue 可能消耗积分。小米对该 TTS 模型的免费活动有时限，使用前请查看[官方计费页](https://mimo.mi.com/docs/zh-CN/price/pay-as-you-go)。

## 戴上眼镜试一周

### 周三，告诉她你喜欢什么

> 「记住，我去海边最爱拍日落，尤其是太阳刚下去、天还亮着的那几分钟。」

在「大模型、视觉与语音合成 → 随身工具与长期记忆」打开本地记忆和对话后自动提炼。说完后到 **回忆 → 记忆 → 长期记忆** 看看她记下了什么。提炼会在后台进行，遗漏时可以手动补一条，也能删除不想留下的内容。

### 周五，让她主动打招呼

点「设置」顶部的人格卡，进入「人格、心境与主动陪伴」。启用主动陪伴，设好早晚时间，点「应用早晚问候时间」。也可以开启「久别重新佩戴问候」。先点「试播一条主动问候」听听效果，实际问候还会受勿扰时段和设备状态影响。

### 周六，带着相机出门

| 你可以这样说 | 去哪里查看 |
| --- | --- |
| 「帮我加条待办，给相机电池充电。」 | 回忆 → 清单 → 待办事项。充好电后勾掉 |
| 「今天下午四点半，提醒我带上备用电池。」 | 回忆 → 清单 → 语音定时提醒。核对日期和时间，确保手机允许后台运行 |
| 「还记得我去海边最爱拍什么吗？」 | 回忆 → 记忆。看看她能否想起周三那句话 |
| 「帮我看看眼前这块站牌，回市区的末班车是几点？」 | 也可用「眼镜 → 看图提问 → 用眼镜拍照并提问」。对照原图确认方向和时间 |
| 「拍下来记住，天还亮着，海已经蓝了。」 | 回忆 → 相册。停车位置和随手放下的物品也可以单独记录 |

### 周日，听她读一周的故事

打开 **回忆 → 足迹 → 写一篇今日日记**，也可以在「足迹」里点「翻开周记」。选好周次，排除不想写入的人物、日期或片段，再点「生成周记」。点回忆下方的时间能回到当时的对话，点「听大肥鱼读周记」可以听她朗读。

### 开会或上课时

在「眼镜」页开始录音，听到重点就做标记。同步录音后，进入「会议与学习」导入音频，核对本场标记，再用已配置的语音识别和大模型生成纪要、提取待办。也可以直接导入本机音频。每场会议首次上传前会请求确认。录音和拍摄前请先取得相关人员同意。

## 镜灵 PC

如果回程车票和行程表在 Windows 电脑上，可以只共享一个「行程资料」文件夹。手机端的普通对话、拍照和周记都能独立使用。

1. 运行[安装向导](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul-PC-Setup-x64.exe)，或完整解压[便携版](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul-PC-Portable-x64.zip)并双击 `GlassSoul-PC.exe`。点「添加目录」，只勾选需要的权限。
2. 同一网络下选「局域网 → 生成一次性配对码」，手机打开「设置 → 我的电脑 → 局域网配对」，扫码后核对目录和权限。异地可试 P2P，连接效果取决于网络和中继。
3. 点「查找文件」取回原件，或选一份文档，输入「找出末班车时间和上车点」，点「阅读并提问」，再查看引用原文。提交报告需另开后台分析权限，并在电脑端安装、登录相应助手。

Windows 版本暂未进行代码签名。下载来源、SHA-256 校验、升级和卸载说明见[镜灵 PC 使用指南](pc/README.md)。

<details>
<summary>查看 Windows 配对界面</summary>

![Windows 插件的连接方式、目录和权限](docs/images/windows.png)

</details>

## 常见问题

- **没有眼镜能试吗？** 引导页选「先用手机养鱼，稍后再连眼镜」。可先打字、发图、体验昼夜切换和回忆。图片里的停车编号也可用本机识字，保存前请核对。
- **还需要保留「小米眼镜」App 吗？** 建议保留。升级眼镜固件时，先在镜灵的「眼镜」页关闭「接管眼镜」，再打开官方 App 完成升级。
- **为什么导入的照片或视频和官方 App 里的效果不同？** 镜灵从多帧照片中选取一帧保存，不做多帧合成。视频保留原始 MP4，不在手机上额外做电子防抖。
- **蓝牙已配对，镜灵仍然连不上？** 核对绑定账号、设备和权限，确认其他应用已断开。锁屏后掉线时，检查系统的伴随设备关联、电池优化和后台限制。
- **有文字却没声音？** 先在语音合成页试听，再看媒体音量、蓝牙输出和文字回复播报开关。手动试听或重播可能从手机外放。眼镜未回传摘戴状态时，连接中仍可能播报，安静场合可开启「今日勿扰」。
- **数据会发到哪里？** 聊天记录和记忆保存在手机。配置云服务后，语音、图片、对话上下文或选中的文件内容可能发送到对应服务。「干饭」是用量折算，实际费用看服务商账单。详见[数据、权限与费用](docs/privacy.md)。

## 开发与许可

[Android 构建指南](android/README.md) · [Android 自动构建](https://github.com/StveHok/GlassSoul/actions/workflows/android.yml) · [Windows 自动构建](https://github.com/StveHok/GlassSoul/actions/workflows/windows.yml) · [架构](docs/architecture.md) · [贡献与测试](CONTRIBUTING.md) · [许可与素材来源](NOTICE.md)

Android 客户端基于 [XiaoLink](https://github.com/mahdi-malv/xiaolink) 开发，沿用 [GPL v3](android/LICENSE)。Windows 插件、角色、声音与第三方素材的授权范围请分别查阅来源说明。镜灵是独立的社区项目，与小米公司没有官方关联。设备兼容性受固件、地区和系统策略影响。
