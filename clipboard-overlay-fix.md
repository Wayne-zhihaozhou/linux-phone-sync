# 后台剪贴板方案改造：用「浮层 Activity」替代常驻 grab 窗口

> 目标：后台（App 退到系统界面之后）也能把手机剪贴板发到主机，并且不再出现
> 「正在其他应用上方显示」的常驻下拉提示。

---

## 1. 问题与根因

当前 `SyncService` 在后台读剪贴板的机制是「挂一个常驻窗口 → 临时去掉
`FLAG_NOT_FOCUSABLE` 抢一次焦点 → 读一下 → 再盖回去」。三种窗口类型表现不同：

| 方案 | 能否抢到焦点（后台能发） | 是否有常驻提示 |
| --- | --- | --- |
| `TYPE_APPLICATION_OVERLAY`（改之前） | ✅ | ❌ 窗口常驻 = 提示一直挂着 |
| `TYPE_TOAST`（上一轮改的） | ❌ toast 被系统锁定 focus，抢不到 | ✅ |
| **浮层 Activity**（本方案 / KDE 同款） | ✅ 拿到真前台焦点 | ✅ 一闪即逝，不挂常驻窗口 |

关键事实：**「正在其他应用上方显示」这个通知是「持久化的 `TYPE_APPLICATION_OVERLAY`
窗口」特有的**。只要后台存在一个常驻 overlay 窗口，系统就把它计数为 overlay，提示就挂住。
KDE Connect 不用那种常驻窗口，而是每次读取时顶起一个 Activity，读完立刻销毁，所以既不卡焦点、
也不留常驻提示。

> 注意：这跟「Android 10+ 后台读剪贴板必须前台有焦点」是两回事。后台能读的**前提**是某个窗口/
> Activity 在那一刻拿到输入焦点；本方案用浮层 Activity 在那一刻拿到真前台焦点，而不是靠常驻窗口硬抢。

---

## 2. KDE Connect 真实是怎么做的（源码级）

参考 `KDE/kdeconnect-android`：

- `plugins/clipboard/ClipboardFloatingActivity.kt` ——
  https://raw.githubusercontent.com/KDE/kdeconnect-android/master/src/main/java/org/kde/kdeconnect/plugins/clipboard/ClipboardFloatingActivity.kt
- `plugins/clipboard/ClipboardListener.kt` ——
  https://raw.githubusercontent.com/KDE/kdeconnect-android/master/src/main/java/org/kde/kdeconnect/plugins/clipboard/ClipboardListener.kt

它做两件事：

1. **后台检测剪贴板变化靠读 `logcat`，不靠监听器。** Android 10+ 对后台 App
   禁用 `addPrimaryClipChangedListener`，所以 KDE 跑
   `Runtime.exec("logcat", "-T", ts, "E ClipboardService")`，扫到含自己包名的日志行就触发。
   这步需要 `android.permission.READ_LOGS`（`adb pm grant … READ_LOGS` 或 root/LSPosed）。

2. **读剪贴板顶起一个「浮层 Activity」，拿到焦点立刻读完就 finish。**
   `onWindowFocusChanged(hasFocus=true)` 时就是「现在能确定可以读剪贴板了」：
   ```kotlin
   override fun onWindowFocusChanged(hasFocus: Boolean) {
       if (hasFocus) {
           ClipboardListener.instance(this).onClipboardChanged() // 此时有焦点，能读
           ...
           finish()
       }
   }
   ```
   它用 `FLAG_LAYOUT_NO_LIMITS | FLAG_NOT_TOUCH_MODAL`(无黑边)、`NEW_TASK|CLEAR_TASK`
   从后台把这一个 Activity 顶到最上层；拿到真前台焦点 → 读剪贴板 → `finish()`。
   **它根本不用 `TYPE_APPLICATION_OVERLAY`**，所以不会触发常驻 overlay 提示。
   源码注释里明确：`SYSTEM_ALERT_WINDOW`(悬浮窗权限)是**可选的**、「让功能更稳」，不是必需。

KDE Bug #446366（https://bugs.kde.org/show_bug.cgi?id=446366）也印证了这一点：
用户关掉「显示在其它应用上层」后，后台手机→PC 剪贴板同步就失效——即 KDE 本身依赖悬浮窗/权限
才能可靠地让浮层 Activity 冒出来。没有 root 时自动检测还受 `READ_LOGS` 限制。

---

## 3. 本方案的设计取舍

- **主路径 = 浮层 Activity**，镜像 KDE 的 `ClipboardFloatingActivity`：
  每次后台读取时顶起一个透明 Activity → 拿到真前台焦点 → 读剪贴板 → 立即 `finish()`。
  全程不挂常驻 overlay 窗口 → 没有「一直挂着」的提示；又因为是真前台焦点 → 后台能发。

- **前台路径不动**：App 在前台时直接读（`MainActivity.onResume` → `requestClipboardSync`，
  Service 内已自带焦点），不需要浮层 Activity。

- **变化检测仍用轮询 + 剪贴板监听器**（不引入 logcat/READ_LOGS，保持免 root）：
  - 主界面在前台时：剪贴板监听器回调直接读、发；
  - 退到后台后：每 1s 轮询一次，`readClipboardText()` 读不到才顶浮层 Activity。

- **Android 12+ 后台启动 Activity 的限制**：纯后台 `NEW_TASK` 启动在某些机型可能不会冒头。
  本 App 跑着一个前台服务（`SyncService`，`FOREGROUND_SERVICE_DATA_SYNC`），比纯后台启动的
  成功率高很多——这也是 KDE 保留悬浮窗权限作「更稳」兜底的原因。实测以本机模拟器为准。

- **兜底**：若某机型浮层 Activity 始终不冒头（读不到、又无法 root），最坏情况退化为「只能前台发」。
  本方案不为此引入常驻 overlay（会回到一直挂着提示的老问题）。

---

## 4. 改动清单（代码）

### 4.1 新建 `ClipboardOverlayActivity.kt`
透明 Activity，镜像 KDE：`onWindowFocusChanged(hasFocus=true)` 时读剪贴板并交给 Service，然后 finish。
- 启动标志：`FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_CLEAR_TASK`（可加 `NOT_TOUCH_MODAL / NO_LIMITS`）。
- 超时：最多等 ~2s 拿到焦点；拿不到就 finish，不卡住下一次轮询。
- 结果回传给 Service：调用 `SyncService.onOverlayClipboard(text)`（同进程 companion 入口）。

### 4.2 `AndroidManifest.xml`
- 注册 `ClipboardOverlayActivity`：`exported="false"`、`excludeFromRecents="true"`、
  透明主题；可选配一个 intent-filter 便于定位。保留现有 `SYSTEM_ALERT_WINDOW`(可选兜底)。

### 4.3 `SyncService.kt`
- 删除常驻 grab 窗口 machinery（`ensureOverlayAdded / setOverlayFocusable / removeOverlay`、
  `overlayView / overlayParams / overlayOnFocus / overlayGeneration`）。
- 新增：companion `_instance` + `onOverlayClipboard(text)`；实例方法
  `dispatchLocalClipboardFromOverlay(text)` = 复用已有 `handleLocalClipboardText`(去重+发送)。
- 替换两个调用点（后台轮询 else、剪贴板监听回调 Q+）为「顶浮层 Activity」：
  `sendLocalClipboardViaOverlay()`，用 `overlayBusy` 做「同一时刻只允许一次」。

---

## 5. 验证步骤（本机模拟器，Android 14 / API 30+）

1. 装回 App；连接主机（与之前相同的 host/port）。
2. **前台能发**：打开 App → 手机复制一段文字 → 看主机是否收到。
3. **后台能发 + 无常驻提示**：
   - App 在首页但退到系统界面之后（切到桌面/另一个 App，锁屏再解锁）；
   - 手机复制一段新文字 → 等约 1–2s → 看主机是否收到该剪贴板；
   - 全程观察下拉「正在其他应用上方显示」提示：不应常驻。若偶发闪一下属可接受（Activity 冒头瞬间）。
4. **断线自愈**：断开后再连，后台同步应恢复。
5. 观察 logcat `SyncService` / `ClipboardOverlayActivity` 确认浮层 Activity 被顶起并已读取。

### 回滚
若浮层 Activity 在本机始终不冒头且无 root 兜底：把本方案 revert（git checkout 对应文件/提交），
退回「前台能发、后台靠常驻窗口」的旧行为即可。文档与代码改动均独立可逆。
