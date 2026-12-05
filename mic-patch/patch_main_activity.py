#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把手机话筒的 4 处接线自动打进 MainActivity.kt(幂等, 可重复执行)。

用法:
    python3 patch_main_activity.py path/to/app/src/main/java/com/local/ktv/MainActivity.kt

做四件事:
    1) 声明 private val micBridge by lazy { MicBridgeServer(this) }
    2) onCreate 里 requestMicActivation 之后 4.5s 启动话筒服务
    3) 插入 startMicBridge() / showMicBridgeDialog()
    4) onDestroy 里释放话筒服务
    5) 旧版设置弹窗(音频控制页)里加一条「手机话筒」
   6) 新版设置页(主页 → ⚙️ 设置)的条目列表顶部加一条「手机话筒」← 用户实际能看到的入口
   7) AndroidManifest 加 .MicClientActivity 启动项「麦动话筒」← 手机原生话筒端

不修改任何既有行的内容, 只在锚点后插入。找不到锚点会直接报错退出(不改文件)。
"""
import io
import os
import sys

DECL_ANCHOR = "    private val remoteServer by lazy { LocalRemoteServer(this) }\n"
DECL_ADD = """    /** 手机话筒: 手机麦克风 → 本机扬声器(见 MicBridgeServer.kt)。 */
    private val micBridge by lazy { MicBridgeServer(this) }
"""

BOOT_ANCHOR = "        main.postDelayed({ requestMicActivation() }, 4000L)\n"
BOOT_ADD = """        main.postDelayed({ startMicBridge() }, 4500L)
        // 还没有手机接入过 -> 自动把二维码摆到屏幕上, 免得用户找不到入口(可在弹窗点关闭)。
        main.postDelayed({
            runCatching {
                if (micBridge.clients() == 0) showMicBridgeDialog()
            }.onFailure { e -> Log.w("KtvMic", "自动弹二维码失败: " + e.message) }
        }, 9000L)
"""

FUNCS_ANCHOR = "    private fun startRemoteServer() {\n"
FUNCS_ADD = """    /** 启动「手机当话筒」服务(HTTPS + WebSocket, 端口 8788 起)。失败只记日志, 不影响 KTV 主流程。 */
    private fun startMicBridge() {
        if (micBridge.isRunning) return
        if (micBridge.start()) {
            Log.i("KtvMic", "手机话筒已就绪: " + micBridge.url(localIp()) + " / 原生端 " + micBridge.pcmAddress(localIp()))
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
        val pcm = micBridge.pcmAddress(localIp())
        tip.text = "手机 Chrome 扫码 → 点「开始当话筒」\\n" + url +
            "\\n第一次提示不安全: 高级 → 继续前往" +
            (if (pcm == null) "" else "\\n\\n延迟更低: 手机装「麦动话筒」App(同一个安装包),\\n打开后填 " + pcm)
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

"""

DESTROY_ANCHOR = "        micActivator.stop()\n"
DESTROY_ADD = """        micBridge.stop()
"""

MENU_ANCHOR = """                addSettingsItem(
                    content,
                    "麦克风音量",
                    "由功放/混音器硬件调节",
                    View.OnClickListener { v: View? -> toast("麦克风音量由功放/混音器硬件调节") })
"""
MENU_ADD = """                addSettingsItem(
                    content,
                    "手机话筒",
                    "手机当麦克风 · 扫码连接",
                    View.OnClickListener { v: View? -> showMicBridgeDialog() })
"""


# 新版设置页(showSettingsPage)的条目列表: 插成第一条, 一进设置就能看到。
SETTINGS_PAGE_ANCHOR = "        val entries = listOf(\n"
SETTINGS_PAGE_ADD = """        val entries = listOf(
            SettingsEntry(
                R.drawable.ic_ctrl_tv_mic_incr,
                "手机话筒",
                "手机当麦克风 · 扫码连接",
                "扫码",
            ) { showMicBridgeDialog() },
"""


# 「声音设置」弹窗里再放一条入口(第三处, 用户从任意路径都能撞见)
SOUND_PAGE_ANCHOR = """        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(content, LinearLayout.LayoutParams(-1, -2))
        }
"""
SOUND_PAGE_ADD = """        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(content, LinearLayout.LayoutParams(-1, -2))
            addView(button("📱 手机话筒(扫码)", View.OnClickListener { v: View? -> showMicBridgeDialog() }))
        }
"""


MANIFEST_ANCHOR = "    </application>\n"
MANIFEST_ADD = """        <!-- 手机话筒端: 手机装同一个包, 点这个图标直接进原生话筒(不用开 KTV 界面) -->
        <activity
            android:name=".MicClientActivity"
            android:configChanges="keyboard|keyboardHidden|orientation|screenSize"
            android:exported="true"
            android:label="麦动话筒"
            android:screenOrientation="portrait"
            android:theme="@android:style/Theme.DeviceDefault.NoActionBar">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>

"""


def find_manifest(start_path):
    """从 MainActivity.kt 往上找 app/src/main/AndroidManifest.xml。"""
    d = os.path.dirname(os.path.abspath(start_path))
    for _ in range(8):
        cand = os.path.join(d, "AndroidManifest.xml")
        if os.path.isfile(cand):
            return cand
        d = os.path.dirname(d)
        if d in ("/", ""):
            break
    return None


def patch_manifest(start_path):
    """加 MicClientActivity(第二个启动图标)。失败只告警, 不阻断。"""
    path = find_manifest(start_path)
    if path is None:
        print("! 找不到 AndroidManifest.xml, 手机上没有「麦动话筒」独立图标(仍可从设置里扫码用)")
        return 0
    with io.open(path, encoding="utf-8") as f:
        src = f.read()
    if "MicClientActivity" in src:
        print("清单已含 MicClientActivity, 跳过")
        return 0
    if src.count(MANIFEST_ANCHOR) != 1:
        print("! 清单里 </application> 不唯一, 跳过原生话筒图标")
        return 0
    out = src.replace(MANIFEST_ANCHOR, MANIFEST_ADD + MANIFEST_ANCHOR, 1)
    with io.open(path, "w", encoding="utf-8") as f:
        f.write(out)
    print("已修改清单: " + path + " (新增 .MicClientActivity 启动项「麦动话筒」)")
    return 0


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    path = sys.argv[1]
    with io.open(path, encoding="utf-8") as f:
        src = f.read()

    if "micBridge" in src:
        print("已经打过补丁(检测到 micBridge), 跳过: " + path)
        return 0

    steps = [
        ("声明 micBridge", DECL_ANCHOR, DECL_ANCHOR + DECL_ADD),
        ("onCreate 启动", BOOT_ANCHOR, BOOT_ANCHOR + BOOT_ADD),
        ("插入函数", FUNCS_ANCHOR, FUNCS_ADD + FUNCS_ANCHOR),
        ("onDestroy 释放", DESTROY_ANCHOR, DESTROY_ANCHOR + DESTROY_ADD),
        ("旧设置弹窗入口", MENU_ANCHOR, MENU_ANCHOR + MENU_ADD),
        ("新版设置页入口", SETTINGS_PAGE_ANCHOR, SETTINGS_PAGE_ADD),
        ("声音设置弹窗入口", SOUND_PAGE_ANCHOR, SOUND_PAGE_ADD),
    ]

    out = src
    missing = []
    for name, anchor, repl in steps:
        if out.count(anchor) != 1:
            missing.append("%s (锚点出现 %d 次, 需要恰好 1 次)" % (name, out.count(anchor)))
            continue
        out = out.replace(anchor, repl)

    if missing:
        print("补丁未应用, 以下锚点对不上(源码版本可能不同):")
        for m in missing:
            print("  - " + m)
        print("请按 MainActivity-接线.md 手工改。")
        return 1

    with io.open(path, "w", encoding="utf-8") as f:
        f.write(out)
    print("已修改: " + path)
    print("  1) private val micBridge by lazy { MicBridgeServer(this) }")
    print("  2) onCreate: main.postDelayed({ startMicBridge() }, 4500L)")
    print("  3) startMicBridge() / showMicBridgeDialog()")
    print("  4) onDestroy: micBridge.stop()")
    print("  5) 旧设置弹窗 → 音频控制 → 手机话筒")
    print("  6) ⚙️ 设置 页首条 → 手机话筒(扫码)")
    print("  7) 声音设置弹窗里 + 启动 9s 后自动弹二维码(手机没连过时)")
    print("  8) 弹窗显示原生话筒端 IP:端口")
    patch_manifest(path)
    return 0


if __name__ == "__main__":
    sys.exit(main())
