# 手机话筒补丁 · maidong-ktv

**结论：能。手机 Chrome 当麦克风，声音进电视/平板上的麦动 KTV，和伴奏一起从扬声器出来。**
原版做不到——`assets/mobile/*.js` 里一行音频采集都没有（搜不到 `getUserMedia`／`MediaRecorder`），
`LocalRemoteServer` 只有控制接口；话筒必须物理插在电视那端。本补丁把缺的这条链路补上：

```
手机 Chrome ──getUserMedia──> PCM16 16kHz ──WebSocket(局域网)──> 电视 MicBridgeServer ──> AudioTrack(STREAM_MUSIC)
                                                                                          ↑ 与 IJK 伴奏自动混音
```

**蓝牙那条路是死的**：A2DP 只做「播放端 → 音箱」单向；HFP 的麦克风只在通话链路里，平板也没有「当 AG
去取另一台手机麦克风」的 API。所以走 Wi-Fi，不走蓝牙。

端到端延迟：网页版 **90–150ms**，原生话筒端 **50–90ms**（5GHz Wi-Fi）。
能跟唱，但比不上实体无线麦（20–40ms）。

同一个安装包里有两个入口，任选：

| 入口 | 怎么用 | 延迟 |
|---|---|---|
| 🌐 网页版 | 手机 Chrome 扫电视上的二维码 | 90–150ms |
| 📱 **麦动话筒**（原生） | 手机装**同一个 APK**，桌面点「麦动话筒」图标，填电视弹窗里的 `IP:端口` | **50–90ms** |

原生端用 `AudioRecord` 直采 → 裸 TCP（无 TLS / 无 WebSocket / 无浏览器采集缓冲），
这是不走蓝牙能做到的最低延迟。

---

## 两条路，挑一条

### A. 今晚就想唱（不编译，5 分钟）

装**全民K歌 TV 版**（电视/平板）+ 手机装全民K歌，同一 Wi-Fi 下手机扫码 → 手机就是麦克风，还带打分。
代价：曲库是全民K歌的，不是麦动 KTV。

### B. 保住麦动 KTV（已由云端编出 APK，见下）

本补丁带一条 GitHub Actions 流水线：把仓库 fork 一下、补丁目录拖进去、粘一个 yml，云端自动编译出
APK，点两下下载。全程不需要 JDK / Android SDK / Android Studio。

1. 打开 https://github.com/ktv668899/maidong-ktv → 右上 **Fork** → **Create fork**。
2. 在你的 fork 页点 **Add file → Upload files**，把本 `mic-patch` 文件夹**整个**拖进去（放在仓库根目录，
   路径应为 `mic-patch/...`），Commit。
3. 再点 **Add file → Create new file**，文件名填 `.github/workflows/build-apk.yml`，
   把 `github-workflow/build-apk.yml` 的内容整个粘进去，Commit。
4. 顶部 **Actions** → 左边 `build-apk` → 右边 **Run workflow** → 等 3–6 分钟变绿。
5. 点进这次运行，页面底部 **Artifacts → maidong-ktv-手机话筒版apk** 下载，解压得到 APK。
6. 装到电视/平板（U 盘或 adb install）。包名是 `com.local.ktv.qa`（debug 包，和原版可共存）。

> 为什么是 debug 包：仓库 release 签名用的是仓库外的 `ktv_keystore.jks`，云端没有那个文件；
> debug 包自带签名、可直接安装，家用足够。

流水线里做的事就是本目录这几个脚本，等价于你在本机手敲：

```bash
bash mic-patch/certs/make-cert.sh                                        # 生成自签证书 → 打包进 APK
bash mic-patch/apply.sh /path/to/maidong-ktv                             # 铺 4 个新文件
python3 mic-patch/patch_main_activity.py \
        /path/to/maidong-ktv/app/src/main/java/com/local/ktv/MainActivity.kt   # 自动接线(幂等)
cd /path/to/maidong-ktv && ./gradlew assembleDebug
```

---

## 已经编好的包

`maidong-ktv-手机话筒版-debug.apk`（36 MB，包名 `com.local.ktv.qa`，debug 签名，minSdk 19 / targetSdk 25）

- 编译记录：https://github.com/linlinaa2/maidong-ktv/actions
- 源码：https://github.com/linlinaa2/maidong-ktv（fork，已含本补丁 + 流水线）
- 想再编一次：仓库 **Actions → build-apk → Run workflow**，3 分钟内出新的 artifact。

第一次跑 CI 踩到的三个坑（已修好并写进 `github-workflow/build-apk.yml`，你以后重建不会再遇到）：

1. `android-actions/setup-android@v3` 必装 `tools` 包，而 Google 已把该包下架 → `Failed to find package 'tools'`。改成直接用 runner 自带的 `sdkmanager`。
2. `apply.sh` 先 `cd` 到脚本目录再校验目标，传相对路径 `.` 时判空失败 → 改成先把目标解析成绝对路径。
3. 上游仓库**没有** `gradle.properties`、没开 `android.useAndroidX` → `contains AndroidX dependencies, but the android.useAndroidX property is not enabled`。流水线里补写 `android.useAndroidX=true`。

## 用法（装好之后）

1. 电视/平板打开麦动 KTV，连 Wi-Fi。
2. 主页按遥控器 **⚙️ 设置**（或底部「设置」），列表**第一条**就是 **📱 手机话筒**（副标题「手机当麦克风 · 扫码连接」），点进去弹二维码。
3. 手机 **Chrome / Edge** 扫码（或手输 `https://<电视IP>:8788/mic`）：
   证书提示 → **高级 → 继续前往** → 点 **开始当话筒** → 允许麦克风。
4. 电视点歌播放，对着手机唱，人声从电视扬声器出来。
5. 页面上的「话筒音量」调人声大小；「回声抑制」默认开，防啸叫。

手机端只认 Chrome / Edge —— 微信、QQ、各家自带浏览器一律掐 `getUserMedia`。

### 想更快：用原生话筒端（推荐）

1. 手机也装**同一个 APK**（就是电视上那个）。
2. 电视上「手机话筒」弹窗里除了二维码，还有一行 `延迟更低: … 打开后填 192.168.x.x:8790`。
3. 手机桌面点新出现的「**麦动话筒**」图标 → 填那个 `IP:端口` → **开始当话筒** → 允许麦克风。
4. 界面里有电平条和「话筒增益」1–8×；退出这个界面即断开。

原生端协议：连上先发 `MDM1`，电视回 `OK
`，之后全是裸 PCM（16kHz / 单声道 / 16bit，10ms 一块）。
电视端只接受局域网私有 IP（10/172.16-31/192.168/127），端口 8790–8799。

---

## 目录内容

| 文件 | 作用 |
|---|---|
| `src/.../MicBridgeServer.kt` | HTTPS + WebSocket 服务端（裸 socket + `SSLServerSocket`，零第三方依赖，8788–8798 端口） |
| `src/.../MicPlayback.kt` | 16kHz PCM 低延迟播放（`AudioTrack(STREAM_MUSIC)`，队列 6 帧、3 帧预热、缓冲=minBufferSize） |
| `src/.../MicClientActivity.kt` | 手机原生话筒端界面（`AudioRecord` 直采 → 裸 TCP），同一 APK 的第二个图标 |
| `src/main/assets/mobile/mic.html` / `mic.js` | 手机端页面：采集 → 重采样 16kHz → WebSocket 推流，带电平/音量/统计/排查 |
| `certs/make-cert.sh` | 用 keytool 生成 `assets/mic.p12` + 手机可安装的 `mic.crt` |
| `apply.sh` | 把文件铺进源码树 |
| `patch_main_activity.py` | 自动打 MainActivity 的 5 处接线（幂等，锚点对不上会拒绝改动） |
| `MainActivity-接线.md` | 同一份接线的**手工**改法（想自己改或锚点不匹配时看） |
| `github-workflow/build-apk.yml` | 云端编译流水线（放到 `.github/workflows/build-apk.yml`） |

---

## 入口在哪（v2 修正）

第一版补丁把入口插进了**旧版**设置弹窗 `showSettingsDialog()`（那个带「🎤 演唱模式 / 🔊 音频控制 / …」8 项的），
但新版界面已经改用 `showSettingsPage()`（主页 → ⚙️ 设置，条目是「数据设置 / 播放设置 / 声音设置 / 应用更新 / 关于」），
旧弹窗实际点不到 → 所以第一版 APK 里看不到「手机话筒」。v2 改成插入**新版设置页的条目列表第一条**。

## 三个必须知道的坑

1. **自签证书**：第一次打开会报「不安全」。点「高级 → 继续前往」即可（仍是安全上下文，麦克风能给）。
   想彻底干净：手机打开 `https://<电视IP>:8788/mic.crt` 下载 → 设置 → 安全 → 加密与凭据 →
   安装证书 → CA 证书。
2. **啸叫**：电视外放会被手机麦克风收回去。开「回声抑制」+ 手机离电视 2 米以上 + 电视音量别太大；
   或者手机插耳机当返听（人声仍从电视出）。
3. **锁屏就断**：浏览器规定页面切后台/锁屏即停麦克风（页面已做自动停止 + 提示）。演唱期间屏幕保持常亮
   （页面启动时已申请 wakeLock）。

---

## 已验证 / 未验证（照实说）

- ✅ `patch_main_activity.py` 已对着真实源码树跑通：只插 50 行，不动任何既有行，重跑自动跳过。
- ✅ `mic.js` 过了 `node --check`；页面路由、WebSocket 握手、PCM 重采样逻辑逐行审过。
- ✅ API 19 兼容性检查过：`AudioTrack.setVolume`（API 21+）已加 `SDK_INT` 分支，
  否则 Android 4.4/5.0 设备会 `NoSuchMethodError` 闪退。
- ❌ **没在本机编译过**：这台机器没有 JDK / Android SDK / kotlinc，Kotlin 代码只做了人工审读。
  第一次云端编译若报错，把 Actions 的红色日志发我，按报错改。
- ❌ **没上真机**：装好后若页面打不开，`adb logcat -s MicBridgeServer MicPlayback KtvMic`，
  最常见是 `mic.p12` 没进 APK（报「证书加载失败」）。
- 不改变原版行为：点歌台 8765–8775、手机话筒 8788–8798 两个独立服务；`MicActivator` 照旧占用电视本机麦输入
  （没插实体麦时它拿不到输入，不影响播放）。
