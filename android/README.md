# 在 Android 上使用镜灵

[返回项目首页](../README.md) · [任选电脑插件](../pc/README.md) · [数据流向](../docs/privacy.md)

**只想安装？** [直接下载 GlassSoul.apk](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul.apk)，或从[最新发行版](https://github.com/StveHok/GlassSoul/releases/latest)的 Assets 下载。安装后按[配对与声音教程](../README.md#安装与配对)操作。早期调试包与发行包签名不同，卸载前请先保留数据。

## 从源码构建

- 客户端采用 Kotlin、Jetpack Compose 和 Gradle Wrapper。最低 Android API 24，编译及目标 API 37。代码命名空间沿用 `wtf.mahdi.glassesconnect`，安装包名为 `com.glasssoul.app`。
- 本版在 Windows 上使用 JDK 21 启动 Wrapper。仓库内 [Gradle Daemon 工具链](gradle/gradle-daemon-jvm.properties) 指定 JDK 25，须已在机器上可用或允许首次自动获取。SDK 安装 Platform 37、Build Tools 37.0.0 和 Platform Tools。构建插件版本见 [libs.versions.toml](gradle/libs.versions.toml)。
- 把 `JAVA_HOME` 和 `ANDROID_HOME` 指向本机的 JDK、Android SDK。也可用本目录下未纳入版本控制的 `local.properties` 指定 `sdk.dir`。初次构建需要访问 Gradle、Google Maven、Maven Central、插件仓库和 JitPack。未提供服务密钥也能编译。
- 从仓库根目录进入 `android/` 后运行以下任意一组命令。脚本只在当前进程中处理环境变量。

### Windows PowerShell

```powershell
Set-Location android
.\build_local.ps1 :app:testDebugUnitTest :app:assembleDebug
# 也可以直接使用 Wrapper
.\gradlew.bat :app:assembleDebugAndroidTest
```

### macOS 或 Linux

```sh
cd android
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

调试包在 `app/build/outputs/apk/debug/app-debug.apk`。通过 USB 调试连接手机后使用 `adb devices` 核对目标，再执行 `adb -s DEVICE_SERIAL install app/build/outputs/apk/debug/app-debug.apk`。请用实际序列号替换 `DEVICE_SERIAL`。首次安装由开发机生成调试签名。遇到 `INSTALL_FAILED_UPDATE_INCOMPATIBLE` 表示签名不一致，删除旧包会丢失本机数据，优先使用原签名构建或独立测试设备。

可选变量 `VERSION_NAME` 和 `VERSION_CODE` 用于指定版本，默认分别为 `1.1.1`、`10101`。命令行安装 SDK 时，Android 17 的包名是 `platforms;android-37.0`，构建工具为 `build-tools;37.0.0`。

## 自动构建与发行

[Android APK 工作流](../.github/workflows/android.yml)在主分支的 Android 代码或工作流变更时运行，也可在 Actions 手动运行。它执行单元测试，生成调试包和未签名的 Release 包，构建产物保留 7 天。调试签名可能随运行变化。普通用户请使用 Releases 中的签名包。

发行时在可信环境对同一版本运行 `:app:assembleRelease`，按 [app/build.gradle.kts](app/build.gradle.kts) 提供签名配置，或用 Android Build Tools 的 `apksigner` 签署未签名包。用 `apksigner verify --verbose --print-certs` 核对签名，核对版本号和安装结果后再生成 SHA-256 校验文件。更新时使用相同发行密钥并递增版本号。将 `GlassSoul.apk` 和 `GlassSoul.apk.sha256` 附在对应标签的正式 Release，保持文件名不变，首页直链就会指向最新版本。

发行密钥留在本机，工作流只有仓库读取权限。不要把签名文件、密码、配对码或个人配置提交到仓库。

## 第一次打开

**只用手机。** 引导页可以跳过眼镜登录。点右上角的太阳或月亮切换昼夜，点角色看反应，点问候语进入对话。点人格名称、心情、干饭或陪伴状态可查看详情。切换底栏可保留草稿。普通聊天需要先配置主模型。

**接入模型。** 在「设置 → 大模型、视觉与语音合成」填写服务地址、模型名和自己的密钥，最后点「保存全部设置」。先用一句不含个人信息的短问题核对回复。

| 配置 | 选择与用途 |
| --- | --- |
| 主对话 | DeepSeek 或兼容 OpenAI 的接口。确认服务要求的基础路径及账号可用模型 |
| 视觉 | 主模型支持图片时可用原生识图，否则可另配视觉服务。核对页面提示的密钥复用来源 |
| 语音识别 | 「设置 → 语音识别」配置兼容的音频转写服务。可从硅基流动预设开始 |
| 语音合成 | 默认 Android 系统语音，实际音色与离线能力由设备上的语音引擎决定。可选小米 MiMo、BreezeBlue 或自定义 HTTP |
| BreezeBlue | 自行填写 API Key 和有权使用的 Voice ID。未指定个人音色时，先检查人格是否另设音色。配置不完整的正常对话会尝试系统语音，试听会提示配置问题 |

**连接眼镜。** 在「眼镜 → 去设置」按引导登录小米账号取得密钥或手工输入已有密钥，选择对应设备并开启接管。按系统提示授权蓝牙及附近设备等权限。眼镜从另一应用切换过来时，先关闭原应用的接管。蓝牙可用于控制和缩略图，原件同步可能需要 Wi-Fi 直连。先试拍非敏感场景，确认相册能读取，再尝试语音对话。

## 四个入口

- **镜灵**。可以发图后选择「读文字」「设提醒」「记车位」「取件码」。检查时间、号码和位置再确认。短时间内可以对同一张图追问。要换眼前的画面可说「重新拍」。
- **回忆**。「足迹 → 翻开周记」查看某周的摘录，「记忆」管理长期记录，「相册 → 停车与找物」管理专用位置和照片，「清单」管理待办、提醒和闪念。调用模型生成周记前，先检查待处理的文字。
- **眼镜**。配对后可拍照、录像、录音、看图提问，进入眼镜相册同步媒体。「会议与学习」也能导入本机音频。眼镜录音期间可在手机标重点，录音同步后再转写。时间定位按约 20 秒分段，不能当逐字时间码。
- **设置**。管理服务、人格、主动陪伴、电脑配对、设备与诊断。主动陪伴可选择今日勿扰。开发者诊断提供最近语音轮次的分阶段耗时。

## 排查

| 现象 | 先检查 |
| --- | --- |
| 开机后应用无法一直保持连接 | 蓝牙权限、设备选择、前台服务和省电限制。确认另一个客户端没有占用设备 |
| 自由聊天没有回复 | 确认已保存，检查模型名、兼容接口路径、账号额度与错误提示。切换服务地址后可能需要重新填写密钥 |
| 看图没有识别到车位 | 让标牌居中、文字够大。未配置视觉服务时依赖本机识字，可编辑核对卡片 |
| 听不到回复或外放 | 检查文字回复播报开关、媒体音量、音频路由和当前人格音色。主动播报限制与手动试听分开 |
| 找不到服务或依赖下载失败 | 检查 SDK 版本、Gradle 工具链、代理和 JitPack 连通性。仅在本机已经缓存全部依赖时使用 `--offline` |

协议来源、第三方字体和识字模型许可见 [NOTICE](../NOTICE.md)。上游历史记录另见 [UPSTREAM-CHANGELOG.md](UPSTREAM-CHANGELOG.md)，其中列出的原版功能不代表镜灵当前提供的功能。
