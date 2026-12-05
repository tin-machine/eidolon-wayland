package io.github.tinmachine.eidolon.termux;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Looper;
import android.os.Process;

/** Optional app_process entry point. Only the Termux main process's last exit is reported. */
public final class TermuxExitHistory {
    public static void main(String[] args) {
        try {
            // app_process supplies no Application. Context bootstrap is OS-dependent.
            Looper.prepareMainLooper();
            Class<?> type = Class.forName("android.app.ActivityThread");
            Object thread = type.getMethod("systemMain").invoke(null);
            Context base = (Context) type.getMethod("getSystemContext").invoke(thread);
            Context termux = base.createPackageContext("com.termux", 0);
            if (termux.getApplicationInfo().uid != Process.myUid()) return;
            ActivityManager manager = termux.getSystemService(ActivityManager.class);
            for (ApplicationExitInfo exit : manager.getHistoricalProcessExitReasons("com.termux", 0, 16)) {
                if ("com.termux".equals(exit.getProcessName())) {
                    System.out.println("eidolon-termux-exit-v1 " + exit.getTimestamp() + " " + exit.getReason());
                    return;
                }
            }
        } catch (ReflectiveOperationException | android.content.pm.PackageManager.NameNotFoundException
                 | RuntimeException | LinkageError unavailable) {
            // History is best effort. The caller always keeps the original helper status.
        }
    }
}
