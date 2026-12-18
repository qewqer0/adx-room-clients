# ADX Room Clients

用一份 Skill 从两种输入构建支持 ADX 房间协议的 Android 客户端。每条路线可以单独使用。仓库只包含客户端联机源码、集成补丁、测试和构建工具，不提供游戏本体、原版 APK、已签名安装包、谱面或个人皮肤。

| 路线 | 自备输入 | 输出 |
| --- | --- | --- |
| AstroDX | 2.2.0.0023 原版 APK，脚本核对 SHA-256 | `ADX-LAN.apk`，包名 `io.chartroom.adxpatch` |
| MajdataPlay | [TeamMajdata/MajdataPlay 固定提交](https://github.com/TeamMajdata/MajdataPlay/tree/f854bc47c71bac056c53cbed23f1f7785badac0e) 和 Git 子模块 | `MajdataPlay-LAN.apk`，包名 `net.majdata.majdataplay.lan` |

## 交给 AI 构建

将以下任意一段发给能运行本地命令的 AI，替换示例路径和服务地址。用自己的服务端，无需上传 APK 给第三方。

> 拉取 https://github.com/qewqer0/adx-room-clients ，读取 skills/build-adx-room/SKILL.md。用我提供的 D:\Games\AstroDX.apk 构建 ADX 联机版，房间地址填 https://rooms.example.org 。检查签名，返回 APK 路径和 SHA-256。

> 拉取 https://github.com/qewqer0/adx-room-clients ，按 skills/build-adx-room/SKILL.md 从上游固定版本的 Maj 源码和子模块打包联机版。使用 Unity 6000.3.17f1，房间地址填 https://rooms.example.org 。保留原工作区，生成并验签 ARM64 APK。

Codex 可直接把整个 [build-adx-room](skills/build-adx-room) 目录复制到 `$CODEX_HOME/skills/` 或 `~/.codex/skills/`，新会话中通过 `$build-adx-room` 调用。须保留目录内的 scripts 和 assets。其他工具也可以照 [SKILL.md](skills/build-adx-room/SKILL.md) 的 PowerShell 命令运行。

## 运行条件

- 在 Windows 上使用 Python 3.11.4 或更高版本。ADX 需要 JDK、Android SDK/NDK 和 cryptography。Maj 需要 Git、指定版本的 Unity 和 Android Build Support。
- Maj 支持复用同版本 Unity 工程的依赖。已有完整 Gradle 缓存时，也可从本次 Unity 导出工程[离线生成 APK](skills/build-adx-room/SKILL.md#gradle-离线补打包)。
- 构建时通过 `--server` 传入服务端 HTTPS 源站。示例域名是占位符，不能直接联机。服务端单独部署，两端选择同一个服务。升级时应用可能保留旧地址。
- Android 的共享目录为 `/sdcard/data/ADX` 和 `/sdcard/data/MajDataPlay`，按系统提示授予访问权限。ADX 可将本地谱面压缩包放在 `/sdcard/data/ADX/import`。本仓库不包含无线调试、跨应用数据迁移或个人签名。
- 构建输出仅供本机验证。已有同包名客户端时先检查签名，避免覆盖或卸载造成数据丢失。请勿把含有密钥、原始游戏内容的工作目录提交到 Git。

## 客户端实现

| 功能 | ADX | Maj |
| --- | --- | --- |
| 房间状态、选曲与列表 | [RoomDialog.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/RoomDialog.java) | [LanRoomSession.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanRoomSession.cs) |
| 实时通信 | [CloudRoomSocket.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/CloudRoomSocket.java) | [LanCloudSocket.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanCloudSocket.cs) |
| 谱包与提名缩略图 | [CloudChartPackage.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/CloudChartPackage.java) | [LanChartPackage.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanChartPackage.cs) |
| 局内排名与结算 | [RoomLiveRankings.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/RoomLiveRankings.java) | [LanRoomPanel.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanRoomPanel.cs) |
| 游戏接入 | [Android 活动和原生桥接](skills/build-adx-room/assets/adx) | [场景、布局、音频及移动端适配补丁](skills/build-adx-room/assets/maj/integration.patch) |

随机房提名时发送缩略图和谱面标识，中签后才按需上传完整谱包。首次测试可让双方各提名一首不同的曲子，检查封面、下载进度和准备状态，再核对开局、成绩换位、结算和各自返回房间。

## 许可与来源

本仓库的客户端源码和构建工具按 [GPL-3.0](LICENSE) 提供。Maj 部分基于 TeamMajdata/MajdataPlay，修改内容见补丁及新增源文件。ADX 部分只提供附加模块和本地构建流程，不包含 AstroDX 本体或其美术资源。请使用有权使用的原始输入。第三方组件保留各自许可，包括 [nv-websocket-client 2.14](https://github.com/TakahikoKawasaki/nv-websocket-client)（Apache-2.0）。
