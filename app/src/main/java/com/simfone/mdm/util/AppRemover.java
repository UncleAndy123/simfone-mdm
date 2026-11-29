/*
 * SimFone MDM
 * Licensed under the Apache License, Version 2.0.
 */

package com.simfone.mdm.util;

import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.simfone.mdm.Const;
import com.simfone.mdm.policy.PolicyLedger;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Uninstalls an app completely and verifies that it is gone.
 *
 * Before uninstalling it clears everything that would make the uninstall fail or be skipped:
 * hidden (Android reports hidden apps as "not installed"), suspended, uninstall-blocked.
 * It then waits for the package installer's result and checks the package manager again.
 * Every outcome is reported to the server log.
 *
 * Must be called from a background thread. The caller is responsible for lifting
 * no_uninstall_apps (PolicyEnforcer.beginInstallWindow) around the call.
 */
public class AppRemover {
    private static final String TAG = Const.LOG_TAG;
    private static final String ACTION_RESULT = "com.simfone.mdm.UNINSTALL_RESULT";
    private static final long TIMEOUT_SEC = 90;

    public enum Result { REMOVED, NOT_INSTALLED, SYSTEM_APP, FAILED }

    public static Result uninstallAndVerify(Context context, String pkg) {
        Context app = context.getApplicationContext();
        if (pkg == null || pkg.isEmpty() || pkg.equals(app.getPackageName())) {
            return Result.FAILED;
        }
        PackageManager pm = app.getPackageManager();
        DevicePolicyManager dpm = (DevicePolicyManager) app.getSystemService(Context.DEVICE_POLICY_SERVICE);
        ComponentName admin = LegacyUtils.getAdminComponentName(app);
        boolean owner = dpm != null && dpm.isDeviceOwnerApp(app.getPackageName());

        PackageInfo info = installedInfo(pm, pkg);
        if (info == null) {
            RemoteLogger.log(app, Const.LOG_INFO, "Uninstall " + pkg + ": not installed");
            forgetPolicies(app, pkg);
            return Result.NOT_INSTALLED;
        }
        boolean system = (info.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        boolean updatedSystem = (info.applicationInfo.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
        if (system && !updatedSystem) {
            RemoteLogger.log(app, Const.LOG_WARN, "Uninstall " + pkg
                    + ": preinstalled system app, an app cannot uninstall it - it is hidden instead"
                    + " (remove it for good with ADB: pm uninstall -k --user 0 " + pkg + ")");
            return Result.SYSTEM_APP;
        }

        // Clear everything that blocks or hides the app
        if (owner) {
            try {
                if (dpm.isUninstallBlocked(admin, pkg)) {
                    RemoteLogger.log(app, Const.LOG_WARN, "Uninstall " + pkg
                            + ": was uninstall-blocked (protected_packages?), unblocking for removal");
                    dpm.setUninstallBlocked(admin, pkg, false);
                }
            } catch (Exception e) {
                Log.w(TAG, "unblock " + pkg, e);
            }
            try {
                if (dpm.isApplicationHidden(admin, pkg)) dpm.setApplicationHidden(admin, pkg, false);
            } catch (Exception e) {
                Log.w(TAG, "unhide " + pkg, e);
            }
            try {
                dpm.setPackagesSuspended(admin, new String[]{pkg}, false);
            } catch (Exception e) {
                Log.w(TAG, "unsuspend " + pkg, e);
            }
        }

        // Uninstall and wait for the installer's verdict
        final int[] status = {Integer.MIN_VALUE};
        final String[] message = {null};
        CountDownLatch done = new CountDownLatch(1);
        String action = ACTION_RESULT + "." + pkg;
        HandlerThread thread = new HandlerThread("uninstall-" + pkg);
        thread.start();
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                int s = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                if (s == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    message[0] = "the system asked for user confirmation (not Device Owner?)";
                }
                status[0] = s;
                if (message[0] == null) message[0] = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                done.countDown();
            }
        };
        try {
            ContextCompat.registerReceiver(app, receiver, new IntentFilter(action), null,
                    new Handler(thread.getLooper()), ContextCompat.RECEIVER_NOT_EXPORTED);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pi = PendingIntent.getBroadcast(app, pkg.hashCode(),
                    new Intent(action).setPackage(app.getPackageName()), flags);
            pm.getPackageInstaller().uninstall(pkg, pi.getIntentSender());
            if (!done.await(TIMEOUT_SEC, TimeUnit.SECONDS)) {
                message[0] = "no answer from the package installer within " + TIMEOUT_SEC + " s";
            }
        } catch (Exception e) {
            message[0] = e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            try {
                app.unregisterReceiver(receiver);
            } catch (Exception ignored) {
            }
            thread.quitSafely();
        }

        // Verify with the package manager, whatever the installer said
        PackageInfo after = null;
        for (int i = 0; i < 10; i++) {
            after = installedInfo(pm, pkg);
            if (after == null) break;
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
            }
        }
        if (after == null) {
            forgetPolicies(app, pkg);
            RemoteLogger.log(app, Const.LOG_INFO, "Uninstall " + pkg + ": removed and verified");
            return Result.REMOVED;
        }
        if (updatedSystem && (after.applicationInfo.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) {
            RemoteLogger.log(app, Const.LOG_WARN, "Uninstall " + pkg
                    + ": system app updates removed, factory version remains and is hidden instead");
            return Result.SYSTEM_APP;
        }
        RemoteLogger.log(app, Const.LOG_ERROR, "Uninstall " + pkg + " FAILED: still installed"
                + (status[0] != Integer.MIN_VALUE ? " (status " + InstallUtils.getPackageInstallerStatusMessage(status[0]) + ")" : "")
                + (message[0] != null ? ": " + message[0] : ""));
        return Result.FAILED;
    }

    /** Installed for this user (hidden apps included), or null. */
    public static PackageInfo installedInfo(PackageManager pm, String pkg) {
        try {
            PackageInfo info = pm.getPackageInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES);
            if (info.applicationInfo == null || (info.applicationInfo.flags & ApplicationInfo.FLAG_INSTALLED) == 0) {
                return null;
            }
            return info;
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private static void forgetPolicies(Context app, String pkg) {
        PolicyLedger ledger = PolicyLedger.get(app);
        ledger.remove(PolicyLedger.HIDDEN, pkg);
        ledger.remove(PolicyLedger.SUSPENDED, pkg);
        ledger.remove(PolicyLedger.UNINSTALL_BLOCKED, pkg);
    }
}
