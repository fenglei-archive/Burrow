package org.securechat.mobile;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.torproject.jni.TorService;

import java.io.File;

/** 开机或应用升级后，自动恢复上一次保存的 Burrow 节点会话。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        try {
            if (intent == null) return;
            String action = intent.getAction();
            if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                    && !"android.intent.action.QUICKBOOT_POWERON".equals(action)
                    && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
            File role = new File(context.getFilesDir(), "group_role.json");
            if (!role.exists()) return;
            try {
                Intent svc = new Intent(context, TorService.class);
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(svc);
                } else {
                    context.startService(svc);
                }
            } catch (Throwable ignored) {}
            GroupController controller = GroupController.getInstance(context, null);
            if (!controller.isSessionAlive()) controller.resumeIfSaved();
            Updater.startPeriodic(context);
            Diag.log(context, "BootReceiver resumed saved session");
        } catch (Throwable e) {
            Diag.log(context, "BootReceiver failed: " + e);
        }
    }
}
