# 镜灵 Windows 插件

想把电脑里的文件取回手机，在文档上连续追问，或让电脑在后台写一份报告时，再启动这个插件。手机日常聊天和眼镜连接都可以独立使用。项目总览见[上级说明](../README.md)。

## 下载与安装

Windows 10 / 11 x64 用户任选一个版本。两个包都内置 Python 和桌面依赖，功能相同。手机端请安装 [GlassSoul.apk](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul.apk)。

| 版本 | 打开方式 | 适合谁 |
| --- | --- | --- |
| [安装版 EXE](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul-PC-Setup-x64.exe) | 运行安装向导，可选桌面快捷方式。以后从开始菜单打开「镜灵 PC」 | 日常使用。仅为当前用户安装，可从 Windows 已安装的应用中卸载 |
| [便携版 ZIP](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul-PC-Portable-x64.zip) | 先完整解压，再双击文件夹中的 `GlassSoul-PC.exe`，保留旁边的 `_internal` 目录 | 想先体验，或不希望安装到系统应用列表 |

**下载核对**　Windows 文件暂未签署 Authenticode 证书，系统可能提示发布者未知。请从[本仓库的发行页](https://github.com/StveHok/GlassSoul/releases/latest)下载，并与 [SHA-256 清单](https://github.com/StveHok/GlassSoul/releases/latest/download/GlassSoul-PC-SHA256.txt)中对应文件的值进行比较。在下载目录打开 PowerShell，按实际下载的文件执行其中一行。

```powershell
Get-FileHash .\GlassSoul-PC-Setup-x64.exe -Algorithm SHA256
Get-FileHash .\GlassSoul-PC-Portable-x64.zip -Algorithm SHA256
```

**升级或换版本**　先等待后台任务完成，从系统托盘退出旧版。安装版直接运行新版安装程序，便携版解压到新目录。若旧版启用了「登录后启动」，换目录前先取消，在新版本里重新开启。重复启动会唤回已运行的客户端。卸载安装版或删除便携目录会保留本机配对与数据。

## 第一次取回文件

1. **先用测试文件。** 新建一个专用资料目录，在里面放一份不含隐私的 `行程.txt`。电脑端点「添加目录」，选这个目录，权限先只选「读取文件」。局域网取文件无需模型账号、API Key 或 `.env`。
2. **选择连接方式。** 同一内网选「局域网」，异地选「P2P 异地」。点「生成一次性配对码」。二维码 5 分钟内有效，成功配对后作废。刷新或更换模式会让上一张失效。请勿将二维码截图发给别人。
3. **在手机上确认。** 进入「设置 → 我的电脑」，点同种方式的「局域网配对」或「P2P 配对」。扫码后勾选「读取与取回文件」及目录，点「确认配对」。
4. **验证结果。** 在同一页输入「行程」，点「查找文件」，勾选一份文件，再点「取回原件」。Android 10 及以上会保存到 `下载/GlassSoul`，更早版本使用应用下载目录。文件达到 10 MiB 时还要点「下载或续传」。传输中断后，可在本机缓存仍在时继续接收同一原件。下载完成后会校验 SHA-256。

关闭窗口通常会缩到系统托盘，右键托盘图标可退出。勾选「登录后启动」会写入当前 Windows 用户的启动项，取消勾选即可关闭。连接时电脑需要保持开机、唤醒且插件在运行。

## 按需要授权

| 电脑端选项 | 可以做什么 | 需要留意 |
| --- | --- | --- |
| 读取文件 | 按文件名查找、取回原件、选中一份文档后「阅读并提问」 | 限于勾选的授权目录。伴读会另行确认资料接收方。 |
| 文件管理 | 移动、重命名、分类整理、移入回收站 | 需读取权限。覆盖、整理和回收另行确认。普通移动或改名可直接执行。 |
| 后台任务 | 选择文档并「提交后台分析」，电脑写入 Markdown 报告 | 需读取权限。确认前请核对文件列表、任务和将接收摘录的服务。 |
| 记录同步 | 双向同步人格、记忆、普通相册记录、日记和清单等 | 手机端可关闭「自动同步」。同步可能更新、合并或删除另一端的记录。 |
| 照片同步 | 传输相册记录关联的原图 | 需记录同步权限。找物专用照片、周记和会议音频及转写不在这批同步表内。 |

**撤销权限。** 在电脑「已配对设备」选中手机，点「撤销授权」，该设备未完成的后台任务也会停止。手机只保留一个活动连接。离线解除配对或更换电脑后，请在旧电脑上核对并撤销原授权。重新扫码可选择新的目录和权限。撤销不会清除已经下载的文件或已经同步的副本。

**保管本机数据。** 安装版、便携版和源码版共用当前 Windows 用户的 `%LOCALAPPDATA%\GlassSoul\Link`，其中包含设备密钥、已配对设备、授权目录和任务状态。便携版不会把这些数据随程序带到另一台电脑。卸载前若想取消授权，先撤销设备。

| 运行方式 | 同步数据默认位置 | 可选模型配置文件 |
| --- | --- | --- |
| 安装版、便携版 | `%LOCALAPPDATA%\GlassSoul\Link\data` | `%LOCALAPPDATA%\GlassSoul\Link\.env` |
| 源码版 | `pc/data/` | `pc/.env` |

从源码版换到发行包时，原来的同步数据和服务配置不会自动迁移。不要共享上述目录、密钥或项目根目录，请勿将凭据粘贴进问题报告。

## 伴读与后台分析

**手机伴读**支持可提取文本的 PDF、DOCX 正文段落、Markdown、UTF-8 TXT、CSV 和 JSON。扫描件请先识字。电脑会按问题选取文本片段，手机将片段与问题交给已配置的大模型，并可「查看引用原文」。更换文件、内容、接收模型或会话，以及超过 15 分钟没有追问，都需要重新授权。

**后台分析**每批 1 到 30 个文件，每个文件上限 64 MiB。电脑合计选取最多 6 万字符的摘录，并将文件名、摘录和任务交给所选助手。报告写入第一份文件所属的授权根目录，命名为 `镜灵报告-任务编号.md`。任务逐个运行，单个任务开始执行后限时 10 分钟。手机断网不会自动取消已接单的任务。电脑重启后需重新提交中断的任务。

可使用已安装、已登录且在 Windows `PATH` 中的 `codex`、`agy`、`claude`。这些助手需要另行安装。也可在上表对应的 `.env` 中配置兼容接口的 `OPENAI_BASE_URL`、`OPENAI_MODEL`、`OPENAI_API_KEY`，然后重启插件。配置字段见 [.env.example](.env.example)。「已检测到此助手」只说明发现了命令或配置，实际可用性和费用取决于服务端与账号。请先用测试资料核对，插件不会在失败时改送其他服务。

## 连接排查

| 现象 | 检查项 |
| --- | --- |
| 点启动后没有窗口 | 检查系统托盘。便携版先完整解压，确认 EXE 旁保留了 `_internal`。源码版可运行 `.\.venv\Scripts\python.exe mirror.pyw` 查看错误。 |
| 局域网无法配对 | 两端使用同一内网 IPv4，检查访客网络隔离、系统局域网权限和防火墙。电脑默认使用 UDP 28765。内网地址变更后可重新扫码。 |
| P2P 配对超时 | P2P 使用 iroh，电脑默认使用 UDP 28766。会尝试直连，必要时使用发现和中继服务。网络策略、NAT 和中继可用性都会影响结果。无需转发 8765。 |
| 找不到文件 | 用文件名关键词搜索，核对本机权限和授权目录。列表最多显示 100 项。隐藏文件、链接、部分敏感目录和可执行文件会被过滤。 |

## 开发和兼容性

从源码启动需要带 Tcl/Tk 的 64 位 Python 3.11 或以上版本。从仓库根目录运行以下命令，后续可直接双击 [GlassSoul-PC.bat](GlassSoul-PC.bat)。

```powershell
Set-Location pc
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements-desktop.txt
.\GlassSoul-PC.bat
```

[Windows 工作流](../.github/workflows/windows.yml)在主分支 PC 代码变更时自动执行，也可手动触发。使用 Python 3.13 x64、[锁定依赖](requirements-windows-lock.txt)和 NSIS 3.13，从 `pc/` 运行 [build_windows.py](build_windows.py) 生成两个包和校验清单。构建后，独立 Windows 环境会验证解压、安装、升级、快捷方式、卸载和数据保留。通过后保留构建产物 7 天。正式下载使用 Releases 附件。

桌面入口为 [mirror.pyw](mirror.pyw)，配对与文件处理见 [app/link/](app/link/)，手机端见 [soul/pc/](../android/app/src/main/java/wtf/mahdi/glassesconnect/soul/pc/)。桌面客户端使用 `glasssoul/2` 协议。新客户端的扫码流程无需启动 HTTP 服务。

从 `pc/` 目录安装完整依赖并运行测试。建议使用单独的测试副本，旧网关模块会在导入时初始化本地配置和数据。Windows 界面测试需要可用的 Tcl/Tk 环境。

```powershell
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
.\.venv\Scripts\python.exe -m pytest -q
```

默认跳过一次真实的 Edge TTS 与 Whisper 联合测试。需要主动验证旧网关语音链路时，可在独立测试终端设置 `$env:GLASSSOUL_LIVE_TESTS = '1'`，然后运行 `.\.venv\Scripts\python.exe -m pytest -q tests/test_tts_and_asr.py -k real_edge`。此测试会向外部服务提交固定测试短句，并可能下载语音识别模型。

[旧版入口](start_gateway.bat)仅用于兼容 XiaoLink HTTP 客户端，配对码与当前镜灵客户端不通用。首次启动且没有配置文件时会生成随机令牌。已有 `.env` 时请自行配置独立的强随机 `GATEWAY_TOKEN`。新部署默认监听 `127.0.0.1:8765`，关闭 mDNS 和公网电脑操作。旧网关的权限与桌面扫码授权相互独立。仓库保留 [HTTP 服务代码](app/main.py)和[兼容代理示例](deploy/Caddyfile)，未包含旧版公网一键部署脚本。
