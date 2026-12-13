package com.linux.phonesync.bridge;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.IBinder;
import android.util.Base64;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 运行在 **shell uid（2000）** 的剪贴板读取器，用 `adb shell app_process` 拉起。
 *
 * 原理：AOSP `ClipboardService.clipboardAccessAllowed()` 对持有
 * READ_CLIPBOARD_IN_BACKGROUND 的调用方放行，而 com.android.shell 在
 * packages/Shell/AndroidManifest.xml 里声明了该权限（"Shell can access the clipboard
 * for testing purposes"）。所以以 shell 身份、用 "com.android.shell" 包名读剪贴板时
 * **不需要窗口焦点**，也不建窗口/不抢焦点/不用无障碍。
 *
 * 两条取数路径（优先 A）：
 *   A. 通过系统自带的 ClipboardManager：用 ActivityThread.systemMain() 造出系统 Context，
 *      再 createPackageContext("com.android.shell")，让**系统自己的 API 去拼参数**——
 *      厂商改过的 IClipboard 签名（实测有的机型是 7 个参数）也能自动适配。
 *   B. 反射 IClipboard.getPrimaryClip：按参数类型填值（String→包名/null，int→0，
 *      boolean→false/true 都试），A 不可用时兜底。
 *
 * 输出协议（stdout）：
 *   LPBRIDGE ready uid=…        就绪
 *   LPBRIDGE path=A|B …         用的是哪条路径
 *   LPBRIDGE read-problem: …    读失败原因（排错用）
 *   LPCLIP &lt;base64(UTF-8)&gt;   剪贴板内容变化
 */
public final class ClipboardBridge {

    private static final String SHELL_PACKAGE = "com.android.shell";
    private static final long POLL_MS = 150L;

    private static ClipboardManager clipboardManager;
    private static Method getPrimaryClip;
    private static Object clipboardIface;
    private static List<Object[]> candidateArgs = new ArrayList<Object[]>();
    private static int chosenArgs = -1;
    private static String pathDescription = "?";

    private ClipboardBridge() {
    }

    public static void main(String[] args) {
        boolean once = false;
        for (String arg : args) {
            if ("--once".equals(arg)) {
                once = true;
            }
        }

        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true);
        String initProblem = init();
        if (initProblem != null) {
            out.println("LPBRIDGE error: " + initProblem);
            out.flush();
            return;
        }
        out.println("LPBRIDGE ready uid=" + android.os.Process.myUid());
        out.println("LPBRIDGE path=" + pathDescription);
        out.flush();

        int lastHash = 0;
        int lastLength = -1;
        boolean first = true;
        int attemptsWithoutText = 0;
        while (true) {
            String[] diag = new String[1];
            String text = read(diag);
            if (text != null && text.length() > 0) {
                attemptsWithoutText = 0;
                int hash = text.hashCode();
                if (first || hash != lastHash || text.length() != lastLength) {
                    lastHash = hash;
                    lastLength = text.length();
                    emit(out, text);
                    if (once) {
                        return;
                    }
                }
            } else {
                attemptsWithoutText++;
                if (attemptsWithoutText <= 5 && diag[0] != null) {
                    out.println("LPBRIDGE read-problem: " + diag[0]);
                    out.flush();
                }
                if (once && attemptsWithoutText >= 20) {
                    out.println("LPBRIDGE gave-up: 20 次尝试都没读到文本");
                    out.flush();
                    return;
                }
            }
            first = false;
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    // ------------------------------------------------------------------ 初始化

    /** @return null 表示成功，否则是失败原因。 */
    private static String init() {
        String contextProblem = initViaClipboardManager();
        if (contextProblem == null) {
            pathDescription = "A ClipboardManager(com.android.shell)";
            return null;
        }
        String reflectProblem = initViaReflection();
        if (reflectProblem == null) {
            pathDescription = "B IClipboard 反射 " + describeMethod();
            return null;
        }
        return "A: " + contextProblem + " / B: " + reflectProblem;
    }

    /** 路径 A：让系统 API 自己去拼调用参数（对厂商定制签名免疫）。 */
    private static String initViaClipboardManager() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Method systemMain = activityThread.getDeclaredMethod("systemMain");
            systemMain.setAccessible(true);
            Object thread = systemMain.invoke(null);
            if (thread == null) {
                return "ActivityThread.systemMain() 返回 null";
            }
            Method getSystemContext = activityThread.getDeclaredMethod("getSystemContext");
            getSystemContext.setAccessible(true);
            Context systemContext = (Context) getSystemContext.invoke(thread);
            if (systemContext == null) {
                return "getSystemContext() 为 null";
            }
            Context shellContext;
            try {
                shellContext = systemContext.createPackageContext(SHELL_PACKAGE, 0);
            } catch (Throwable t) {
                // 造不出 shell 的包上下文时退回系统上下文（包名就不对了，通常会被拒）
                shellContext = systemContext;
            }
            Object service = shellContext.getSystemService(Context.CLIPBOARD_SERVICE);
            if (!(service instanceof ClipboardManager)) {
                return "getSystemService(CLIPBOARD_SERVICE) 不是 ClipboardManager";
            }
            clipboardManager = (ClipboardManager) service;
            return null;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            return cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
    }

    /** 路径 B：反射 IClipboard，按类型填参数并准备多组候选值。 */
    private static String initViaReflection() {
        try {
            Class<?> serviceManager = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) serviceManager
                    .getMethod("getService", String.class)
                    .invoke(null, "clipboard");
            if (binder == null) {
                return "ServiceManager 拿不到 clipboard";
            }
            Class<?> stub = Class.forName("android.content.IClipboard$Stub");
            clipboardIface = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            if (clipboardIface == null) {
                return "asInterface 为 null";
            }

            Method best = null;
            for (Method method : clipboardIface.getClass().getMethods()) {
                if (!"getPrimaryClip".equals(method.getName())) {
                    continue;
                }
                if (best == null
                        || method.getParameterTypes().length < best.getParameterTypes().length) {
                    best = method;
                }
            }
            if (best == null) {
                return "没有 getPrimaryClip 方法";
            }
            best.setAccessible(true);
            getPrimaryClip = best;
            candidateArgs = buildCandidates(best.getParameterTypes());
            return null;
        } catch (Throwable t) {
            Throwable cause = unwrap(t);
            return cause.getClass().getSimpleName() + ": " + cause.getMessage();
        }
    }

    /** 第一个 String 是调用方包名（必须 com.android.shell），其余 String→null；
     *  int→0；boolean 两种取值都准备一份候选（不确定厂商含义）。 */
    private static List<Object[]> buildCandidates(Class<?>[] types) {
        List<Object[]> list = new ArrayList<Object[]>();
        list.add(buildArgs(types, false));
        for (Class<?> type : types) {
            if (type == Boolean.TYPE) {
                list.add(buildArgs(types, true));
                break;
            }
        }
        return list;
    }

    private static Object[] buildArgs(Class<?>[] types, boolean boolValue) {
        Object[] values = new Object[types.length];
        int stringIndex = 0;
        for (int i = 0; i < types.length; i++) {
            if (types[i] == String.class) {
                values[i] = (stringIndex++ == 0) ? SHELL_PACKAGE : null;
            } else if (types[i] == Integer.TYPE) {
                values[i] = Integer.valueOf(0);
            } else if (types[i] == Boolean.TYPE) {
                values[i] = Boolean.valueOf(boolValue);
            } else {
                values[i] = null;
            }
        }
        return values;
    }

    // ------------------------------------------------------------------ 读取

    private static String read(String[] diag) {
        if (clipboardManager != null) {
            try {
                ClipData clip = clipboardManager.getPrimaryClip();
                return extract(clip, diag);
            } catch (Throwable t) {
                Throwable cause = unwrap(t);
                diag[0] = "ClipboardManager 异常 " + cause.getClass().getName()
                        + ": " + cause.getMessage();
                return null;
            }
        }

        if (getPrimaryClip == null) {
            diag[0] = "没有可用的读取路径";
            return null;
        }

        String lastProblem = null;
        for (int i = 0; i < candidateArgs.size(); i++) {
            if (chosenArgs >= 0 && i != chosenArgs) {
                continue;
            }
            try {
                ClipData clip = (ClipData) getPrimaryClip.invoke(clipboardIface, candidateArgs.get(i));
                String text = extract(clip, diag);
                if (text != null && text.length() > 0) {
                    chosenArgs = i;
                    return text;
                }
                lastProblem = diag[0];
            } catch (IllegalArgumentException badArgs) {
                lastProblem = "参数类型不匹配: " + badArgs.getMessage();
            } catch (InvocationTargetException wrapped) {
                Throwable cause = unwrap(wrapped);
                lastProblem = "异常 " + cause.getClass().getName() + ": " + cause.getMessage();
            } catch (Throwable other) {
                lastProblem = "调用失败 " + other.getClass().getName() + ": " + other.getMessage();
            }
        }
        diag[0] = lastProblem;
        return null;
    }

    private static String extract(ClipData clip, String[] diag) {
        if (clip == null) {
            diag[0] = "clip=null（剪贴板为空，或被系统静默拦下）";
            return null;
        }
        if (clip.getItemCount() <= 0) {
            diag[0] = "itemCount=0";
            return null;
        }
        ClipData.Item item = clip.getItemAt(0);
        if (item.getText() != null) {
            return item.getText().toString();
        }
        if (item.getHtmlText() != null) {
            return item.getHtmlText();
        }
        if (item.getUri() != null) {
            diag[0] = "clip 只有 URI: " + item.getUri();
            return null;
        }
        diag[0] = "clip 没有文本 mime="
                + (clip.getDescription() == null ? "?" : clip.getDescription().toString());
        return null;
    }

    private static void emit(PrintStream out, String text) {
        String encoded = Base64.encodeToString(
                text.getBytes(java.nio.charset.Charset.forName("UTF-8")), Base64.NO_WRAP);
        out.println("LPCLIP " + encoded);
        out.flush();
    }

    private static String describeMethod() {
        StringBuilder builder = new StringBuilder("getPrimaryClip(");
        Class<?>[] types = getPrimaryClip.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                builder.append(", ");
            }
            builder.append(types[i].getSimpleName());
        }
        return builder.append(")").toString();
    }

    private static Throwable unwrap(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) {
            return t.getCause();
        }
        return t;
    }
}
