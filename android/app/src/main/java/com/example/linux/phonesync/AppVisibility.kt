package com.linux.phonesync

/**
 * 进程内的前台状态。
 *
 * 主界面在前台时，剪贴板由监听器 + onResume 直接读，完全不需要窗口；
 * 退到后台后由 [BackgroundClipboardReader] 在「无障碍触发复制动作」的那一刻
 * 借一次极短焦点读取。这里只告诉它「App 现在在前台，不用它管」。
 */
object AppVisibility {
    @Volatile
    var uiVisible: Boolean = false
}
