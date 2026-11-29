package app.organicmaps.arvair;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.util.Log;
import androidx.core.content.ContextCompat;
import app.organicmaps.BuildConfig;

// A SEPARATE, isolated test tool, active ONLY in debug builds - has no UI of its own and
// doesn't touch MotoConnectActivity/MapPlaceholderActivity code. See the motor-emulator/
// folder in the RIEJU Aventura Rally 307 working directory (INTENTIONALLY kept OUTSIDE the
// git repo, since it's a Python script for Linux that emulates the dashboard, not part of
// the Android app).
//
// This bridge lets the stream pipeline be started with a manually given IP, WITHOUT WiFi
// Direct (and without the real dashboard) - so a developer can test the (e.g. software,
// buffer-based) encoder path on their own, already-trusted, USB-connected phone without
// having to stand next to the motorcycle. With USB + adb, a shared WiFi network isn't even
// needed:
//   adb reverse tcp:10930 tcp:10930   (the phone initiates the handshake FROM this)
//   adb forward tcp:10922 tcp:10922
//   adb forward tcp:10921 tcp:10921
//   adb forward tcp:10920 tcp:10920
//   adb shell am broadcast -a app.organicmaps.arvair.DEBUG_CONNECT --es ip 127.0.0.1
public final class MotoDebugBridge {

    private static final String TAG = "MotoDebugBridge";
    private static final String ACTION_DEBUG_CONNECT = "app.organicmaps.arvair.DEBUG_CONNECT";
    private static final String EXTRA_IP = "ip";
    // Update-check test source for debug builds, e.g. via "adb reverse tcp:8765 tcp:8765":
    //   adb shell am broadcast -a app.organicmaps.arvair.DEBUG_UPDATE_URL \
    //       --es url http://127.0.0.1:8765/update.json   (without --es url = off)
    private static final String ACTION_DEBUG_UPDATE_URL = "app.organicmaps.arvair.DEBUG_UPDATE_URL";
    private static final String EXTRA_URL = "url";

    private MotoDebugBridge() { }

    public static void installIfDebug(Context appContext) {
        if (!BuildConfig.DEBUG) return;

        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String ip = intent.getStringExtra(EXTRA_IP);
                if (ip == null || ip.isEmpty()) {
                    Log.w(TAG, "DEBUG_CONNECT: missing '" + EXTRA_IP + "' extra");
                    return;
                }
                Log.i(TAG, "DEBUG_CONNECT: manual start without WiFi Direct, ip=" + ip);
                AppLog.add("=== DEBUG_CONNECT: manual stream start (WiFi Direct skipped), "
                    + "motorcycle emulator ip=" + ip + " ===");
                MotoStreamService.start(appContext, ip);
            }
        };

        IntentFilter filter = new IntentFilter(ACTION_DEBUG_CONNECT);
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_EXPORTED);

        BroadcastReceiver updateUrlReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String url = intent.getStringExtra(EXTRA_URL);
                ArvairUpdater.setDebugManifestUrl(appContext, url);
                Log.i(TAG, "DEBUG_UPDATE_URL: " + (url == null || url.isEmpty() ? "(cleared)" : url));
                AppLog.add("=== DEBUG_UPDATE_URL: " + (url == null || url.isEmpty() ? "(cleared)" : url) + " ===");
            }
        };
        ContextCompat.registerReceiver(appContext, updateUrlReceiver,
            new IntentFilter(ACTION_DEBUG_UPDATE_URL), ContextCompat.RECEIVER_EXPORTED);
        Log.i(TAG, "Debug bridge active (debug builds only) - broadcast: " + ACTION_DEBUG_CONNECT);
    }
}
