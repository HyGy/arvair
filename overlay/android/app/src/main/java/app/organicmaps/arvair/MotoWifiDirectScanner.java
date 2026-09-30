package app.organicmaps.arvair;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import androidx.core.content.ContextCompat;
import java.util.ArrayList;
import java.util.List;

// App-level, created-ONCE WiFi Direct peer-discovery singleton - reflects the observed
// behavior of the factory dashboard's companion app: WiFi Direct discovery is a singleton
// that runs continuously for the whole app lifecycle, not a temporary object tied to a
// particular screen. Confirmed via live field testing (2026-07-14) that this is why the
// factory app can reconnect quickly: by the time the user requests a connection on the UI
// (any screen), discovery already has a "head start" - it doesn't start from zero at the
// moment of the button press.
//
// Intentionally NOT tied to the motorcycle-connect/streaming (MotoConnectActivity) UI - the
// user still benefits from the early discovery even if they never open that screen while
// the app is running (e.g. they only look at the motorcycle-connect menu item once, sitting
// on the bike, at startup).
public final class MotoWifiDirectScanner {

    private static final String TAG = "MotoWifiScanner";
    private static final String PREFS = "moto_prefs";
    private static final String KEY_SSID = "motor_ssid";
    private static final String KEY_NAME = "motor_name";
    private static final String KEY_MAC = "motor_mac";
    private static final String KEY_AUTO_DISCOVERY = "auto_discovery_enabled";
    // Live field-test feedback (2026-07-19): analyzing real connection logs revealed that
    // the previous 8000 ms value was SHORTER than Android's own native WiFi Direct
    // discoverPeers() cycle (documented as ~12 s) - meaning our periodic restart ALWAYS
    // interrupted the search before it could finish naturally. In one specific measurement
    // this caused a 14-second delay when connecting to an "unknown" (not yet found in the
    // background) motorcycle. Now set to a longer value, above the native cycle length, so
    // every discoverPeers() call can run to completion undisturbed.
    private static final long DISCOVERY_RETRY_MS = 13000;

    public interface MatchListener {
        void onDeviceMatched(WifiP2pDevice device);
    }

    private static MotoWifiDirectScanner sInstance;

    public static synchronized MotoWifiDirectScanner get(Context context) {
        if (sInstance == null) sInstance = new MotoWifiDirectScanner(context.getApplicationContext());
        return sInstance;
    }

    private final Context appContext;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WifiP2pManager wifiP2pManager;
    private WifiP2pManager.Channel wifiP2pChannel;
    private BroadcastReceiver receiver;
    private boolean receiverRegistered = false;
    private boolean discoveryActive = false;

    private String pendingDeviceName;
    private WifiP2pDevice cachedMatchedDevice;

    private final List<MatchListener> listeners = new ArrayList<>();

    private MotoWifiDirectScanner(Context appContext) {
        this.appContext = appContext;
    }

    public void addListener(MatchListener l) {
        listeners.add(l);
        // If we already have a valid match for THE SAME name, notify the new subscriber
        // immediately - it doesn't need to wait for the next discovery cycle.
        if (cachedMatchedDevice != null && cachedMatchedDevice.deviceName.equals(pendingDeviceName))
            l.onDeviceMatched(cachedMatchedDevice);
    }

    public void removeListener(MatchListener l) {
        listeners.remove(l);
    }

    public WifiP2pDevice getCachedMatchedDevice() {
        return cachedMatchedDevice;
    }

    public WifiP2pManager getManager() {
        ensureManager();
        return wifiP2pManager;
    }

    public WifiP2pManager.Channel getChannel() {
        ensureManager();
        return wifiP2pChannel;
    }

    private SharedPreferences prefs() {
        return appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // Must be called at app startup (MwmApplication.onCreate()) AND every time the user
    // pairs a saved motorcycle, disconnects, or changes the settings toggle - decides,
    // based on the current state, whether background discovery should run.
    public void refreshEnabledState() {
        boolean enabled = prefs().getBoolean(KEY_AUTO_DISCOVERY, true);
        String ssid = prefs().getString(KEY_SSID, null);
        String name = prefs().getString(KEY_NAME, null);
        if (!enabled || ssid == null || name == null || name.isEmpty()) {
            stop();
            return;
        }
        start(name);
    }

    // Live field-test feedback (2026-09-23): with "Search for the motorcycle automatically
    // in the background" turned OFF, the manual "Connect" button
    // (MotoConnectActivity.connectToMotorWifi()) was also calling refreshEnabledState(),
    // which in that case issues stop() - meaning the user's EXPLICIT, manual connect request
    // triggered NO active peer search whatsoever, and just hoped for some leftover
    // system-level P2P state. In practice this caused six consecutive "not found" timeouts,
    // until the user happened to turn the background toggle on. CORRECT BEHAVIOR: a manual
    // connect intent must ALWAYS start a search, regardless of whether the user has enabled
    // the UNSOLICITED, background-running search. This is what
    // MotoConnectActivity.connectToMotorWifi() calls, NOT refreshEnabledState() - the toggle
    // stays in its own state regardless, it only decides whether discovery should run EVEN
    // WHEN no one has requested a connection.
    public void startForManualConnect(String deviceName) {
        start(deviceName);
    }

    private boolean hasPermissions() {
        String perm = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ? Manifest.permission.NEARBY_WIFI_DEVICES : Manifest.permission.ACCESS_FINE_LOCATION;
        return ContextCompat.checkSelfPermission(appContext, perm) == PackageManager.PERMISSION_GRANTED;
    }

    private void ensureManager() {
        if (wifiP2pManager != null) return;
        wifiP2pManager = (WifiP2pManager) appContext.getSystemService(Context.WIFI_P2P_SERVICE);
        if (wifiP2pManager != null)
            wifiP2pChannel = wifiP2pManager.initialize(appContext, Looper.getMainLooper(), null);
    }

    // Live field-test feedback (2026-07-17): after many consecutive failed connection
    // attempts, the WifiP2pManager/Channel can get "stuck" in the system - this is a known,
    // documented Android phenomenon that until now could only be cleared by restarting the
    // phone (or toggling WiFi off/on). This method does the same thing programmatically:
    // requests a fresh Channel from the system - the caller (MotoConnectActivity) invokes
    // this when connect() fails repeatedly with "code: 0". Not 100% guaranteed (if the OS's
    // own WiFi P2P service is stuck at a lower level, an actual WiFi off/on may really be
    // needed), but in the most common case this achieves the same result as a reboot,
    // without user intervention.
    public void resetChannel() {
        Log.w(TAG, "Reinitializing WiFi Direct channel (after repeated connection failures)");
        if (wifiP2pManager != null && wifiP2pChannel != null) {
            try { wifiP2pManager.cancelConnect(wifiP2pChannel, null); } catch (Exception ignored) { }
        }
        wifiP2pChannel = null;
        wifiP2pManager = null;
        ensureManager();
        if (pendingDeviceName != null) discover();
    }

    private void start(String deviceName) {
        // There's no Activity from which we could request the permission - if it's not yet
        // granted (e.g. the user has never paired a motorcycle on this install), silently
        // skip; at the actual pairing MotoConnectActivity requests the permission anyway,
        // and after that this starts on its own on the NEXT app launch.
        if (!hasPermissions()) {
            Log.d(TAG, "missing permissions, skipping background discovery for now");
            return;
        }
        ensureManager();
        if (wifiP2pManager == null) return;

        if (!deviceName.equals(pendingDeviceName)) {
            // Switched to a different motorcycle (e.g. a new QR code scanned) - the old
            // match is no longer valid.
            cachedMatchedDevice = null;
        }
        pendingDeviceName = deviceName;

        ensureReceiverRegistered();
        discover();
    }

    // The caller (MotoStreamService.stopAll()) invokes this when the motorcycle connection
    // ends (whether the user disconnects, or the connection drops) - since the motorcycle
    // will soon become discoverable again in this case (it leaves the WiFi Direct group),
    // IT'S WORTH starting a fresh search IMMEDIATELY here, instead of waiting for the
    // periodic (up to 13 s) cycle - by the time the user presses "Reconnect", a fresh match
    // is probably already ready.
    public void restartDiscoveryNow() {
        if (pendingDeviceName == null) return;
        handler.removeCallbacks(discoveryRetryRunnable);
        discover();
    }

    public void stop() {
        discoveryActive = false;
        handler.removeCallbacks(discoveryRetryRunnable);
        if (wifiP2pManager != null && wifiP2pChannel != null)
            wifiP2pManager.stopPeerDiscovery(wifiP2pChannel, null);
    }

    private final Runnable discoveryRetryRunnable = this::discover;

    private void discover() {
        if (wifiP2pManager == null || wifiP2pChannel == null) return;
        discoveryActive = true;
        wifiP2pManager.discoverPeers(wifiP2pChannel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { Log.d(TAG, "discoverPeers() started (background)"); }
            @Override public void onFailure(int reason) { Log.w(TAG, "discoverPeers() failed (background): " + reason); }
        });
        handler.removeCallbacks(discoveryRetryRunnable);
        handler.postDelayed(discoveryRetryRunnable, DISCOVERY_RETRY_MS);
    }

    private void ensureReceiverRegistered() {
        if (receiverRegistered) return;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (!WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(intent.getAction())) return;
                if (wifiP2pManager != null && wifiP2pChannel != null)
                    wifiP2pManager.requestPeers(wifiP2pChannel, MotoWifiDirectScanner.this::onPeersAvailable);
            }
        };
        IntentFilter f = new IntentFilter(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        appContext.registerReceiver(receiver, f);
        receiverRegistered = true;
    }

    private void onPeersAvailable(WifiP2pDeviceList peers) {
        if (pendingDeviceName == null) return;
        for (WifiP2pDevice device : peers.getDeviceList()) {
            if (!pendingDeviceName.equals(device.deviceName)) continue;
            cachedMatchedDevice = device;
            if (device.deviceAddress != null && !device.deviceAddress.isEmpty())
                prefs().edit().putString(KEY_MAC, device.deviceAddress).apply();
            Log.d(TAG, "Motorcycle found ahead of time in the background: " + device.deviceName + " (" + device.deviceAddress + ")");
            for (MatchListener l : new ArrayList<>(listeners))
                l.onDeviceMatched(device);
            return;
        }
    }
}
