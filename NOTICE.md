# 许可、来源与公开前检查

[项目首页](README.md)

本仓库是私有整合工作副本。各部分按来源分别处理。仓库的可见性不会改变上游许可，也不代表角色、商标或声音对外授权。

| 内容 | 来源 | 当前处理 |
| --- | --- | --- |
| Android 客户端 | 基于 [mahdi-malv/XiaoLink](https://github.com/mahdi-malv/xiaolink) 的派生版本。本地上游基线 [b04ae5f](https://github.com/mahdi-malv/xiaolink/commit/b04ae5fde5631178c39904ad8d1515204e225b4b) | 保留 [GPL v3 原文](android/LICENSE)、上游代码中的声明和[原始版本记录](android/UPSTREAM-CHANGELOG.md)。本版改动及日期见 [CHANGELOG](CHANGELOG.md) |
| 简体中文和英文识字模型 | [tessdata_fast 4.1.0](https://github.com/tesseract-ocr/tessdata_fast/tree/4.1.0) | [Apache 2.0 许可](android/app/src/main/assets/tessdata/LICENSE)随模型提供。引擎依赖 [Tesseract4Android](https://github.com/adaptech-cz/Tesseract4Android) |
| Inter 字体 | [Inter Project Authors](https://github.com/rsms/inter)，内置字体版本 4.001 | [SIL Open Font License 1.1](android/app/src/main/assets/licenses/Inter-OFL.txt)随应用提供 |
| Windows 插件及历史网关 | 镜灵配套的 Python 项目 | 导入源未附独立项目许可证。公开分发前需由权利人确认许可范围。第三方包遵循各自许可 |
| 窗台插画、大肥鱼形象、产品图、图标及截图 | 项目已有 Android / Windows 资产和运行截图 | 暂供当前私有项目使用。公开仓库、分发安装包和公开宣传之前分别核对创作来源、角色使用范围、署名与再分发条件 |
| 第三方语音和模型 | 用户选择的服务及有权使用的音色 | 未附带模型服务凭据、个人音色 ID 或音色授权。合成音频的使用按对应音色与服务约定核实 |

小米及其产品名称用于识别兼容设备。项目与小米公司无官方关联。眼镜通信部分延续上游的互操作工作。

## 转公开或发行前

- 核对 Android 派生部分的源码、许可证、修改记录、构建说明和与发行包对应的版本。保留第三方组件的原始通知。
- 确认 Windows 插件、人物素材和媒体授权。缺少再分发依据的素材应替换为有明确授权的版本，并检查截图及打包产物。
- 对拟发布的提交历史、构建产物和演示素材分别复查凭据、样本、个人路径和位置。确认系统备份与明文传输策略是否符合发布目标。
- 在目标设备上验证配对、佩戴与摘下、录音、蓝牙重连和跨网 P2P。使用独立受管的发布签名，检查升级路径。
