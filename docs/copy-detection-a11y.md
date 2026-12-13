# 复制检测（无障碍）：探索记录

> 目标：手机 → 电脑剪贴板同步，做到「用户一复制就同步」，而不是固定间隔轮询。
> 最终把「长按文本 → 弹出菜单 → 点复制」这个最原始的诉求跑通了，且**不依赖 adb 常驻、不做持续抢焦点轮询**。

---

## 1. 问题与硬约束

- **原始失败场景**：长按文本 → 弹出选择菜单 → 点「复制」，Linux 端收不到。
- **用户明确约束**：
  1. 不能靠固定间隔轮询（会盖住/干扰真实触发结果，且抢焦点会顶掉菜单）；
  2. 不能用 adb 常驻方案（无线调试一直开会耗电）。
- **系统环境**：Android 16（SDK 36），vivo OriginOS，机型 V2301A。

---

## 2. 关键系统限制（先摸清"敌人"）

| # | 限制 | 结论 |
|---|---|---|
| 1 | `ClipboardService.clipboardAccessAllowed()`（Android 10+） | 后台 App 读剪贴板，必须满足其一：①默认输入法；②有窗口焦点；③持 `READ_CLIPBOARD_IN_BACKGROUND`。第三方服务在前台服务里也读不到。 |
| 2 | `OnPrimaryClipChangedListener` 被同一套规则过滤 | 后台收不到任何复制回调。 |
| 3 | 无障碍服务里「直接读剪贴板」 | 实测同样被拒（诊断日志 `directClip=-1`）。 |
| 4 | vivo 文本选择工具条（`翻译/剪切/复制/粘贴`）点「复制」 | 不发 `TYPE_VIEW_CLICKED`；只发一条「选区塌缩」的 `TYPE_VIEW_TEXT_SELECTION_CHANGED`（`from==to`）。 |
| 5 | `TYPE_WINDOWS_CHANGED` | 加 `flagRetrieveInteractiveWindows` 后能收到，但只有 `ADDED(1)/CHILDREN(8)/LAYER(512)`，**没有 `REMOVED(2)`**——工具条是窗口内的子 View，不是独立窗口。 |
| 6 | 微信消息长按菜单 | 自绘菜单，点击 / 选区 / 窗口变化**全程静默**，无障碍拿不到任何信号。 |
| 7 | 系统级「已复制」Toast | **唯一全平台统一、对所有 App 都出现的复制信号**（Android 12+ 标准 Toast：软件图标 + 已复制）。 |

> 一句话：**读剪贴板离不开抢焦点；而检测复制，只能去抓那个"谁都会弹"的 Toast。**

---

## 3. 尝试过的方案（时间线，含失败原因）

1. **浮窗抢焦点轮询**（`BackgroundClipboardReader` 智能轮询）
   能读到，但持续抢焦点会顶掉选择菜单/输入法，且违背"不要固定轮询"。
2. **1px overlay Activity（KDE 风格）**
   后台启动 Activity 受系统限制，已回退。
3. **adb shell 桥（uid 2000 + `com.android.shell`）**
   `ClipboardBridge.java` 以 shell 身份读剪贴板，零焦点零干扰、极其可靠；但**需要调试常开**，被用户否决（耗电）。
4. **无障碍「文案/id 匹配」点击**
   对自带可访问复制按钮的 App 有效（豆包 `msg_action_copy`）；对 vivo/微信自绘菜单无效。
5. **选中变化开窗 + 任意点击触发**
   vivo 工具条点复制不发点击 → 无效。
6. **窗口变化 `REMOVED` 触发**
   补了 `flagRetrieveInteractiveWindows` 后窗口事件能到，但根本没有 `REMOVED` → 无效。
7. **「选区塌缩」判定复制** ✅
   真实选区 `from≠to`，随后塌缩成 `from==to`，即视为点了复制；还能从节点文本按 `from..to` 截出选中文字。
8. **选中文字直接回传** ✅
   塌缩时把截到的选中文字直接发给主机，绕开"抢焦点读剪贴板"（输入法占焦点时读不到）。
9. **「已复制」Toast 监听** ✅（通用信号）
   `TYPE_NOTIFICATION_STATE_CHANGED` 文本含「已复制」→ 说明刚复制过 → 抢焦点读剪贴板。**微信/豆包都靠这条跑通。**

---

## 4. 最终方案

### 4.1 三条触发路径（命中任一即同步）

| 路径 | 触发条件 | 处理 | 覆盖 |
|---|---|---|---|
| **A. 复制 Toast** | `TYPE_NOTIFICATION_STATE_CHANGED` 文本含 `已复制 / 复制成功 / 已拷贝 / Copied` | 抢焦点读剪贴板 | 通用（微信、豆包、任意弹「已复制」的 App） |
| **B. 选区塌缩** | `from != to` 记录选区；随后 `from == to` 判定为「点了复制」 | 直接把截到的选中文字发给主机 | 标准输入框 / 浏览器 / 可选中文字 |
| **C. 点击匹配** | 点击文案含 `复制/拷贝/copy`，或 id 以 `/copy` 结尾，或向上 3 层父节点命中 | 抢焦点读剪贴板 | 自带可访问复制按钮的 App（豆包） |

三条路径最终都汇入 `SyncService.handleLocalClipboardText()`：`sha256` 去重（`lastSentLocalHash` / `lastAppliedHostHash`）→ 未变化则跳过 → 变化才发送。因此**误判/多触发不会重复发送**。

### 4.2 抢焦点读取细节（`BackgroundClipboardReader`）

- 常驻一个屏幕正中 **1×1、不可触摸**的窗口；读取时**只翻转 `FLAG_NOT_FOCUSABLE`** 并 `requestFocus`，读完恢复，`FLAG_NOT_TOUCHABLE` 始终不清除（永不参与触摸分发）。
- `poke()` 后**延迟 250ms** 再抢焦点（等选择工具条 / Toast 让出焦点），并在 **450ms 后补读一次**（第一次易读空，第二次通常能读到；内容未变会被去重）。
- 长时间无新内容会把窗口整体摘掉，避免系统长期认为 App「显示在其他应用上层」。

### 4.3 关键配置（`accessibility_service_config.xml`）

- `accessibilityEventTypes = typeViewClicked | typeViewTextSelectionChanged | typeWindowsChanged | typeNotificationStateChanged`
- `accessibilityFlags = flagReportViewIds | flagIncludeNotImportantViews | flagRetrieveInteractiveWindows`
- `canRetrieveWindowContent = true`；**不申请**无障碍按钮（避免侧边人形图标）。

---

## 5. 验证证据（真机日志节选）

```
# 浏览器：选中→复制（B 路径直接回传选中文字）
真实选区 pkg=com.android.chrome from=57 to=64 选中=7字
选区塌缩 ... 判定复制=true 兜底文字=7字
手机剪贴板 -> 主机（7 字符）

# 设置页搜索框：全选→复制
真实选区 pkg=com.android.settings from=0 to=9 选中=9字
选区塌缩 ... 判定复制=true 兜底文字=9字
选区塌缩＝点了复制，直接发送选中文字（9 字）
手机剪贴板 -> 主机（9 字符）

# 豆包消息：长按→复制（C 路径点击匹配）
click pkg=com.larus.nova nodeDesc=[复制] nodeId=com.larus.nova:id/msg_action_copy
检测到复制（文案/id 匹配）
读取结束 text=657
手机剪贴板 -> 主机（657 字符）

# 微信 / 豆包（最终，A 路径 Toast 触发）
通知/吐司 pkg=... text=[已复制]
检测到复制（复制吐司「已复制」）→ 读取结束 text=N → 手机剪贴板 -> 主机
```

---

## 6. 覆盖矩阵

| 场景 | 触发路径 | 结果 |
|---|---|---|
| 普通输入框 / 网页 长按选字 → 复制 | B 选区塌缩 | ✅ |
| 浏览器 | B | ✅ |
| 豆包消息 长按 → 复制 | C 点击匹配（或 A Toast） | ✅ |
| 微信消息 长按 → 复制 | A「已复制」Toast | ✅ |
| 任意 App 复制（弹「已复制」Toast） | A | ✅ |

---

## 7. 已知限制与注意事项

- **vivo 在 App 重装 / 被强停 / 从最近任务划掉时会收回无障碍服务**（实测强停后
  `enabled_accessibility_services` 变 `null`）。对策见第 8.4 节「只授权一次」。排查第一步先确认
  `enabled_accessibility_services` 非空、App 进程在跑。
- 若某 App 复制后**不弹「已复制」Toast**，且既无选区塌缩、也无可访问的复制按钮，则该场景无法感知。
- **选区塌缩会把「取消选择」也当成复制**：靠内容去重与容忍误判兜底（发送的通常就是用户选中的文字，影响很小）。
- 输入法占焦点时抢焦点可能读不到剪贴板：此时若已截到选中文字（B 路径），会**直接回传文字**兜底。
- 后台直读剪贴板被系统禁止，抢焦点这一步无法省略。

---

## 8. 权限提醒与「只授权一次」

### 8.1 需要的权限及缺失后果

| 权限 | 作用 | 缺失后果 |
|---|---|---|
| 无障碍「复制检测」 | 三路触发全靠它 | 点复制完全无反应（**核心**） |
| 悬浮窗 `SYSTEM_ALERT_WINDOW` | 1×1 抢焦点读剪贴板 | 后台读不到剪贴板 |
| 电池优化白名单 | 避免后台被限流 | 后台同步变慢/被断 |
| 安装未知应用 | 打开/安装收到的 APK | 收到的安装包打不开 |
| 通知 `POST_NOTIFICATIONS` | 前台服务通知 / 同步按钮 | 看不到状态、无手动同步入口 |

### 8.2 统一的权限提醒（不让用户自己找）

- 主界面顶部**黄色横幅**：有缺失项就显示「有 N 项权限未开启」，全部开启后自动隐藏；
- 点横幅弹出**明细列表**：每项一行「① 权限名 + 为什么需要 / 在哪开」，点整行跳到对应系统设置；
- 回到前台仍有缺失时，**自动跳到第一项缺失的设置页**（不用用户自己找）；无障碍优先直达
  「互传 · 复制检测」的开关页（`android.settings.ACCESSIBILITY_DETAILS_SETTINGS` +
  `Intent.EXTRA_COMPONENT_NAME`，API 26+），不支持时回退无障碍总列表；
- 防死循环：同一项没开好不重复跳；开好后自动推进到下一项。

> 踩坑：标准 `AlertDialog` 的 `setMessage` 与 `setItems` **不能共存**（列表会被吞掉），
> 所以明细改用自建视图（`LinearLayout` 逐行）。

### 8.3 vivo 会收回无障碍（实测证据）

对 App 执行强停后：

```
强停前: com.linux.phonesync/com.linux.phonesync.ClipboardWatcherService
强停后: null
```

即 **App 被强停 / 从最近任务划掉，系统直接收回第三方无障碍权限**——这是 ROM 安全策略，
App 自身无法阻止，只能「自愈」或「降低被强停的概率」。

### 8.4 「只授权一次」

- **路线 A（真正一劳永逸，需一次性 adb）**：一次性授予写系统设置权限：
  ```bash
  adb shell pm grant com.linux.phonesync android.permission.WRITE_SECURE_SETTINGS
  ```
  之后 App 每次启动若发现无障碍被收回，会**自动写回**
  `enabled_accessibility_services` + `accessibility_enabled` 自愈（Toast「已自动恢复无障碍授权」）。
  只需一次，之后可永久关闭无线调试，不影响、也不耗电。
- **路线 B（零 adb）**：App「管理」菜单 →「自启动白名单」加入允许（直达 vivo
  `com.vivo.permissionmanager/.activity.BgStartUpManagerActivity`，action
  `com.iqoo.secure.BGSTARTUPMANAGER`）。减少被强停从而减少被收回，但系统强停仍会收回，做不到 100%。

---

## 9. 调试

```bash
adb logcat -s ClipWatcher BgClipboard SyncService
```

关键日志：`通知/吐司`、`真实选区`、`选区塌缩`、`检测到复制`、`读取结束`、`手机剪贴板 -> 主机`。

排查无障碍是否生效：

```bash
adb shell settings get secure enabled_accessibility_services
adb shell dumpsys accessibility | grep -iE "Bound services|eventTypes="
```

排查「只授权一次」是否生效：

```bash
adb shell dumpsys package com.linux.phonesync | grep -i WRITE_SECURE_SETTINGS
```

---

## 10. 文件改动

| 文件 | 作用 |
|---|---|
| `ClipboardWatcherService.kt` | 无障碍服务，三路触发（Toast / 选区塌缩 / 点击匹配） |
| `BackgroundClipboardReader.kt` | 1×1 抢焦点读取；`poke` 延迟 + 补读 |
| `SyncService.kt` | `requestBackgroundClipboardPoke()`、`submitAccessibilityClipboardText()` |
| `MainActivity.kt` | 权限横幅、明细对话框、自动跳转、`autoRestoreAccessibility()` 自愈、自启动跳转 |
| `activity_main.xml` | 顶部权限提醒横幅 |
| `AndroidManifest.xml` | 无障碍服务注册；`WRITE_SECURE_SETTINGS`（一次性授权用） |
| `accessibility_service_config.xml` | 事件类型 + flags |
| `DebugLog.kt` | App 内内存环形日志（便于真机排查） |
