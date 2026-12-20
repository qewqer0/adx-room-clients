---
name: build-adx-room
description: 在 Windows 上从用户提供的 AstroDX 2.2.0.0023 原版 APK 或 TeamMajdata/MajdataPlay Git 源码构建支持 ADX 房间协议的 Android 客户端，配置自建服、验证产物或排查联机构建问题。适用于 ADX 补丁和 Maj 联机版打包。
---

# 构建 ADX 房间客户端

在本文件所在目录运行 `python -B scripts/build.py`。先根据输入选择 `adx` 或 `maj`。两者完全独立，可以分别执行。以下为 PowerShell 示例，用机器上实际存在的路径替换变量。

- 使用 Windows、Python 3.11.4+ 和独立的空闲工作路径。目录必须尚不存在，位于技能、Git 仓库和源码目录之外。Unity 工程优先使用短路径。
- `--server` 只接受 HTTPS 源站，可以带端口，不含路径、口令、查询串或末尾斜线。双方填同一个兼容的 ADX 房间服务。若缺少地址，先说明 `rooms.example.org` 等为示例域名，联网前在房间设置填入实际地址。不要把管理令牌、签名密钥或服务器口令放进客户端。
- 先检查现有 SDK、Unity Hub 和环境变量。只补缺少的依赖。工作目录包含私钥或完整项目，不要上传。构建本身不安装、不发布、不修改输入。

## 每次开始先确认版本

- 从使用者指定的仓库读取当前提交。先执行 git status 和 git rev-parse HEAD，核对 skills/build-adx-room/assets/adx/repack.py 中的清单版本以及 scripts/build.py 中的 MAJ_VERSION 和 MAJ_VERSION_CODE。之前的对话、已安装的 Skill 或旧 APK 文件名可能已过期。
- 使用群文件时直接运行同一份 START.cmd，记录界面显示的来源、两端版本、Git 提交和最后的 .build.json。仅“GitHub 已同步”表示本次完成了在线检查。不要从旧安装包名称推断构建成功。
- 本次公开源码基线为 ADX r30 与 Maj r36。新版按服务端下发的下载计划选择线路。旧服务继续使用旧接口。开发修改和发布步骤见仓库 launcher/README.md。个人预设、发行签名、口令和真实域名不能混入公开提交。
- ADX 导入官方谱面时，成绩同步可单独跳过。若看到「来源成绩缓存格式暂无法同步」且没有导入文件，先检查是否仍在用 r28 或更早版本。使用同签名 r29 及以上版本重试，保留原版与联机版数据，不要要求玩家清空缓存。

## 输入是原版 APK

只支持 SHA-256 为 `314447d1196fc661b295bca428259239241782776db6e44668c3e6d3f036a6e9` 的 AstroDX 2.2.0.0023。先用 `Get-FileHash -LiteralPath $apk` 验证。版本不匹配时保留原文件，要求对应版本，不能跳过校验。

准备 JDK 17、Android Build Tools 36.0.0、API 36 的 android.jar、Windows NDK r30 和 Python 包 cryptography。Unity Android 模块的 OpenJDK 也可用。依赖会按固定 SHA-256 检查。若需离线使用，提供 --jar 指向 nv-websocket-client 2.14，并用 --dependencies 指向缓存目录，文件名取 assets/adx/dependencies.json 的 URL 末段。

```powershell
python -B scripts/build.py adx --source "$apk" --work "$newDir" --server "$origin" `
  --jdk "$jdk" --tools "$sdk/build-tools/36.0.0" `
  --platform "$sdk/platforms/android-36/android.jar" --ndk "$ndk"
```

输出 `ADX-LAN.apk`，包名 `io.chartroom.adxpatch`。独立测试签名保存在工作目录，界面签名材料位于 `addon/.build/room-ui-signing`。再次构建会生成新密钥，不能用新签名直接覆盖旧包。若需保留相同签名，使用原有签名流程处理工作目录中的 `aligned.apk`，再验签。不要卸载旧客户端。 需要跨版本复用自己的测试签名时，在第一次命令就加 --identity 及仓库外的私有目录，以后都指定同一路径。开局包默认使用 run/identity，务必私下保管。主服、备用服和受信任的谱包镜像可用 --server、--edge、--mirror 指定。

## 输入是 Maj 源码

本版生成 `2.1.3-r36`，Android 版本码 49，ARM64。需要直接浏览或修改现成 Unity 工程，或者还原历史版本时，可获取 [完整源码](https://github.com/qewqer0/adx-room-clients/releases/tag/maj-2.1.3-r36)。使用附件 `MajdataPlay-Online-2.1.3-r36-source.zip` 并按内部 README.txt 操作。附件里已经应用过修改，不要重复套补丁，也不要把修改后的文件夹传给需要原版 Git 仓库的 `--source`。

使用带 Git 历史的上游检出目录。脚本从固定提交导出跟踪文件和对应的五个子模块，忽略未提交改动，不修改原工作树。若用户只给了源码压缩包或子模块不全，在独立目录准备如下基线，避免切换用户分支。

```powershell
git clone --no-checkout https://github.com/TeamMajdata/MajdataPlay.git "$src"
git -C "$src" checkout --detach f854bc47c71bac056c53cbed23f1f7785badac0e
git -C "$src" submodule update --init --recursive
```

只能用 Unity 6000.3.17f1，须有可用许可证、Android Build Support、SDK、NDK、OpenJDK。使用 Git for Windows。无需手工改 csproj 或项目设置。

```powershell
python -B scripts/build.py maj --source "$src" --work "$newDir" --unity "$unityExe" --server "$origin"
```

- 只准备补丁工程时加 `--prepare-only`，无需 Unity。继续构建时用相同工作路径和 `--resume`，不重新应用补丁或更改地址。
- 可选参数 `--edge https://edge.example.org` 设置第二个房间服务与 Cloudflare 下载源。用 `--mirror https://mirror.example.org` 指定可信的只读 ZIP 服务。请替换示例地址。只自建房间时可以省略这两个参数。下载凭据由兼容网关按权限签发，客户端只向已配置的来源发短效票据。
- Unity 包下载不稳定时，在准备阶段追加 `--packages-from "$importedProject"`，指向**可信、同基线**且已完整导入过的 Unity 工程。脚本复用该工程 Library/PackageCache 中的 Git 和注册表依赖，SQLite 可从 ThirdParty/SQLiteNet 读取。Git 包内容依赖该工程的可信度。Gradle、许可证等仍可能需要网络。
- 观察工作目录的 `unity.log` 和 `upm.log`。导入失败先查缺失依赖，修复后再继续。输出 ARM64 `MajdataPlay-LAN.apk`，包名 `net.majdata.majdataplay.lan`。个人皮肤不随源码提供。

### Gradle 离线补打包

仅当 Unity 已完整导出本次构建的 Android 工程，且最后的 Gradle 步骤因网络失败时使用。等 Unity 退出，确认本次工作目录内有 `MajdataPlay/Library/Bee/Android/Prj/IL2CPP/Gradle` 及 ARM64 的 libil2cpp.so。若使用已有缓存，将 `$env:GRADLE_USER_HOME` 指向可信的完整 Gradle 缓存根目录。默认沿用工作目录下的 GRADLE_USER_HOME。此步骤不能补齐缺失依赖。

```powershell
python -B scripts/finish_maj_offline.py --work "$newDir" --unity "$unityExe"
```

脚本用隔离副本运行 Gradle，保留导出时的服务地址和签名设置。成功后按 Output 行交付 `MajdataPlay-LAN-offline.apk`。如需更新源码或服务地址，重新从准备阶段构建。

## 交付

以返回码 0、日志中出现 Verified 和 APK 实际存在为准，报告完整路径、包名、SHA-256 和测试范围。构建通过不能代表双机互通。用户要求实测时先识别设备和签名，优先保留客户端数据。用相同房间服务检查同房、提名缩略图、未缓存下载、准备、开局、排名及结算。区分模拟对端和真实双机。

修改协议时，Maj 的源文件位于 `assets/maj/overlay/Assets/Scripts/Misc/Net/Lan`，场景接入由 `assets/maj/integration.patch` 提供。ADX 的 Java 层在 `assets/adx/src/io/chartroom/adxpatch`，本进程的游戏选曲与成绩桥接在 `assets/adx/native`。
