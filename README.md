# 应用声转麦克风（App Audio Bridge）

把 **A 应用正在播放的声音** 或 **本地音频文件**，实时送进 **B 应用的麦克风**。  
例如：在抖音 / QQ 里按住录音时，把汽水音乐 / 酷我音乐正在播放的歌曲，或本地选好的音频直接送进录音通道。

> Android 10+（minSdk 29，targetSdk 34），包名 `com.doubao.audiobridge`。  
> 基于系统 AudioPolicy 注入实现，**不需要 LSPosed**，不需要安装 Xposed / 虚拟声卡类模块。

---

## ✨ 功能特性

- **两种音频来源**
  - 应用播放声音：实时采集指定「来源 App」正在播放的音频并转送；
  - 本地音频文件：选择 mp3 / m4a / flac / wav / ogg 等常见格式，预解码为 48 kHz 立体声 PCM16。
- **两种执行通道**
  - **Root**：通过 `su` 启动高权限 `app_process` 助手（`InjectMain` / `CaptureMain`）；
  - **Shizuku (ADB)**：内嵌 Shizuku API 13.1.5 启动同一套助手，纯无线调试/ADB 的 Shell uid 2000 也可注入。助手会把 Context 伪装成 `com.android.shell`（与 uid 2000 对齐），并在部分 ROM 上使用 `AudioTrack.Builder` / AudioRecord `native_setup` 兜底，兼容 vivo/OriginOS 等对 shell 进程有限制的系统。若个别 ROM 的 shell 确实没有 `MODIFY_AUDIO_ROUTING` 权限，会回退提示使用 Root。
- **文件替换增强**
  - 检测目标应用开始录音后约 **0.07 秒** 自动开始送入，每次录音固定从第 0 帧开始；
  - 整首播完自动 **震动 + Toast 提示**“可以松开录音了”；
  - 用户松开/暂停录音后约 0.3 秒内提前停止播放并清空 AudioTrack 缓冲，避免残留音频漏到下一次开头；
  - 同一音频文件跨会话缓存复用，停止后切换接收应用再开始无需重新解码；
  - Root / Shizuku 助手进程独立于主应用运行，并把主应用进程移出后台冻结 cgroup，避免切到目标应用后主应用被 OriginOS 等系统冻结导致音频截断或通知栏状态不更新。
- **诊断日志**：首页「📄 查看上次注入诊断日志」可查看助手启动参数、cgroup 迁移、录音检测、播放帧进度、AudioTrack 自愈等记录。

---

## 📱 使用步骤

1. 安装 APK（`com.doubao.audiobridge`），打开后按需授予通知、电池优化忽略等权限；
2. 选择「执行通道」：Root 或 Shizuku（ADB，需先启动 Shizuku / Stellar 并授权）；
3. 选择「音频来源类型」：
   - **应用播放声音**：选择来源 App，并先在来源 App 里播放音乐；
   - **本地音频文件**：点选已下载的音频文件；
4. 选择「接收应用」（例如抖音、QQ）；
5. 点「开始替换」；
6. 切到接收应用，按住录音键开始录音；录完松开即可；
7. 结束时回到本应用点「停止替换」，或在通知栏点「停止」。

> 部分 App 使用私有加密音频或特殊录音路径时可能不生效，请先在不重要的会话里测试。

---

## 🛠 构建

环境要求：

- JDK 17（默认 `$HOME/jdk-17.0.11+9`，可用 `JDK=/path/to/jdk` 覆盖）
- Android SDK：`platforms/android-34` 与 `build-tools/34.0.0`（默认 `$HOME/android-sdk`，可用 `ANDROID_SDK=/path/to/sdk` 覆盖）

```bash
# 首次构建会在 signing/release.jks 自动生成本地测试签名（已被 .gitignore 忽略）
./build.sh
```

产物：`应用声转麦克风.apk`。

正式发布建议使用自己的密钥，通过环境变量传入，**不要把 keystore 或密码提交到仓库**：

```bash
KEYSTORE_PATH=/path/to/release.jks \
KEY_ALIAS=release \
KEYSTORE_PASSWORD=your-store-pass \
KEY_PASSWORD=your-key-pass \
./build.sh
```

---

## 📂 项目结构

```
app/
  AndroidManifest.xml
  res/                       原生 UI 资源
  libs/                      内嵌 Shizuku API 13.1.5、androidx annotation
  src/com/doubao/audiobridge/
    MainActivity.java        主界面（来源/通道/文件选择/诊断日志）
    AudioBridgeService.java  前台服务、会话管理、预解码缓存、通知状态
    InjectMain.java          AudioPolicy 注入助手（自主 PCM 播放 + 录音检测 + 提示 + 诊断）
    CaptureMain.java         AudioPolicy 应用播放回环采集助手
    PcmConverter.java        48 kHz 双声道 PCM16 重采样（队列/直写缓存两种模式）
build.sh                     一键构建脚本（aapt2 → javac → d8 → zipalign → apksigner）
LICENSE                      GPL-3.0
```

---

## ⚠️ 已知限制

- 仅支持 Android 10 及以上；
- 极少数 ROM（如部分华为 Android 12、部分小米 Android 11）的 Shell 本身没有 `MODIFY_AUDIO_ROUTING`，纯 ADB 注入会被系统拒绝，此时请使用 Root 通道或 Root 模式下的 Shizuku；
- 各厂商 ROM 对 Shell 进程的音频构造限制不同，v2.13 已加入与 MicMask 同款的 Shell 身份伪装、AudioTrack 手动轨道和 AudioRecord `native_setup` 兜底；v2.14 修复 Shizuku/ADB 通道下“本地音频文件”模式：改由应用进程解码并通过 stdin PCM 帧传输，避免 shell uid 读取应用私有缓存被拒；若仍失败，请把首页诊断日志或报错发出来继续适配；
- 部分厂商系统（如 vivo / iQOO OriginOS）后台管理较激进，建议同时允许本应用后台高耗电、自启动，并在最近任务锁定；本应用已通过独立助手进程 + 迁移 cgroup 尽量缓解；
- 仅支持单个音频文件缓存（换文件会重新解码并覆盖缓存）。

---

## 🙏 致谢与许可

本项目的 Root 注入架构借鉴开源项目 **GlassMic**（GPL-3.0）：

- https://github.com/lm060719/io.mo.glassmic
- `CaptureMain.java` 参考 `PlaybackCaptureMain.java`
- `InjectMain.java` 参考 `AudioPolicyMain.java`

内嵌 [Shizuku API](https://github.com/RikkaApps/Shizuku-API)（Apache-2.0）与 androidx annotation（Apache-2.0）。

Shell(uid 2000) 注入兼容、`com.android.shell` Context 伪装、AudioTrack 手动轨道及 AudioRecord `native_setup` 兜底思路参考 **[MicMask](https://github.com/Taocrypt/MicMask)**（GPL-3.0）。

**v2.13 更新**：修复纯 Shizuku/ADB（uid 2000）注入，不再强制要求 Root；Root 通道保持原有逻辑。

**v2.14 更新**：修复 Shizuku/ADB 通道下“本地音频文件”模式无法工作的问题（原实现让 uid 2000 的助手直接读取应用私有目录的 PCM 缓存，被系统权限拒绝）；现改为应用进程解码并流式送入注入端，应用声音与音频文件两种来源均支持纯 ADB。

**v2.15 更新**：修复本地音频文件模式在快速连续录音时“不从头播放、接着上一次继续播”的问题；录音停止约 250ms 内立即中止本次送入，并换用新 epoch 清空注入端缓冲，下一次录音始终从第 0 帧开始。

按 GPL-3.0 要求，本项目以 **GNU General Public License v3.0** 发布，完整源码随仓库提供，许可全文见 [LICENSE](LICENSE)。

---

## ⚖️ 免责声明

本项目仅用于个人学习、研究与自己的录音场景（如给自己录制的视频配音）。请勿用于侵犯他人著作权、冒充他人或任何违法用途；使用产生的一切后果由使用者自行承担。
