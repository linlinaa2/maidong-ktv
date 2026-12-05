# MainActivity 接线（手工版）

`python3 patch_main_activity.py app/src/main/java/com/local/ktv/MainActivity.kt` 会自动做完下面 5 处，
幂等、可重跑。只有在锚点对不上（你换了上游版本）时才需要照本文手动改。
下文行号基于 `com.local.ktv` versionCode 42 / v1.5.10。

---

## 1. 声明服务（约 177 行，`remoteServer` 那行后面）

```kotlin
    private val remoteServer by lazy { LocalRemoteServer(this) }
    /** 手机话筒: 手机麦克风 → 本机扬声器(见 MicBridgeServer.kt)。 */
    private val micBridge by lazy { MicBridgeServer(this) }
```

## 2. onCreate 里启动（约 574 行，`requestMicActivation` 那行后面）

```kotlin
        main.postDelayed({ requestMicActivation() }, 4000L)
        main.postDelayed({ startMicBridge() }, 4500L)
```

> 放在麦克风权限申请之后 0.5s，避免和权限弹窗抢前台。失败只写日志，不影响 KTV 主流程。

## 3. 加两个函数（约 3621 行，`private fun startRemoteServer()` 之前）

```kotlin
    /** 启动「手机当话筒」服务(HTTPS + WebSocket, 端口 8788 起)。失败只记日志, 不影响 KTV 主流程。 */
    private fun startMicBridge() {
        if (micBridge.isRunning) return
        if (micBridge.start()) {
            Log.i("KtvMic", "手机话筒已就绪: " + micBridge.url(localIp()))
        } else {
            Log.w("KtvMic", "手机话筒启动失败: " + micBridge.error())
        }
    }

    /** 电视上弹出二维码: 手机扫码 → 点「开始当话筒」, 手机就成无线麦克风。 */
    private fun showMicBridgeDialog() {
        startMicBridge()
        val url = micBridge.url(localIp())
        if (url == null || url.isBlank()) {
            AlertDialog.Builder(this).setTitle("手机话筒")
                .setMessage(micBridge.error() ?: "请先让本机连上 Wi-Fi 或有线局域网")
                .setNegativeButton("关闭", null).create().showForTv()
            return
        }
        val qr = ImageView(this)
        qr.setImageBitmap(qrBitmap(url, dp(240)))
        qr.setPadding(dp(12), dp(12), dp(12), dp(12))
        val tip = TextView(this)
        tip.text = "手机 Chrome 扫码 → 点「开始当话筒」\n" + url +
            "\n第一次提示不安全: 高级 → 继续前往"
        tip.textSize = 14f
        tip.gravity = Gravity.CENTER
        tip.setPadding(dp(8), dp(12), dp(8), 0)
        val panel = LinearLayout(this)
        panel.orientation = LinearLayout.VERTICAL
        panel.gravity = Gravity.CENTER_HORIZONTAL
        panel.setPadding(dp(24), dp(16), dp(24), 0)
        panel.addView(qr)
        panel.addView(tip)
        AlertDialog.Builder(this).setTitle("手机话筒")
            .setView(panel)
            .setNegativeButton("关闭", null)
            .create().showForTv()
    }
```

> 用的都是 MainActivity 里现成的：`localIp()`、`qrBitmap(text, size)`、`dp()`、`showForTv()`。
> 服务绑 0.0.0.0，所以换 IP / 换 Wi-Fi 不用重启，`url(localIp())` 取的是当前地址。

## 4. onDestroy 里释放（约 796 行，`micActivator.stop()` 后面）

```kotlin
        micActivator.stop()
        micBridge.stop()
```

## 5. 设置入口（约 2145 行，「麦克风音量」那个 addSettingsItem 之后）

```kotlin
                addSettingsItem(
                    content,
                    "麦克风音量",
                    "由功放/混音器硬件调节",
                    View.OnClickListener { v: View? -> toast("麦克风音量由功放/混音器硬件调节") })
                addSettingsItem(
                    content,
                    "手机话筒",
                    "手机当麦克风 · 扫码连接",
                    View.OnClickListener { v: View? -> showMicBridgeDialog() })
```

---

## 编译

```bash
bash ../mic-patch/certs/make-cert.sh     # 先出 assets/mic.p12 + mic.crt
./gradlew assembleDebug                  # release 会被 lint NewApi 阻断, 用 debug
```

装好开 App → 设置 → 音频控制 → 手机话筒 → 二维码 → 手机 Chrome 扫码。

## 出问题看日志

```bash
adb logcat -s MicBridgeServer MicPlayback KtvMic
```

| 日志 | 含义 |
|---|---|
| `证书加载失败(assets/mic.p12 缺失?)` | 没跑 make-cert.sh，或 p12 没打进去 |
| `端口 8788–8798 均被占用` | 有别的进程占着，改 PORT_RANGE 或重启设备 |
| `手机话筒启动失败` | 同上，看 `lastError` 原文 |
| 页面能开但没声音 | 手机端没点「开始当话筒」，或电视音量/手机音量滑块为 0 |
