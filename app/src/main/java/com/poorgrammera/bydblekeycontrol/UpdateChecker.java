package com.poorgrammera.bydblekeycontrol;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DownloadManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Environment;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Checks the configured GitHub Releases page and installs a matching, signed update APK. */
public final class UpdateChecker {
    private static final String TAG = "UpdateChecker";
    private static final String PREFS = "app_update";
    private static final String PENDING_APK = "pending_apk";

    private UpdateChecker() { }

    public static void check(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        String repo = activity.getString(R.string.update_repo).trim();
        if (!repo.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) {
            Log.w(TAG, "GitHub repository is not configured correctly");
            return;
        }

        new Thread(() -> {
            try {
                JSONObject release = new JSONObject(httpGet(
                        "https://api.github.com/repos/" + repo + "/releases/latest"));
                String tag = release.optString("tag_name", "").trim();
                String remoteVersion = tag.replaceFirst("(?i)^v", "");
                String localVersion = currentVersionName(activity);
                if (remoteVersion.isEmpty() || compareVersions(remoteVersion, localVersion) <= 0) return;

                String apkUrl = null;
                JSONArray assets = release.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject asset = assets.optJSONObject(i);
                        if (asset == null) continue;
                        String name = asset.optString("name", "");
                        String candidate = asset.optString("browser_download_url", "");
                        if (name.toLowerCase(Locale.ROOT).endsWith(".apk")
                                && candidate.startsWith("https://github.com/")) {
                            apkUrl = candidate;
                            break;
                        }
                    }
                }
                if (apkUrl == null) {
                    Log.w(TAG, "Latest GitHub release has no APK asset");
                    return;
                }
                String finalApkUrl = apkUrl;
                activity.runOnUiThread(() -> {
                    if (!activity.isFinishing() && !activity.isDestroyed()) {
                        showUpdateDialog(activity, remoteVersion, finalApkUrl);
                    }
                });
            } catch (Exception e) {
                Log.w(TAG, "Update check failed: " + e.getMessage());
            }
        }, "app-update-check").start();
    }

    /** Call from the dashboard Activity's onResume to finish installation after settings permission. */
    public static void resumePendingInstall(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (android.os.Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) return;
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String name = prefs.getString(PENDING_APK, null);
        if (name == null) return;
        prefs.edit().remove(PENDING_APK).apply();
        File dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir != null) promptInstall(activity, new File(dir, name));
    }

    private static String currentVersionName(Context context) throws PackageManager.NameNotFoundException {
        PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
        return info.versionName == null ? "0" : info.versionName;
    }

    private static int compareVersions(String left, String right) {
        String[] a = left.split("[.+-]");
        String[] b = right.split("[.+-]");
        int count = Math.max(a.length, b.length);
        for (int i = 0; i < count; i++) {
            long av = i < a.length ? leadingNumber(a[i]) : 0;
            long bv = i < b.length ? leadingNumber(b[i]) : 0;
            if (av != bv) return Long.compare(av, bv);
        }
        return 0;
    }

    private static long leadingNumber(String value) {
        int end = 0;
        while (end < value.length() && Character.isDigit(value.charAt(end))) end++;
        if (end == 0) return 0;
        try { return Long.parseLong(value.substring(0, end)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static void showUpdateDialog(Activity activity, String newVersion, String apkUrl) {
        new AlertDialog.Builder(activity)
                .setTitle(R.string.update_available_title)
                .setMessage(activity.getString(R.string.update_available_message, newVersion))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.update_button,
                        (dialog, which) -> downloadAndInstall(activity, apkUrl, newVersion))
                .show();
    }

    private static void downloadAndInstall(Activity activity, String apkUrl, String newVersion) {
        File dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null || (!dir.exists() && !dir.mkdirs())) {
            Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show();
            return;
        }
        String safeVersion = newVersion.replaceAll("[^A-Za-z0-9._-]", "_");
        String fileName = "sealion-update-" + safeVersion + ".apk";
        File destination = new File(dir, fileName);
        if (destination.exists() && !destination.delete()) {
            Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show();
            return;
        }

        DownloadManager manager = (DownloadManager) activity.getSystemService(Context.DOWNLOAD_SERVICE);
        if (manager == null) {
            Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(activity, R.string.update_downloading, Toast.LENGTH_SHORT).show();
        Context appContext = activity.getApplicationContext();
        long[] expectedId = {-1L};
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (expectedId[0] < 0 || intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) != expectedId[0]) return;
                try { appContext.unregisterReceiver(this); } catch (IllegalArgumentException ignored) { }
                DownloadManager.Query query = new DownloadManager.Query().setFilterById(expectedId[0]);
                try (android.database.Cursor cursor = manager.query(query)) {
                    if (cursor == null || !cursor.moveToFirst()
                            || cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) != DownloadManager.STATUS_SUCCESSFUL) {
                        Toast.makeText(appContext, R.string.update_download_failed, Toast.LENGTH_LONG).show();
                        return;
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Could not verify download status", e);
                    Toast.makeText(appContext, R.string.update_download_failed, Toast.LENGTH_LONG).show();
                    return;
                }
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (!isTrustedUpdateApk(activity, destination)) {
                    Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show();
                    Log.e(TAG, "Downloaded APK package or signing certificate did not match installed app");
                    return;
                }
                promptInstall(activity, destination);
            }
        };
        ContextCompat.registerReceiver(appContext, receiver,
                new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE), ContextCompat.RECEIVER_EXPORTED);
        try {
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(apkUrl))
                    .setTitle(activity.getString(R.string.app_name))
                    .setDescription(activity.getString(R.string.update_downloading))
                    .setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, fileName)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            expectedId[0] = manager.enqueue(request);
        } catch (Exception e) {
            try { appContext.unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) { }
            Log.e(TAG, "Could not enqueue update download", e);
            Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show();
        }
    }

    private static boolean isTrustedUpdateApk(Context context, File apkFile) {
        if (!apkFile.isFile() || apkFile.length() < 100_000L) return false;
        PackageManager pm = context.getPackageManager();
        try {
            PackageInfo installed = pm.getPackageInfo(context.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            PackageInfo candidate = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
            if (candidate == null || !context.getPackageName().equals(candidate.packageName)) return false;
            if (candidate.getLongVersionCode() <= installed.getLongVersionCode()) return false;
            if (installed.signingInfo == null || candidate.signingInfo == null) return false;
            return sameSigners(installed.signingInfo.getApkContentsSigners(), candidate.signingInfo.getApkContentsSigners());
        } catch (Exception e) {
            Log.e(TAG, "APK validation failed", e);
            return false;
        }
    }

    private static boolean sameSigners(Signature[] a, Signature[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return false;
        List<String> left = new ArrayList<>();
        List<String> right = new ArrayList<>();
        for (Signature signature : a) left.add(signature.toCharsString());
        for (Signature signature : b) right.add(signature.toCharsString());
        Collections.sort(left);
        Collections.sort(right);
        return left.equals(right);
    }

    private static void promptInstall(Activity activity, File apkFile) {
        if (!apkFile.isFile()) {
            Toast.makeText(activity, R.string.update_download_failed, Toast.LENGTH_LONG).show();
            return;
        }
        if (android.os.Build.VERSION.SDK_INT >= 26 && !activity.getPackageManager().canRequestPackageInstalls()) {
            activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString(PENDING_APK, apkFile.getName()).apply();
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.update_install_permission_title)
                    .setMessage(R.string.update_install_permission_message)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.update_settings_button, (dialog, which) -> {
                        Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + activity.getPackageName()));
                        activity.startActivity(settings);
                    }).show();
            return;
        }
        Uri apkUri = FileProvider.getUriForFile(activity,
                activity.getPackageName() + ".fileprovider", apkFile);
        Intent install = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(apkUri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        activity.startActivity(install);
    }

    private static String httpGet(String urlString) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(urlString).openConnection();
        connection.setRequestProperty("User-Agent", "sealion7key-update-checker");
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setConnectTimeout(8000);
        connection.setReadTimeout(8000);
        try {
            int code = connection.getResponseCode();
            InputStream stream = code >= 200 && code < 300 ? connection.getInputStream() : connection.getErrorStream();
            StringBuilder result = new StringBuilder();
            if (stream != null) {
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, "UTF-8"))) {
                    String line;
                    while ((line = reader.readLine()) != null) result.append(line);
                }
            }
            if (code < 200 || code >= 300) throw new IllegalStateException("GitHub HTTP " + code);
            return result.toString();
        } finally {
            connection.disconnect();
        }
    }
}
