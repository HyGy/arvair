package app.organicmaps.arvair;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.ConnectivityManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.util.Log;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import app.organicmaps.BuildConfig;
import app.organicmaps.R;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * In-app update check + install for ARVAIR (self-distributed, not via a store).
 *
 * <p>A small {@code update.json} manifest is published in the root of the public repo.
 * Codeberg is the primary source; GitHub (mirror) is the fallback if Codeberg is
 * unreachable or returns garbage. The manifest lists the APK download URLs in order of
 * preference (normally Codeberg Release asset first, GitHub Release asset second).
 *
 * <p>Safety: HTTPS only for the real sources, the downloaded APK must match the
 * manifest's SHA-256, AND must be signed with the same certificate as the running app
 * (Android would refuse the update anyway, this just gives a clean error early).
 *
 * <p>Manifest format (schema 1):
 * <pre>
 * {
 *   "schema": 1,
 *   "packageName": "app.arvair",
 *   "versionCode": 26113001,
 *   "versionName": "2026.11.30-1",
 *   "abi": "arm64-v8a",
 *   "sizeBytes": 46000000,
 *   "sha256": "...",
 *   "apk": ["https://codeberg.org/...apk", "https://github.com/...apk"],
 *   "changelog": {"en": "...", "hu": "..."}
 * }
 * </pre>
 *
 * <p>Debug builds ({@code app.arvair.debug}) never check the real sources; for testing,
 * a manifest URL can be set via adb (see {@link MotoDebugBridge}).
 */
public final class ArvairUpdater {

    private static final String TAG = "ArvairUpdater";

    static final String[] MANIFEST_URLS = {
        "https://codeberg.org/hygy/arvair/raw/branch/main/update.json",
        "https://raw.githubusercontent.com/HyGy/arvair/main/update.json",
    };

    private static final String PREFS = "arvair_update";
    private static final String KEY_AUTO = "auto_check";
    private static final String KEY_LAST_CHECK = "last_check_ms";
    private static final String KEY_SKIPPED = "skipped_version_code";
    static final String KEY_DEBUG_URL = "debug_manifest_url";

    private static final long CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_MANIFEST_BYTES = 256 * 1024;

    private static final String ACTION_INSTALL_STATUS = "app.organicmaps.arvair.UPDATE_INSTALL_STATUS";

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean sBusy = new AtomicBoolean(false);

    private ArvairUpdater() { }

    public static final class UpdateInfo {
        int versionCode;
        String versionName;
        String sha256;
        long sizeBytes;
        String abi;
        final List<String> apkUrls = new ArrayList<>();
        String changelog;
        String source;
    }

    // ---------------------------------------------------------------- settings

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isAutoCheckEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_AUTO, true);
    }

    public static void setAutoCheckEnabled(Context ctx, boolean enabled) {
        prefs(ctx).edit().putBoolean(KEY_AUTO, enabled).apply();
    }

    static void setDebugManifestUrl(Context ctx, @Nullable String url) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (url == null || url.isEmpty()) e.remove(KEY_DEBUG_URL);
        else e.putString(KEY_DEBUG_URL, url);
        // A new test source should be checked right away, not 24 h later.
        e.remove(KEY_LAST_CHECK).remove(KEY_SKIPPED).apply();
    }

    @Nullable
    private static String debugManifestUrl(Context ctx) {
        return BuildConfig.DEBUG ? prefs(ctx).getString(KEY_DEBUG_URL, null) : null;
    }

    /** Release builds of app.arvair always; debug builds only with an adb-set test URL. */
    public static boolean isSupported(Context ctx) {
        if (BuildConfig.DEBUG) return debugManifestUrl(ctx) != null;
        return "app.arvair".equals(ctx.getPackageName());
    }

    public static String installedVersion() {
        return BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")";
    }

    // ------------------------------------------------------------------ checks

    /** Called from the map screen's onResume: at most once a day, silently. */
    public static void maybeAutoCheck(@NonNull Activity activity) {
        final Context app = activity.getApplicationContext();
        if (!isSupported(app) || !isAutoCheckEnabled(app)) return;
        // Never bother the rider while streaming to the dashboard (the phone is on the
        // dashboard's WiFi Direct link then anyway, usually without internet).
        if (MotoStreamService.isRunning()) return;
        long last = prefs(app).getLong(KEY_LAST_CHECK, 0);
        long now = System.currentTimeMillis();
        if (now - last < CHECK_INTERVAL_MS && now >= last) return;
        if (!sBusy.compareAndSet(false, true)) return;
        EXEC.execute(() -> {
            try {
                cleanupDownloads(app);
                UpdateInfo info = fetchManifest(app);
                prefs(app).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
                boolean newer = isNewer(info);
                int skipped = prefs(app).getInt(KEY_SKIPPED, 0);
                AppLog.add("Update check (" + info.source + "): latest " + info.versionName
                    + " (" + info.versionCode + "), installed " + installedVersion()
                    + (newer ? (info.versionCode == skipped ? " - skipped by user" : " - NEW") : " - up to date"));
                if (newer && info.versionCode != skipped) {
                    MAIN.post(() -> {
                        if (isUsable(activity) && !MotoStreamService.isRunning())
                            showUpdateDialog(activity, info, true);
                    });
                }
            } catch (Exception e) {
                // Not saving KEY_LAST_CHECK: next app start tries again.
                AppLog.add("Update check failed: " + e.getMessage());
            } finally {
                sBusy.set(false);
            }
        });
    }

    /** "Check now" button: always checks, reports the result with a toast. */
    public static void checkNow(@NonNull Activity activity) {
        final Context app = activity.getApplicationContext();
        if (!isSupported(app)) {
            toast(app, app.getString(R.string.arvair_update_not_supported));
            return;
        }
        if (!sBusy.compareAndSet(false, true)) return;
        toast(app, app.getString(R.string.arvair_update_checking));
        EXEC.execute(() -> {
            try {
                cleanupDownloads(app);
                UpdateInfo info = fetchManifest(app);
                prefs(app).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
                AppLog.add("Manual update check (" + info.source + "): latest " + info.versionName
                    + " (" + info.versionCode + "), installed " + installedVersion());
                MAIN.post(() -> {
                    if (isNewer(info)) {
                        if (isUsable(activity)) showUpdateDialog(activity, info, false);
                    } else {
                        toast(app, app.getString(R.string.arvair_update_up_to_date, BuildConfig.VERSION_NAME));
                    }
                });
            } catch (Exception e) {
                AppLog.add("Manual update check failed: " + e.getMessage());
                MAIN.post(() -> toast(app, app.getString(R.string.arvair_update_check_failed)));
            } finally {
                sBusy.set(false);
            }
        });
    }

    private static boolean isNewer(UpdateInfo info) {
        return info.versionCode > BuildConfig.VERSION_CODE;
    }

    private static boolean isUsable(Activity a) {
        return !a.isFinishing() && !a.isDestroyed();
    }

    /** Tries the sources in order (Codeberg, then GitHub); throws if all fail. */
    private static UpdateInfo fetchManifest(Context ctx) throws IOException {
        String debugUrl = debugManifestUrl(ctx);
        String[] urls = debugUrl != null ? new String[] {debugUrl} : MANIFEST_URLS;
        StringBuilder errors = new StringBuilder();
        for (String url : urls) {
            try {
                String body = new String(httpGet(url, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8);
                UpdateInfo info = parseManifest(ctx, body);
                info.source = new URL(url).getHost();
                return info;
            } catch (Exception e) {
                Log.w(TAG, "Manifest from " + url + " failed", e);
                if (errors.length() > 0) errors.append("; ");
                errors.append(hostOf(url)).append(": ").append(e.getClass().getSimpleName())
                      .append(' ').append(e.getMessage());
            }
        }
        throw new IOException(errors.toString());
    }

    private static UpdateInfo parseManifest(Context ctx, String body) throws Exception {
        JSONObject o = new JSONObject(body);
        if (o.optInt("schema", 0) != 1) throw new IOException("unknown manifest schema");
        // Debug test builds have a different package name than the real manifest.
        if (!BuildConfig.DEBUG && !ctx.getPackageName().equals(o.getString("packageName")))
            throw new IOException("manifest is for another package: " + o.optString("packageName"));
        UpdateInfo info = new UpdateInfo();
        info.versionCode = o.getInt("versionCode");
        info.versionName = o.getString("versionName");
        info.sha256 = o.getString("sha256").toLowerCase(Locale.ROOT);
        if (!info.sha256.matches("[0-9a-f]{64}")) throw new IOException("bad sha256 in manifest");
        info.sizeBytes = o.optLong("sizeBytes", 0);
        info.abi = o.optString("abi", "");
        JSONArray apks = o.getJSONArray("apk");
        for (int i = 0; i < apks.length(); i++) info.apkUrls.add(apks.getString(i));
        if (info.apkUrls.isEmpty()) throw new IOException("no APK URL in manifest");
        if (!info.abi.isEmpty() && !Arrays.asList(Build.SUPPORTED_ABIS).contains(info.abi))
            throw new IOException("APK is for " + info.abi + ", this phone supports "
                + Arrays.toString(Build.SUPPORTED_ABIS));
        JSONObject cl = o.optJSONObject("changelog");
        if (cl != null) {
            String lang = Locale.getDefault().getLanguage();
            info.changelog = cl.optString(lang, cl.optString("en", ""));
        }
        return info;
    }

    // ------------------------------------------------------------------ dialog

    private static void showUpdateDialog(Activity activity, UpdateInfo info, boolean automatic) {
        String size = info.sizeBytes > 0 ? Formatter.formatShortFileSize(activity, info.sizeBytes) : "?";
        String changelog = info.changelog == null ? "" : info.changelog.trim();
        MaterialAlertDialogBuilder b = new MaterialAlertDialogBuilder(activity, R.style.MwmTheme_AlertDialog)
            .setTitle(activity.getString(R.string.arvair_update_available_title, info.versionName))
            .setMessage(activity.getString(R.string.arvair_update_available_message,
                BuildConfig.VERSION_NAME, size, changelog).trim())
            .setPositiveButton(R.string.arvair_update_download_install, (d, w) -> confirmNetworkAndDownload(activity, info))
            .setNegativeButton(R.string.arvair_update_later, null);
        if (automatic) {
            b.setNeutralButton(R.string.arvair_update_skip, (d, w) ->
                prefs(activity).edit().putInt(KEY_SKIPPED, info.versionCode).apply());
        }
        b.show();
    }

    private static void confirmNetworkAndDownload(Activity activity, UpdateInfo info) {
        ConnectivityManager cm = activity.getSystemService(ConnectivityManager.class);
        if (cm != null && cm.isActiveNetworkMetered()) {
            String size = info.sizeBytes > 0 ? Formatter.formatShortFileSize(activity, info.sizeBytes) : "?";
            new MaterialAlertDialogBuilder(activity, R.style.MwmTheme_AlertDialog)
                .setTitle(R.string.arvair_update_metered_title)
                .setMessage(activity.getString(R.string.arvair_update_metered_message, size))
                .setPositiveButton(R.string.arvair_update_metered_confirm, (d, w) -> download(activity, info))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
        } else {
            download(activity, info);
        }
    }

    // ---------------------------------------------------------------- download

    private static void download(Activity activity, UpdateInfo info) {
        final Context app = activity.getApplicationContext();
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        final ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setIndeterminate(info.sizeBytes <= 0);
        LinearLayout box = new LinearLayout(activity);
        int pad = (int) (24 * activity.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT));
        final AlertDialog dlg = new MaterialAlertDialogBuilder(activity, R.style.MwmTheme_AlertDialog)
            .setTitle(R.string.arvair_update_downloading)
            .setView(box)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel, (d, w) -> cancelled.set(true))
            .show();

        EXEC.execute(() -> {
            File apk = null;
            String error = null;
            boolean badFile = false;
            for (String url : info.apkUrls) {
                if (cancelled.get()) break;
                try {
                    apk = downloadVerified(app, url, info, cancelled, (done) -> {
                        if (info.sizeBytes > 0)
                            MAIN.post(() -> bar.setProgress((int) (1000L * done / info.sizeBytes)));
                    });
                    AppLog.add("Update APK downloaded from " + hostOf(url) + ", SHA-256 OK");
                    break;
                } catch (SecurityException e) {
                    badFile = true;
                    error = e.getMessage();
                    AppLog.add("Update APK from " + hostOf(url) + " REJECTED: " + e.getMessage());
                } catch (Exception e) {
                    error = e.getMessage();
                    AppLog.add("Update APK download from " + hostOf(url) + " failed: " + e.getMessage());
                }
            }
            final File result = apk;
            final boolean rejected = badFile;
            MAIN.post(() -> {
                if (dlg.isShowing()) {
                    try { dlg.dismiss(); } catch (Exception ignored) { }
                }
                if (cancelled.get()) return;
                if (result == null) {
                    toast(app, app.getString(rejected ? R.string.arvair_update_verify_failed
                                                      : R.string.arvair_update_download_failed));
                    return;
                }
                install(app, result);
            });
        });
    }

    private interface Progress { void onBytes(long done); }

    private static File downloadVerified(Context ctx, String url, UpdateInfo info,
                                         AtomicBoolean cancelled, Progress progress) throws Exception {
        File dir = new File(ctx.getCacheDir(), "updates");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
        File part = new File(dir, "arvair-" + info.versionCode + ".apk.part");
        File done = new File(dir, "arvair-" + info.versionCode + ".apk");

        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(part)) {
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            long lastReport = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelled.get()) throw new IOException("cancelled");
                out.write(buf, 0, n);
                sha.update(buf, 0, n);
                total += n;
                if (total - lastReport > 256 * 1024) {
                    progress.onBytes(total);
                    lastReport = total;
                }
            }
        } finally {
            c.disconnect();
        }

        String got = hex(sha.digest());
        if (!got.equals(info.sha256)) {
            part.delete();
            throw new SecurityException("SHA-256 mismatch (got " + got + ")");
        }
        if (done.exists()) done.delete();
        if (!part.renameTo(done)) throw new IOException("rename failed");
        try {
            verifyApk(ctx, done, info); // some Android versions want the .apk extension
        } catch (SecurityException e) {
            done.delete();
            throw e;
        }
        return done;
    }

    /** Same package, expected versionCode, and signed with the same certificate as us. */
    @SuppressWarnings("deprecation")
    private static void verifyApk(Context ctx, File apk, UpdateInfo info) {
        PackageManager pm = ctx.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES
                                                : PackageManager.GET_SIGNATURES;
        PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
        if (archive == null) throw new SecurityException("not a valid APK");
        if (!ctx.getPackageName().equals(archive.packageName))
            throw new SecurityException("APK package is " + archive.packageName);
        long vc = Build.VERSION.SDK_INT >= 28 ? archive.getLongVersionCode() : archive.versionCode;
        if (vc != info.versionCode)
            throw new SecurityException("APK versionCode " + vc + " != manifest " + info.versionCode);
        try {
            PackageInfo self = pm.getPackageInfo(ctx.getPackageName(), flags);
            if (!certDigests(self).equals(certDigests(archive)))
                throw new SecurityException("APK is signed with a different key");
        } catch (PackageManager.NameNotFoundException e) {
            throw new SecurityException("cannot read own signature");
        }
    }

    @SuppressWarnings("deprecation")
    private static Set<String> certDigests(PackageInfo pi) {
        Signature[] sigs;
        if (Build.VERSION.SDK_INT >= 28) {
            if (pi.signingInfo == null) return new HashSet<>();
            sigs = pi.signingInfo.hasMultipleSigners() ? pi.signingInfo.getApkContentsSigners()
                                                       : pi.signingInfo.getSigningCertificateHistory();
        } else {
            sigs = pi.signatures;
        }
        Set<String> out = new HashSet<>();
        if (sigs == null) return out;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Signature s : sigs) out.add(hex(md.digest(s.toByteArray())));
        } catch (Exception ignored) { }
        return out;
    }

    // ----------------------------------------------------------------- install

    private static void install(Context app, File apk) {
        toast(app, app.getString(R.string.arvair_update_installing));
        EXEC.execute(() -> {
            PackageInstaller installer = app.getPackageManager().getPackageInstaller();
            try {
                PackageInstaller.SessionParams params =
                    new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(app.getPackageName());
                params.setSize(apk.length());
                if (Build.VERSION.SDK_INT >= 31) {
                    // Only takes effect once ARVAIR itself is the installer of record (i.e.
                    // from the second self-update on); otherwise Android asks as usual.
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                }
                int id = installer.createSession(params);
                try (PackageInstaller.Session session = installer.openSession(id)) {
                    try (InputStream in = new FileInputStream(apk);
                         OutputStream out = session.openWrite("arvair.apk", 0, apk.length())) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        session.fsync(out);
                    }
                    Intent status = new Intent(app, InstallReceiver.class).setAction(ACTION_INSTALL_STATUS);
                    int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                        | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    PendingIntent pi = PendingIntent.getBroadcast(app, id, status, piFlags);
                    AppLog.add("Update install session " + id + " committed (" + apk.getName() + ")");
                    session.commit(pi.getIntentSender());
                }
            } catch (Exception e) {
                AppLog.add("Update install failed to start: " + e);
                MAIN.post(() -> toast(app, app.getString(R.string.arvair_update_install_failed, String.valueOf(e.getMessage()))));
            }
        });
    }

    /** Receives the PackageInstaller session result. Registered (not exported) in the manifest. */
    public static final class InstallReceiver extends BroadcastReceiver {
        @Override
        @SuppressWarnings("deprecation")
        public void onReceive(Context ctx, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm;
                if (Build.VERSION.SDK_INT >= 33) confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
                else confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try {
                        ctx.startActivity(confirm);
                    } catch (Exception e) {
                        AppLog.add("Update: cannot show install confirmation: " + e);
                    }
                }
                return;
            }
            AppLog.add("Update install result: status=" + status + (msg != null ? " (" + msg + ")" : ""));
            if (status != PackageInstaller.STATUS_SUCCESS && status != PackageInstaller.STATUS_FAILURE_ABORTED) {
                toast(ctx, ctx.getString(R.string.arvair_update_install_failed,
                    msg != null ? msg : String.valueOf(status)));
            }
        }
    }

    // ----------------------------------------------------------------- helpers

    private static void cleanupDownloads(Context ctx) {
        File[] files = new File(ctx.getCacheDir(), "updates").listFiles();
        if (files == null) return;
        for (File f : files) f.delete();
    }

    private static HttpURLConnection open(String url) throws IOException {
        URL u = new URL(url);
        String proto = u.getProtocol();
        // Real sources must be HTTPS; plain http only for debug-build tests (adb reverse).
        if (!"https".equals(proto) && !(BuildConfig.DEBUG && "http".equals(proto)))
            throw new IOException("refusing non-HTTPS URL");
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setConnectTimeout(CONNECT_TIMEOUT_MS);
        c.setReadTimeout(READ_TIMEOUT_MS);
        c.setInstanceFollowRedirects(true); // Codeberg/GitHub release assets redirect (https->https)
        c.setRequestProperty("User-Agent", "ARVAIR/" + BuildConfig.VERSION_NAME);
        c.setRequestProperty("Cache-Control", "no-cache");
        int code = c.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            c.disconnect();
            throw new IOException("HTTP " + code);
        }
        return c;
    }

    private static byte[] httpGet(String url, int maxBytes) throws IOException {
        HttpURLConnection c = open(url);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > maxBytes) throw new IOException("manifest too large");
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private static String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return url; }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.ROOT, "%02x", x));
        return sb.toString();
    }

    private static void toast(Context ctx, String text) {
        MAIN.post(() -> Toast.makeText(ctx.getApplicationContext(), text, Toast.LENGTH_LONG).show());
    }
}
