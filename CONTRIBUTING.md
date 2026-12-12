# 参与开发与验证

先读[项目结构](docs/architecture.md)和[数据说明](docs/privacy.md)。只改手机端时无需安装电脑端，验证涉及双端协议的改动时请使用独立的测试设备和没有私人内容的目录。

## Android

按[构建指南](android/README.md#从源码构建)准备 SDK。以下命令从仓库根目录运行。若需要覆盖两项 RTMP 编码测试，在运行前将 `FFMPEG_BINARY` 设为支持 libx264 与 libx265 的 FFmpeg 可执行文件绝对路径。

```powershell
Set-Location android
.\build_local.ps1 :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

报告在 `android/app/build/reports/tests/testDebugUnitTest/`。生成测试 APK 只说明测试代码可以编译。涉及界面、音频和蓝牙时，另行说明实际设备、触发动作及看到的结果。配对测试需要临时电脑端和测试参数，请先读 [androidTest](android/app/src/androidTest/)。

## Windows

使用独立的测试副本，避免读取自己的网关配置。电脑端的安装与离线测试命令见 [pc/README.md](pc/README.md#开发和兼容性)。同机互通检查需先构建 Android，保证 Java 在搜索路径内，并从 `pc/` 执行下面的命令。

```powershell
.\.venv\Scripts\python.exe -B -m scripts.peer_smoke lan
```

此检查使用编译后的 Android 端协议代码、临时身份和样例数据，不涉及实体眼镜。外部助手、联网 TTS、真实模型调用及中继环境应单独记录。

## 提交改动

1. 简要说明用户遇到的现象、触发步骤和改动范围。界面截图只用虚构样例，隐藏设备标识和真实配对码。
2. 为改动涉及的行为选择相应验证。列出实际执行过的命令、通过项和跳过原因。同步逻辑要同时检查删除、重试、目录权限和解除配对。
3. 检查 `git diff --cached --check` 和待提交文件清单。不要提交本机配置、运行记录、签名、密钥、转写、配对身份或下载内容。新引入的图片、字体和音频一并说明来源与许可。
