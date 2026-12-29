# MajdataPlay 联机修改版 · 对应源码

**[完整 Unity 工程和历史版本源码](https://github.com/qewqer0/adx-room-clients/releases/download/maj-2.1.3-r38/MajdataPlay-Online-2.1.3-r38-source.zip)** · [发布和校验页](https://github.com/qewqer0/adx-room-clients/releases/tag/maj-2.1.3-r38) · [GPL 第 3 版](skills/build-adx-room/assets/maj/LICENSE.txt)

2026-12-29，qewqer0。基于 [TeamMajdata/MajdataPlay 的固定提交](https://github.com/TeamMajdata/MajdataPlay/tree/f854bc47c71bac056c53cbed23f1f7785badac0e) 制作的非官方安卓联机修改版。感谢原项目作者和所有贡献者。修改版沿用 GPL-3.0，保留原有版权说明和依赖许可。

## 手上的 APK 对应哪个版本

在手机应用信息里看版本号。八个版本都用包名 `net.majdata.majdataplay.lan`，安卓 ARM64。早期两个同名 APK 也可以对照下方文件摘要。表中的日期为本项目修改记录日期。

| 版本 | 版本码 | 日期 | 主要变更 |
| --- | ---: | --- | --- |
| 2.1.3-r38 | 51 | 2026-12-29 | 账号显示名称与联机禁用 MOD |
| 2.1.3-r37 | 50 | 2026-12-27 | 普通房间同曲不同难度，独立选档与验谱 |
| 2.1.3-r36 | 49 | 2026-12-20 | 按后台排序下载、按需 OSS 签名、线路故障切换与结果回执 |
| 2.1.3-r35 | 48 | 2026-12-20 | 统一谱库、短期票据和多线路下载、增量计分、加载与倒计时心跳 |
| 2.1.3-r34 | 47 | 2026-12-20 | 谱库账号、登录改密、下载查重、服务器预设、开局等待和 Touch 特效修复 |
| 2.1.3-r31 | 44 | 2026-12-20 | 双服预设选择、移动端资源处理 |
| 2.1.3-lan.30 | 42 | 2026-12-19 | 菜单触控、选曲、收藏和排序筛选修复 |
| 2.1.3-lan.29 | 41 | 2026-12-18 | 房间、选曲同步、实时成绩、安卓适配和移动端操作 |

### 原始分发 APK 的 SHA-256

```text
r38     3e66c48dc43be56dbe19154ed2a1c2c0eeac0374bc1e9a391d38c22c48fd1fb7
r37     7da0cb1302c3b8e9fc4f97534c692ee58525368a83a3f6feb72a04c887362c42
r36     cf7470dd12e833b541b428f42d4933771b464ab2ac918ca28d1bd5f0735ef9cb
r35     b6bca76bdcec61cbea33e4211c4a51da7de1fcf3aae9b0be188ccaad4a39dd88
r34     e9321c6b9077b3703269e3f6128552af87b7f41c689a1c0c4c2c79f5dc9b731f
r31     98bbba445779d260550a57c7adec1d3c0c5406190a38acc0590ef50380d6100d
lan.30  f34797127bb2309f6ed65c1ebb996e34a38084a9a96b2224c026a83e8315c2d5
lan.29  5a13a1472283b1bfd9f2c683f225149b753c41707539219f0b5254f84d40ae34
```

Windows 上运行 `Get-FileHash -LiteralPath 'D:\input\MajdataPlay-Online.apk' -Algorithm SHA256`，路径改成实际 APK。若版本和摘要都不符合，请提供版本号、文件名和摘要，方便定位其他构建。无需提供个人账号、签名或安装包。

## 怎么拿到整份代码

1. 下载发布附件 **MajdataPlay-Online-2.1.3-r38-source.zip**，大小 520,341,248 字节。GitHub 页面底部自动生成的仓库快照只包含补丁和工具。
2. 核对源码压缩包的 SHA-256 为 `4a0df3dfa3394fd002a34d2c8f5099be9c9aefd1cfb99accee0fc4204fd1fe36`。解压到较短的新路径。先打开 `README.txt`。
3. 最新版工程位于 `MajdataPlay/`。联机代码在 `Assets/Scripts/Misc/Net/Lan/`。其他版本的差异文件保存在 `Versions/`，清单在 `versions.json`。旧版也可独立还原，无需另找上游文件。
4. 在包含 `build_maj_source.py` 的文件夹打开 PowerShell，使用 Python 3.11.4 或更高版本。将下面的 `r34` 换成所需版本，对一个尚不存在的新目录执行导出。

```powershell
python -B build_maj_source.py --version r34 --out D:\Work\Maj34
```

例如，直接构建 r38 时，先准备 Unity 6000.3.17f1 和 Android Build Support，包含 SDK、NDK、OpenJDK。修改 Unity.exe 的路径后在解压目录运行下面一条命令。

```powershell
python -B build_maj_source.py --version r38 --out D:\Work\Maj38 --bundled-upm --unity "D:\Unity\6000.3.17f1\Editor\Unity.exe"
```

省略 `--out` 和其他构建参数，仅传 `--version r38` 即可核验该版本。仅加 `--out` 会导出工程。随附五个固定子模块、五个 Unity Git 依赖的源码、项目资源、集成补丁、构建脚本、变更与许可。其他工具、Unity 注册表和 Gradle 依赖可能仍需官方下载。构建采用本机签名，默认运营地址替换为示例域名。自行构建的 APK 摘要会不同，其他签名不能直接覆盖安装。

## 审阅和再分发

- [联机代码和新增测试](skills/build-adx-room/assets/maj/overlay/Assets) · [工程接入补丁](skills/build-adx-room/assets/maj/integration.patch) · [Git 路线构建脚本](skills/build-adx-room/scripts/build.py) · [发行包还原脚本](source-tools/build_maj_source.py)
- Git 方式先读 [构建说明](skills/build-adx-room/SKILL.md)。完整附件已应用修改，打开其中的工程无需再次应用补丁。
- 分享安装包时，请把匹配的源码压缩包和许可一并提供给接收者，或在安装包下载位置醒目提供可免费取得对应源码的链接，并保持可用。详见 [GPL 第 3 版第 5、6 节](skills/build-adx-room/assets/maj/LICENSE.txt)。
- 本页的源码包针对 MajdataPlay 联机修改版。独立的 AstroDX 本体不包含在内。

**English** — [Download the complete MajdataPlay Online source archive](https://github.com/qewqer0/adx-room-clients/releases/download/maj-2.1.3-r38/MajdataPlay-Online-2.1.3-r38-source.zip). It contains the r38 Unity project and source files for r37, r36, r35, r34, r31, lan.30 and lan.29. Run `python build_maj_source.py --version r34 --out D:\Work\Maj34` to export an earlier tree. See the [GPLv3 license](skills/build-adx-room/assets/maj/LICENSE.txt) and SOURCES.md in the archive for attribution. The MITNC terms for independent components do not apply to MajdataPlay or its corresponding source.
