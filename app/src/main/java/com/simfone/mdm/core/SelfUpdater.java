/*
 * SimFone MDM
 * Licensed under the Apache License, Version 2.0.
 */

package com.simfone.mdm.core;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.simfone.mdm.BuildConfig;
import com.simfone.mdm.Const;
import com.simfone.mdm.helper.SettingsHelper;
import com.simfone.mdm.policy.PolicyEnforcer;
import com.simfone.mdm.policy.ReleaseManager;
import com.simfone.mdm.util.RemoteLogger;
import com.simfone.mdm.util.Utils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * In-app MDM updater: installs newer SimFone releases from GitHub Releases.
 *
 * com.simfone.mdm application setting "self_update":
 *   (unset) / "release"  - latest full release only (default)
 *   "prerelease"         - newest release including pre-releases (test configurations)
 *   "off"                - disabled (e.g. if updates are pushed through the Headwind config)
 *
 * Safety: the APK must match the release's SHA256SUMS, be com.simfone.mdm, have a higher
 * versionCode and be signed with the same certificate (Android enforces this too).
 * Runs once a day on any network, and from the setup screen ("Check for MDM update").
 */
public class SelfUpdater {
    private static final String TAG = Const.LOG_TAG;
    public static final String SETTING = "self_update";
    private static final String WORK = "simfone_self_update";
    private static final long MAX_APK = 50L * 1024 * 1024;

    public static void schedule(Context context) {
        Constraints c = new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build();
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(UpdateWorker.class, 24, TimeUnit.HOURS)
                        .setConstraints(c).build());
    }

    public static class UpdateWorker extends Worker {
        public UpdateWorker(@NonNull Context context, @NonNull WorkerParameters params) {
            super(context, params);
        }

        @NonNull
        @Override
        public Result doWork() {
            try {
                checkAndInstall(getApplicationContext(), false);
            } catch (Exception e) {
                Log.w(TAG, "Self-update check failed", e);
            }
            return Result.success();
        }
    }

    /**
     * @param manual true when started from the setup screen (runs even if the setting is "off")
     * @return a short human-readable result
     */
    public static String checkAndInstall(Context context, boolean manual) throws Exception {
        Context app = context.getApplicationContext();
        if (ReleaseManager.isParkedOrReleased(app)) return "inactive (parked or released)";
        if (!Utils.isDeviceOwner(app)) return "not Device Owner";
        String mode = SettingsHelper.getInstance(app).getAppPreference(app.getPackageName(), SETTING);
        mode = mode == null ? "release" : mode.trim().toLowerCase(Locale.US);
        if ("off".equals(mode) && !manual) return "disabled (self_update=off)";
        boolean pre = "prerelease".equals(mode);

        // 1. Find the newest release
        String api = "https://api.github.com/repos/" + BuildConfig.UPDATE_REPO + "/releases"
                + (pre ? "?per_page=10" : "/latest");
        String json = new String(fetch(api, 1024 * 1024), "UTF-8");
        JSONObject release = null;
        if (pre) {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject r = arr.getJSONObject(i);
                if (!r.optBoolean("draft")) { release = r; break; }
            }
        } else {
            release = new JSONObject(json);
        }
        if (release == null) return "no release found";
        String tag = release.optString("tag_name");
        String apkUrl = null, sumsUrl = null, apkName = null;
        JSONArray assets = release.optJSONArray("assets");
        for (int i = 0; assets != null && i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            String name = a.optString("name");
            if (name.endsWith(".apk") && name.startsWith("simfone-mdm-")) { apkUrl = a.optString("browser_download_url"); apkName = name; }
            if (name.equals("SHA256SUMS")) sumsUrl = a.optString("browser_download_url");
        }
        if (apkUrl == null || sumsUrl == null) return tag + ": no APK/SHA256SUMS in the release";

        // Cheap check first: versionCode is in the release body ("versionCode N")
        long current = currentVersionCode(app);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("versionCode (\\d+)").matcher(release.optString("body"));
        if (m.find() && Long.parseLong(m.group(1)) <= current) {
            return "up to date (" + BuildConfig.VERSION_NAME + ", latest " + tag + ")";
        }

        // 2. Download and verify the checksum
        String sums = new String(fetch(sumsUrl, 64 * 1024), "UTF-8");
        String expected = null;
        for (String line : sums.split("\n")) {
            String[] p = line.trim().split("\\s+");
            if (p.length == 2 && p[1].replace("*", "").equals(apkName)) expected = p[0].toLowerCase(Locale.US);
        }
        if (expected == null) return tag + ": APK not listed in SHA256SUMS";
        File apk = new File(app.getCacheDir(), "simfone-update.apk");
        download(apkUrl, apk);
        String actual = sha256(apk);
        if (!expected.equals(actual)) {
            apk.delete();
            RemoteLogger.log(app, Const.LOG_ERROR, "Self-update " + tag + " rejected: checksum mismatch");
            return tag + ": checksum mismatch, rejected";
        }

        // 3. Package, version and signer checks
        PackageManager pm = app.getPackageManager();
        PackageInfo apkInfo = pm.getPackageArchiveInfo(apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
        if (apkInfo == null || !app.getPackageName().equals(apkInfo.packageName)) {
            apk.delete();
            return tag + ": not a SimFone APK, rejected";
        }
        if (apkInfo.versionCode <= current) {
            apk.delete();
            return "up to date (" + BuildConfig.VERSION_NAME + ", latest " + tag + ")";
        }
        //noinspection deprecation
        Signature[] mine = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
        if (apkInfo.signatures == null || !Arrays.equals(mine, apkInfo.signatures)) {
            apk.delete();
            RemoteLogger.log(app, Const.LOG_ERROR, "Self-update " + tag + " rejected: different signing key");
            return tag + ": signed with a different key, rejected";
        }

        // 4. Install silently (no_install_apps lifted only for this; boot/watchdog re-lock)
        RemoteLogger.log(app, Const.LOG_INFO, "Self-update: installing " + tag + " over " + BuildConfig.VERSION_NAME);
        RemoteLogger.sendLogsToServer(app);
        PolicyEnforcer.beginInstallWindow(app);
        String error;
        try {
            error = install(app, apk);  // on success the process is replaced and normally never returns
        } finally {
            PolicyEnforcer.endInstallWindow(app);
            apk.delete();
        }
        if (error != null) {
            RemoteLogger.log(app, Const.LOG_ERROR, "Self-update " + tag + " failed: " + error);
            return tag + ": install failed: " + error;
        }
        return tag + ": installed";
    }

    private static String install(Context app, File apk) throws Exception {
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id);
             InputStream in = new FileInputStream(apk);
             OutputStream out = session.openWrite("simfone", 0, apk.length())) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            session.fsync(out);
            out.close();

            final String[] result = {"no answer from the package installer"};
            CountDownLatch done = new CountDownLatch(1);
            String action = "com.simfone.mdm.SELF_UPDATE_RESULT";
            HandlerThread t = new HandlerThread("self-update");
            t.start();
            BroadcastReceiver r = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    int s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                    result[0] = s == PackageInstaller.STATUS_SUCCESS ? null
                            : "status " + s + ": " + i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                    done.countDown();
                }
            };
            ContextCompat.registerReceiver(app, r, new IntentFilter(action), null,
                    new Handler(t.getLooper()), ContextCompat.RECEIVER_NOT_EXPORTED);
            try {
                int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                PendingIntent pi = PendingIntent.getBroadcast(app, 7463,
                        new Intent(action).setPackage(app.getPackageName()), flags);
                session.commit(pi.getIntentSender());
                done.await(120, TimeUnit.SECONDS);
            } finally {
                try { app.unregisterReceiver(r); } catch (Exception ignored) { }
                t.quitSafely();
            }
            return result[0];
        }
    }

    private static long currentVersionCode(Context app) throws Exception {
        //noinspection deprecation
        return app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionCode;
    }

    private static HttpURLConnection open(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("Accept", "application/vnd.github+json, application/octet-stream");
        c.setRequestProperty("User-Agent", "SimFone-MDM/" + BuildConfig.VERSION_NAME);
        if (c.getResponseCode() != 200) {
            int code = c.getResponseCode();
            c.disconnect();
            throw new Exception("HTTP " + code + " for " + url);
        }
        return c;
    }

    private static byte[] fetch(String url, int max) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) throw new Exception("response too large");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static void download(String url, File to) throws Exception {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[65536];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_APK) throw new Exception("APK too large");
                out.write(buf, 0, n);
            }
        } finally {
            c.disconnect();
        }
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }
}
