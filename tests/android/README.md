# ADX 官方谱面导入回归

测试程序在自己的缓存目录创建模拟谱面、设置和成绩文件。它从本次公开构建的 `ADX-LAN.apk` 读取未改动的 `classes2.dex`，不打包游戏本体，不需要网络或存储权限。测试用的临时签名每次都会变化。请使用独立、空白的 Android 8.0 及以上模拟器。

## 运行

先按 [构建说明](../../skills/build-adx-room/SKILL.md) 在 Windows 构建一次 ADX。保留这次的工作目录和 JDK、Build Tools、android.jar 路径。从仓库根目录执行下面的 PowerShell 命令。`$serial` 填 `adb devices` 中对应的测试模拟器序列号。

```powershell
$testApk = Join-Path $env:TEMP ("import-" + [guid]::NewGuid() + ".apk")
python -B tests/android/pack_fixture.py --work "$newDir" --jdk "$jdk" --tools "$sdk/build-tools/36.0.0" --platform "$sdk/platforms/android-36/android.jar" --output "$testApk"
adb -s "$serial" install "$testApk"
adb -s "$serial" shell am start -W -n io.chartroom.importqa.tests/io.chartroom.adxpatch.OfficialImportRegression
adb -s "$serial" logcat -d -s AdxImportTests:I AndroidRuntime:E
```

成功时应用显示 `PASS 22 cases`。如果日志未显示结果，等界面结束后再读取一次。复测同一个测试包可以直接重新启动该 Activity。重新打包会使用另一个测试签名，可换一个新的模拟器。

## 检查范围

- 模拟旧版、新版、非整数或缺失版本号、异常索引、损坏或中断的缓存，以及完全没有缓存的情况。导入两首谱面后，核对各自的谱面文件、音乐及未改动的本地数据。
- 用版本 4 的样本检查延迟合并、无符号大整数、最佳成绩、累计数据、导入后修改过的谱面和已存在的待同步数据。
- 检查只导设置、本地同名冲突、重复歌曲、嵌套目录、长中文名、重启后路径匹配与实际拷贝出错时的部分成功提示。

测试程序不运行 Unity，也不连接无线调试。发行时还应在完整 APK 中，从「联机 → 设置 → 导入官方谱面」选一首有权使用的曲目，确认返回游戏后能显示封面、难度，重启后依然能打开并游玩。
