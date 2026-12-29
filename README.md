# ADX Room Clients

## MajdataPlay 联机修改版源码下载

**[下载 MajdataPlay 完整对应源码 ZIP](https://github.com/qewqer0/adx-room-clients/releases/download/maj-2.1.3-r38/MajdataPlay-Online-2.1.3-r38-source.zip)** · [版本与校验值](MAJ-SOURCE.md) · [发布页](https://github.com/qewqer0/adx-room-clients/releases/tag/maj-2.1.3-r38) · [Maj 的 GPL-3.0 许可](skills/build-adx-room/assets/maj/LICENSE.txt)

2026-12-29 更新。qewqer0 基于 TeamMajdata 的 MajdataPlay 制作了非官方安卓联机修改版。**r38** 的 Unity 工程可直接查看，源码包还可以还原 **r37、r36、r35、r34、r31、lan.30、lan.29**。按手机应用信息中的版本选择，早期同名 APK 可按 SHA-256 对照。解压后先看 `README.txt`。

GitHub 自动生成的 “Source code (zip)” 只含仓库文件。需要完整 Unity 工程，请选上面的 **MajdataPlay-Online-2.1.3-r38-source.zip** 附件。它包含上游工程文件、固定子模块、联机改动、构建脚本和许可。无需账号或群验证即可获取。

## 联机前的检查

- 登录用户名保持不变。ADX 在联机入口或设置中点「编辑名称」，Maj 在谱库账号栏点「改名」。新名称在下次进房时显示，已有账号未设置时沿用登录用户名。旧服务端需升级才能保存名称。
- 联机禁用 MOD。ADX 请在原版选曲页关闭所有 MOD，包括自动游玩，再准备。Maj 联机局使用默认 MOD，保留单机设置。
- ADX 联机按谱面文本和音乐指纹查找本地文件，只加载目标谱面。导入后如需在单机列表查看全部新曲，请手动刷新。旧服务器未提供完整指纹时仍可能需要收包校验。

## 同一首歌，分别选难度

普通房间选好歌后，等谱面同步完成，再在房间里点「我的难度」。房主和每名玩家都能独立选择这份谱包中的可用难度，不需要重新传谱。准备后要先取消准备才能改。房间换歌后默认跟随新选曲。随机房仍按抽中档位开局，旧版玩家继续使用房间默认难度。联机排名和房主规则不变，跨难度成绩仅供娱乐。

## 已有群文件开局包

**ADX 2.2.0.0023-r33 · MajdataPlay 2.1.3-r38**。使用带「GitHub 已同步」标识的新版启动器，保留原文件夹，每次双击同一个 `START.cmd`。它会拉取本仓库的完整提交，选用匹配的服务端快照，生成按版本区分的 APK 和构建记录。遇到离线提示先核对提交号。

ADX r33 与 Maj r38 支持谱库后台调整四条下载线路。支持新协议的服务会返回有序的下载计划，验证失败时继续尝试下一条。旧版服务仍可使用。房间收谱和玩家上传权限维持原有规则。

ADX r29 修复了导入官方版谱面时被成绩缓存格式拦住的问题。覆盖更新后，从「联机 → 设置 → 导入官方谱面」重新选择要导入的歌。看到「已跳过成绩同步」时，按提示中的处理数量检查曲库即可，无需删除缓存。只有格式兼容且能匹配的成绩会在重启后合并。

ADX 的选曲页把上一页、页码、下一页、返回固定在顶部。点击页码可以跳页，小屏可滑动下方内容。测试覆盖 20∶9、4∶3、16∶9、大字号、跨页多选与空列表。

[如何更新、固定版本和排查](launcher/README.md) · [本次修改记录](CHANGELOG.md)

## 两种构建方式

想从 Git 开始构建时，可以使用下方的 Skill。两条路线可以单独使用。仓库保留可审阅的客户端联机源码、集成补丁、测试和构建工具。未上传原版 APK、已签名安装包或私人签名。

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
- 构建时通过 `--server` 传入服务端 HTTPS 源站。Maj 还可用 `--edge` 和 `--mirror` 分别指定备用服及只存谱包的镜像。示例域名是占位符，不能直接联机。服务端单独部署，两端选择同一个服务。升级时应用可能保留旧地址。
- Android 的共享目录为 `/sdcard/data/ADX` 和 `/sdcard/data/MajDataPlay`，按系统提示授予访问权限。ADX 可将本地谱面压缩包放在 `/sdcard/data/ADX/import`。导入本人设备上的原版数据需机主明确授权。普通压缩包导谱和联机无需开启无线调试。个人签名不入库。
- 构建输出仅供本机验证。已有同包名客户端时先检查签名，避免覆盖或卸载造成数据丢失。请勿把含有密钥、原始游戏内容的工作目录提交到 Git。

## 客户端实现

| 功能 | ADX | Maj |
| --- | --- | --- |
| 房间状态、选曲与列表 | [RoomDialog.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/RoomDialog.java) | [LanRoomSession.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanRoomSession.cs) |
| 实时通信 | [CloudRoomSocket.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/CloudRoomSocket.java) | [LanCloudSocket.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanCloudSocket.cs) |
| 谱包与提名缩略图 | [CloudChartPackage.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/CloudChartPackage.java) | [LanChartPackage.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanChartPackage.cs) |
| 局内排名与结算 | [RoomLiveRankings.java](skills/build-adx-room/assets/adx/src/io/chartroom/adxpatch/RoomLiveRankings.java) | [LanRoomPanel.cs](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanRoomPanel.cs) |
| 游戏接入 | [Android 活动和原生桥接](skills/build-adx-room/assets/adx) | [场景、布局、音频及移动端适配补丁](skills/build-adx-room/assets/maj/integration.patch) |

Maj r38 包括服务器预设、注册登录和改密、在线谱库、下载查重、多线路校验、联机增量计分及阶段心跳。可查看 [谱库客户端](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanLibraryClient.cs)、[谱库面板](skills/build-adx-room/assets/maj/overlay/Assets/Scripts/Misc/Net/Lan/LanRoomPanel.Library.cs) 和 [修改及来源说明](MAJ-SOURCE.md)。

随机房提名时发送缩略图和谱面标识，中签后才按需上传完整谱包。首次测试可让双方各提名一首不同的曲子，检查封面、下载进度和准备状态，再核对开局、成绩换位、结算和各自返回房间。

## 许可与来源

本仓库按组件分别授权。根目录的 [MIT + NO CLAUDE（MITNC-1.0）](LICENSE) 只适用于独立原创部分。这份许可不向 Anthropic、其关联公司、代表它们行事的人员，以及由它们拥有、运营或控制并为它们利益运行的项目和系统授予使用权。具体范围见第 2 节。

| 内容 | 适用许可 |
| --- | --- |
| [ADX 独立附加模块](skills/build-adx-room/assets/adx)、[ADX 测试](tests/android)、通用启动器和其他独立原创工具及文档 | [MITNC-1.0](LICENSE) |
| [MajdataPlay 联机修改版](MAJ-SOURCE.md)、[集成补丁与新增文件](skills/build-adx-room/assets/maj)、[构建脚本](skills/build-adx-room/scripts)、[还原脚本](source-tools) 和 Maj 专用的构建与测试材料 | [GNU GPL 第 3 版](skills/build-adx-room/assets/maj/LICENSE.txt)，保留上游许可及第三方声明 |
| AstroDX 游戏本体、游戏资源和第三方依赖 | 由各自的权利人授权 |

**MajdataPlay 及其对应源码不受 MITNC 的排除条款限制。** Maj 专用材料包括 `launcher/maj*.py`、`launcher/guide/` 下的 Maj 依赖清单和 `tests/test_maj_release.py`。发布 Maj 修改版时，请一并提供[对应源码和许可](MAJ-SOURCE.md)。

ADX 部分只提供附加模块和本地构建流程，不包含 AstroDX 本体或其美术资源。请使用有权使用的原始输入。第三方组件保留各自许可，包括 [nv-websocket-client 2.14](https://github.com/TakahikoKawasaki/nv-websocket-client)（Apache-2.0）。

ADX 的其他依赖与许可见 [第三方说明](skills/build-adx-room/assets/adx/wireless-dependencies.txt)。
