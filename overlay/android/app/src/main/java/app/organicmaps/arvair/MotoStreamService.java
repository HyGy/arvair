package app.organicmaps.arvair;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.Framework;
import app.organicmaps.sdk.OrganicMaps;
import app.organicmaps.sdk.display.DisplayChangedListener;
import app.organicmaps.sdk.display.DisplayManager;
import app.organicmaps.sdk.display.DisplayType;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

// Foreground Service: the entire motorcycle connection (the TCP protocol on top of WiFi
// Direct, the encoder, the map Presentation) was moved HERE from the earlier StreamActivity.
//
// WHY (confirmed via live field testing, 2026-07-12): while StreamActivity (a plain Activity)
// owned this, the connection broke with a "Software caused connection abort" error after the
// user switched to another app or turned off the screen - after SOME time had passed, not
// immediately. This is a classic symptom of Android's background restrictions (CPU
// throttling, network delay/Doze): as long as the phone's screen was open/foreground, the
// stream never broke, only some time AFTER going to the background. A foreground Service +
// PARTIAL_WAKE_LOCK protects against this: a persistent notification tells the system this is
// continuous work that must not be interrupted, so it doesn't fall victim to background-app
// restrictions.
public class MotoStreamService extends Service implements DisplayChangedListener {

    private static final String TAG = "MotoDisplay";
    public static final String EXTRA_MOTOR_IP = "motor_ip";
    // The SystemClock.elapsedRealtime()-based zero point passed in from MotoConnectActivity -
    // this lets the connection chain's milestone logs (WiFi Direct + the stream pipeline here)
    // be measured on one shared timeline, instead of two separate, non-comparable stretches.
    public static final String EXTRA_CONNECT_START_ELAPSED_MS = "connect_start_elapsed_ms";
    public static final String ACTION_STOP = "app.organicmaps.arvair.STOP_STREAM";
    public static final String ACTION_TOGGLE_DISPLAY = "app.organicmaps.arvair.TOGGLE_DISPLAY";

    private static final String CHANNEL_ID = "moto_stream";
    private static final int NOTIFICATION_ID = 4201;

    // Port 10930 handshake
    private static final int HANDSHAKE_PORT = 10930;
    private static final int HANDSHAKE_CMD  = 0x70000010;

    // This client's (this app's) own identifier in the handshake "packageName" and the ECP
    // ClientInfo "package" field.
    //
    // CONFIRMED VIA LIVE MEASUREMENT (2026-09-21): this used to hold the factory app's own
    // applicationId ("net.easyconn.easyride.wws"), under the never-verified assumption that
    // the dashboard required it. That assumption is WRONG: with our own identifier, the
    // handshake (10930) succeeded on the real dashboard in 266 ms, and the ECP ClientInfo,
    // config, encoder, and live picture all went through flawlessly. So the dashboard does
    // NOT filter on the packageName/package field - there's no need to use the factory
    // identifier.
    private static final String CLIENT_PACKAGE = "app.organicmaps.arvair";

    // Dashboard -> phone control and data channel (PXCForRV / "legacy" mode)
    private static final int CTRL_PORT = 10711;
    private static final int DATA_PORT = 10710;

    // Dashboard -> phone control and data channel (PXCForCar / ECP mode - the same wire
    // REQ/RLY protocol, just on a different port. The factory companion app opens BOTH port
    // pairs simultaneously at startup, because it doesn't know in advance which one the
    // dashboard will actually use.)
    private static final int CAR_CTRL_PORT = 10921;
    private static final int CAR_DATA_PORT = 10920;

    // Pxcforcar control (the factory app listens on this too)
    private static final int PXC_PORT  = 10922;

    // The dashboard's own H264 stream protocol (learned from investigation)
    private static final short REQ_RV_CONFIG_CAPTURE = 16;
    private static final short RLY_RV_CONFIG_CAPTURE = 17;
    private static final short REQ_GET_VERSION        = 48;
    private static final short RLY_GET_VERSION        = 49;
    private static final short REQ_RV_DATA_START     = 112;
    private static final short RLY_RV_DATA_START     = 113;
    private static final short REQ_RV_DATA_NEXT      = 114;
    private static final short REQ_HEARTBEAT         = 64;
    private static final short RLY_HEARTBEAT         = 65;
    // Touch/button event from the dashboard's screen (e.g. the zoom +/- button) - per the
    // field layout known from investigating the protocol, 10 bytes:
    // eventType(2) + pointX(2) + pointY(2) + slot(2) + keyValue(2) [+ timeSpan(8) optional].
    // eventType: 1=UP, 2=DOWN, 3=MOVE, 4=KEY. Live field-test feedback (2026-07-17): the zoom
    // button reacts with a ~6s delay - currently this CMD isn't processed AT ALL (never
    // forwarded to the native map), so if it works at all, it happens through some OTHER path
    // (e.g. AOA HID), not this one. For now we only log it IN DETAIL (see
    // processScreenEvent()), so the next live test log finally shows what actually arrives on
    // a zoom button press, before blindly writing a touch-injection solution.
    private static final short REQ_SCREEN_EVENT      = 32;
    private static final int   PROTOCOL_VERSION      = 2017;

    // Encoder settings
    private static final int WIDTH      = 800;
    private static final int HEIGHT     = 480;
    // 25 -> 30: based on live field-test feedback ("a bit choppy" picture) - the actual
    // refresh is driven by the REQ_RV_DATA_NEXT poll from the dashboard (pull model), this
    // constant is only used as an upper bound, so raising it only helps once the dashboard
    // polls faster than what we previously allowed - see the data-handler's STATS_WINDOW_MS
    // logging.
    private static final int FPS        = 30;
    private static final int BITRATE    = 2_000_000;

    public interface StatusListener {
        void onStatus(String msg);
    }

    private static volatile StatusListener sListener;

    public static void setStatusListener(StatusListener listener) {
        sListener = listener;
    }

    // Live/dead connection indicator (bug discovered via live field testing, 2026-07-12): the
    // stream sometimes breaks silently - no exception, no log, the dashboard just "freezes" on
    // the last frame -, and until now nothing indicated this, neither on the phone nor on the
    // dashboard. watchdogRunnable watches when actual data last arrived on any channel
    // (ctrl/data/PXC), and if that's older than CONNECTION_TIMEOUT_MS, it marks the connection
    // as "dead".
    public interface ConnectionListener {
        void onConnectionLive(boolean live);
    }

    private static volatile ConnectionListener sConnectionListener;
    private static volatile boolean sLastConnectionLive = false;
    // Automatic reconnection (at app startup / after connection loss,
    // MotoConnectActivity.autoConnectIfEnabled()) uses this to check whether a new attempt
    // should even run - true as long as ANY instance of the service exists (not only while it
    // is actually receiving live data, see sLastConnectionLive), so that an ALREADY in-progress
    // connection attempt doesn't get started twice.
    private static volatile boolean sServiceRunning = false;

    public static boolean isRunning() {
        return sServiceRunning;
    }

    // Workaround for an Android 12+ restriction discovered via live field testing
    // (2026-07-19), following the factory companion app's own pattern: calling
    // Context.startForegroundService() without user interaction, from the background, throws
    // ForegroundServiceStartNotAllowedException. The fix: on connection loss we do NOT fully
    // stop this service (stopSelf() is skipped, see stopForegroundKeepAlive()) - the
    // process/instance STAYS ALIVE, it just goes "into the background". A later reconnect can
    // then call beginStreaming() DIRECTLY on this live instance (sInstance), which calls
    // startForeground() itself as a PLAIN INSTANCE METHOD - this does NOT fall under the
    // restriction above, because it doesn't go through Context.startForegroundService().
    private static volatile MotoStreamService sInstance;

    public static boolean hasLiveInstance() {
        return sInstance != null;
    }

    // Applies the dashboard text size (MotoDisplaySettings) LIVE to a running stream -
    // HUD/overlay texts always, map labels only while the dashboard shows the map (the
    // phone's own map keeps 1.0, see onDisplayChangedToDevice()). User request
    // 2026-11-30: no disconnect/reconnect just for a font size change.
    public static void applyTextScaleLive(Context context) {
        final MotoStreamService s = sInstance;
        if (s == null) return;
        final float scale = MotoDisplaySettings.getTextScale(context);
        s.mainHandler.post(() -> {
            if (s.mapPresentation != null) s.mapPresentation.setTextScale(scale);
            if (s.mDisplayManager != null && s.mDisplayManager.isCarDisplayUsed())
                Framework.nativeSetFontScaleFactor(scale);
            s.log("Dashboard text scale changed live: " + scale);
        });
    }

    public static void setConnectionListener(ConnectionListener listener) {
        sConnectionListener = listener;
        if (listener != null) listener.onConnectionLive(sLastConnectionLive);
    }

    private static final long CONNECTION_TIMEOUT_MS = 6000L;
    private volatile long lastActivityAt = 0L;
    // True once ANY real traffic has arrived from the motorcycle in the current session. The
    // handshake itself also primes lastActivityAt (so the watchdog gives the dashboard time to
    // connect back), but that is not real data - without this flag the first watchdog tick
    // logged a misleading "Connection restored" even when the motorcycle never connected back.
    private volatile boolean motorDataSeen = false;

    // Called wherever real traffic from the motorcycle is received.
    private void markMotorActivity() {
        lastActivityAt = System.currentTimeMillis();
        if (!motorDataSeen) {
            motorDataSeen = true;
            logElapsed("First data received from the motorcycle");
        }
    }

    // If the connection stays continuously "dead" for this long (e.g. the dashboard lost
    // power), don't wait silently forever - automatically stop the stream and hand the phone's
    // own map back, so the user doesn't get stuck on a dead placeholder screen. Bug fixed via
    // live field testing (2026-07-13): previously the watchdog only updated the dot on the
    // dashboard's own (by then unreachable) display, with no user-visible reaction on the
    // phone or in the service.
    private static final long AUTO_STOP_AFTER_DEAD_MS = 15000L;
    private volatile long deadSince = 0L;
    private boolean pendingStopAfterDeviceSwitch = false;
    // Set to true by handleConnectionLost() (on both of its branches) - stopAll() uses this to
    // decide whether to attempt a reconnect based on the "auto-reconnect on connection loss"
    // setting - INTENTIONALLY stays false on a user-initiated disconnect (disconnectAll() ->
    // MotoStreamService.stop() -> ACTION_STOP), where we don't want to auto-reconnect.
    private boolean connectionLostAutoStop = false;

    public static void start(Context context, String motorIp) {
        start(context, motorIp, android.os.SystemClock.elapsedRealtime());
    }

    public static void start(Context context, String motorIp, long connectStartElapsedMs) {
        // Following the factory companion app's own pattern: if a live service instance
        // already exists (intentionally kept alive after a connection loss, see
        // stopForegroundKeepAlive()), call the stream-start DIRECTLY on that live instance -
        // this is a plain instance method call, it does NOT go through
        // Context.startForegroundService(), so the Android 12+ background-start restriction
        // doesn't kick in, even for a genuinely touch-free, background-initiated attempt
        // (e.g. an automatic reconnect).
        MotoStreamService live = sInstance;
        if (live != null) {
            Log.i("MotoDisplay", "MotoStreamService.start(): live instance, starting directly "
                + "(no Context.startForegroundService())");
            if (!live.beginStreaming(motorIp, connectStartElapsedMs)) {
                live.stopSelf();
            }
            return;
        }
        Intent intent = new Intent(context, MotoStreamService.class);
        intent.putExtra(EXTRA_MOTOR_IP, motorIp);
        intent.putExtra(EXTRA_CONNECT_START_ELAPSED_MS, connectStartElapsedMs);
        try {
            androidx.core.content.ContextCompat.startForegroundService(context, intent);
        } catch (Exception e) {
            // Serious bug discovered via live field testing (2026-07-19): Android 12+ does NOT
            // allow starting a foreground service without genuine user interaction (a touch) -
            // this happens exactly when an automatic (not button-press-initiated) connection
            // attempt (see MotoConnectActivity.autoConnectIfEnabled()) tries to start the
            // stream from an async callback AFTER the WiFi Direct connection is established -
            // by then the "allowed start" window has expired/never existed. This can ONLY
            // happen when there has NEVER yet been a live service instance (i.e. the "live"
            // branch above is absent) - e.g. on the automatic connect-at-app-startup path. The
            // PREVIOUSLY uncaught ForegroundServiceStartNotAllowedException used to crash the
            // ENTIRE app process, which restarted, which tried again - an infinite crash loop.
            // Here we just log it, we don't crash.
            Log.e("MotoDisplay", "MotoStreamService.start() failed (starting a foreground "
                + "service isn't allowed): " + e.getMessage(), e);
        }
    }

    public static void stop(Context context) {
        Intent intent = new Intent(context, MotoStreamService.class);
        intent.setAction(ACTION_STOP);
        context.startService(intent);
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String motorIp;
    private volatile boolean running = false;
    private boolean encoderReady = false;
    private volatile boolean firstFrameSent = false;
    private int ecpClientInfoCount = 0;

    // The same zero point MotoConnectActivity recorded when the WiFi Direct connection
    // started (see EXTRA_CONNECT_START_ELAPSED_MS) - the stream pipeline's milestones show up
    // in the debug log measured from this, on one shared timeline with the WiFi Direct phase.
    private volatile long connectStartElapsedMs = 0L;

    private void logElapsed(String milestone) {
        long elapsed = android.os.SystemClock.elapsedRealtime() - connectStartElapsedMs;
        log(milestone + " (+" + elapsed + " ms)");
    }

    // Resolution requested by the dashboard, aligned to 16 pixels
    private int encW = WIDTH;
    private int encH = HEIGHT;
    private int encFps = FPS;
    private int encBitrate = BITRATE;

    private ServerSocket ctrlServer;
    private ServerSocket dataServer;
    private ServerSocket carCtrlServer;
    private ServerSocket carDataServer;
    private ServerSocket pxcServer;
    private Socket ctrlSocket;
    private Socket dataSocket;
    private OutputStream dataOut;

    private Thread mainThread;
    private Thread ctrlThread;
    private Thread dataThread;
    private Thread pxcThread;

    private MotoMapPresentation mapPresentation;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private DisplayManager mDisplayManager;
    private MotoHardwareEncoder hwEncoder;

    // The system's persistent, swipe-down notification is an unavoidable, mandatory
    // requirement of the Foreground Service since Android 8+ for the stream to survive in the
    // background (see the class-header comment) - it's ALWAYS visible while the stream runs.
    //
    // PREVIOUSLY (2026-07-14) we tried to hide this dynamically while the app was in the
    // foreground, and only bring it back on going to the background (ProcessLifecycleOwner
    // ON_STOP event -> call startForeground() again). Confirmed via live field testing that
    // this caused a CRASH LOOP: on Android 12+, startForeground() can only be called within a
    // short "foreground-start privilege" window; by the time our ON_STOP event fired (itself a
    // delayed callback), this window could already have closed, and
    // ForegroundServiceStartNotAllowedException took down the whole app - the native engine
    // then tried to restart in a still-uninitialized state, causing a SECOND, native crash
    // (checked_ptr null Framework). So this "hide the notification" feature was permanently
    // removed - stability matters more than not showing a notification.
    private String lastNotificationText = "";

    // Confirmed via live field testing (2026-07-12): PARTIAL_WAKE_LOCK only keeps the CPU
    // awake, NOT the WiFi radio - about 6-7s after the screen turns off/goes to the
    // background, the map stopped moving on the dashboard, and then the data stream stopped
    // entirely. This is a classic symptom of WiFi's system-level power-saving mode (the radio
    // goes to sleep when the screen is off and there's no "high perf" lock). WifiLock protects
    // against this, the same way wakeLock does for the CPU.
    @SuppressWarnings("deprecation")
    private void acquireWifiLock() {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) return;
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "MotoDisplay:WifiStream");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
    }

    private final Runnable connectionWatchdog = new Runnable() {
        @Override
        public void run() {
            if (!running) return; // the stream stopped - the watchdog stops itself
            boolean live = lastActivityAt > 0
                && (System.currentTimeMillis() - lastActivityAt) < CONNECTION_TIMEOUT_MS;
            if (live != sLastConnectionLive) {
                sLastConnectionLive = live;
                mapPresentation.setConnectionLive(live);
                ConnectionListener l = sConnectionListener;
                if (l != null) l.onConnectionLive(live);
                if (!live) {
                    deadSince = System.currentTimeMillis();
                    if (motorDataSeen) {
                        log("Connection to the motorcycle lost - waiting to reconnect...");
                    } else {
                        log("No data from the motorcycle since the handshake - it has not connected"
                            + " back to any of the phone's ports (PXC/ctrl/data)");
                    }
                    updateNotification(getString(app.organicmaps.R.string.moto_notification_connection_lost));
                } else {
                    deadSince = 0L;
                    // The first live tick right after the handshake is only the handshake's own
                    // grace period, not a restored connection - don't log it as one.
                    if (motorDataSeen) log("Connection restored");
                }
            }
            if (!live && deadSince > 0
                && System.currentTimeMillis() - deadSince > AUTO_STOP_AFTER_DEAD_MS) {
                log("Connection has been down for more than " + (AUTO_STOP_AFTER_DEAD_MS / 1000)
                    + " s - automatic shutdown");
                handleConnectionLost();
                return; // stopAll() sets running=false, the watchdog stops itself
            }
            mainHandler.postDelayed(this, 2000);
        }
    };

    // DisplayManager runs through exactly the same path as the "Continue on phone" button
    // (MapPlaceholderActivity) - the Presentation safely switches to the HUD BEFORE the
    // placeholder screen releases the dashboard view. We only do the actual stop at the END of
    // this completed transition, in the onDisplayChangedToDevice() callback - a bug confirmed
    // live (2026-07-12) was that tearing down the Presentation could previously race with a
    // display switch still in progress.
    private void handleConnectionLost() {
        connectionLostAutoStop = true;
        if (mDisplayManager != null && mDisplayManager.isCarDisplayUsed()) {
            pendingStopAfterDeviceSwitch = true;
            mDisplayManager.changeDisplay(DisplayType.Device);
        } else {
            stopAll();
            stopForegroundKeepAlive();
        }
    }

    // See the sInstance/hasLiveInstance() comment - on connection loss we INTENTIONALLY do NOT
    // call stopSelf(), so that a later automatic reconnect can call beginStreaming() directly
    // on this live instance (a plain instance method, not Context.startForegroundService()).
    // We only remove the foreground indicator/notification.
    private void stopForegroundKeepAlive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        sServiceRunning = true;
        sInstance = this;
        lastNotificationText = getString(app.organicmaps.R.string.moto_stream_connecting);
        mapPresentation = new MotoMapPresentation(this);
        createNotificationChannel();

        // We hook into their own, existing DisplayManager mechanism (the same one their own
        // real Android Auto integration - MwmActivity/AndroidAutoSession - uses), as a "Car"
        // actor. This keeps the switch consistent with the phone's own, automatic Surface
        // lifecycle, instead of racing it with our own, separate logic.
        mDisplayManager = MwmApplication.from(this).getDisplayManager();
        mDisplayManager.addListener(DisplayType.Car, this);

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MotoDisplay:StreamService");
        wakeLock.acquire(6 * 60 * 60 * 1000L /* max 6 hours, safety cap */);
        acquireWifiLock();
    }

    // DisplayChangedListener: called by DisplayManager when the Car (dashboard) becomes
    // active, either at our own request (changeDisplay(Car)) or from the phone side (e.g.
    // AFTER a switch-back initiated by MapPlaceholderActivity's "Continue" button, if we
    // request it back again).
    @Override
    public void onDisplayChangedToCar(@NonNull Runnable onTaskFinishedCallback) {
        // The my-position arrow is scaled down on the dashboard's display - see the ARVAIR
        // comment in Framework.java/framework.cpp. Only active towards the dashboard; the
        // phone's own map (see onDisplayChangedToDevice() below) keeps the default size.
        Framework.nativeSetCustomArrow3dScale(0.6f);
        // Map labels: user-selectable text size on the dashboard (MotoDisplaySettings).
        float textScale = MotoDisplaySettings.getTextScale(this);
        log("Dashboard text scale: " + textScale);
        Framework.nativeSetFontScaleFactor(textScale);
        mapPresentation.showMap(() -> {
            logElapsed("Switch complete: dashboard display active (live map)");
            updateNotification(getString(app.organicmaps.R.string.moto_notification_live_stream, encW + "x" + encH));
            // The dot was already created when the Presentation was opened - always
            // synchronize it with the current, known state, don't just wait for the NEXT state
            // change.
            mapPresentation.setConnectionLive(sLastConnectionLive);
            onTaskFinishedCallback.run();
        });
    }

    @Override
    public void onDisplayChangedToDevice(@NonNull Runnable onTaskFinishedCallback) {
        // IMPORTANT: we must wait for MapController to ACTUALLY release the native Surface
        // before telling DisplayManager that the phone may connect - confirmed via live field
        // testing (2026-07-12): without this, the phone's own MwmActivity tried to connect too
        // early, which caused the dashboard to get "stuck" - it kept receiving live data (e.g.
        // a spinning compass) while the phone's own map never updated. IMPORTANT: this does
        // NOT tear down the Presentation/VirtualDisplay itself - it only switches to the HUD,
        // see the MotoMapPresentation file-header comment on why the Surface's producer must
        // stay stable for the entire session.
        Framework.nativeResetCustomArrow3d();
        Framework.nativeSetFontScaleFactor(1.0);
        mapPresentation.showHud(() -> {
            log("Switched: phone is free (HUD on motorcycle)");
            updateNotification(getString(app.organicmaps.R.string.moto_notification_phone_mode));
            onTaskFinishedCallback.run();
            if (pendingStopAfterDeviceSwitch) {
                pendingStopAfterDeviceSwitch = false;
                stopAll();
                stopForegroundKeepAlive();
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // CRITICAL (crash loop discovered via live field testing, 2026-07-14): we NEVER return
        // START_STICKY from this method - if the OS were to try restarting this service on its
        // own after killing the process (with intent=null), that could happen at a moment when
        // the app is no longer in a "foreground-start privileged" state, and the mandatory
        // startForeground() call below could throw ForegroundServiceStartNotAllowedException -
        // which then also caused a SECOND, native crash (the engine tried to restart in a
        // still-uninitialized state). Since a reconnect is always started explicitly from
        // MotoConnectActivity, on a genuine user request anyway, there's no need for any
        // automatic OS-level restart - it's safer for the service to simply stop in this case,
        // and let the user (or the background discovery) start the reconnect properly, from
        // scratch.
        if (intent == null) {
            Log.w(TAG, "onStartCommand(null) - OS-level restart attempt, stopping safely");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopAll();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_DISPLAY.equals(intent.getAction())) {
            mDisplayManager.changeDisplay(
                mDisplayManager.isCarDisplayUsed() ? DisplayType.Device : DisplayType.Car);
            return START_NOT_STICKY;
        }

        String ip = intent.getStringExtra(EXTRA_MOTOR_IP);
        long connectStartElapsedMsExtra = intent.getLongExtra(
            EXTRA_CONNECT_START_ELAPSED_MS, android.os.SystemClock.elapsedRealtime());
        if (!beginStreaming(ip, connectStartElapsedMsExtra)) {
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    // Extracted out of onStartCommand() (2026-07-19) so it can be reached via TWO paths:
    //  1. From onStartCommand(), following an EXTERNAL Context.startForegroundService() call -
    //     here startForeground() MUST follow the service start immediately, or an ANR/
    //     exception is the penalty.
    //  2. DIRECTLY, on an already LIVE instance (see the "sInstance" branch in start()) - this
    //     plain instance method call does NOT fall under Android 12+'s
    //     Context.startForegroundService() background-start restriction, so it can safely be
    //     called from here even without a fresh, genuine user interaction (e.g. a background-
    //     initiated automatic reconnect after a connection loss).
    // Return value: false if the caller should stop the service (missing IP, or
    // startForeground() itself threw an exception).
    private boolean beginStreaming(String ip, long connectStartElapsedMsParam) {
        lastNotificationText = getString(app.organicmaps.R.string.moto_stream_connecting);
        try {
            startForeground(NOTIFICATION_ID, buildNotification(lastNotificationText));
        } catch (Exception e) {
            Log.e(TAG, "startForeground() failed, shutting down", e);
            return false;
        }

        if (running) return true; // already running, don't start it twice

        if (ip == null || ip.isEmpty()) {
            log("Error: motorcycle IP not provided!");
            return false;
        }

        motorIp = ip;
        connectStartElapsedMs = connectStartElapsedMsParam;
        logElapsed("Motorcycle IP: " + motorIp + " - stream pipeline starting");
        logDeviceAndNetworkInfo();
        startNetworkWatch();
        running = true;
        sServiceRunning = true;
        // While this stream is actively running, the native engine must NOT go into
        // "background" mode just because no Activity is currently in the foreground - see the
        // comment in OrganicMaps.java (confirmed via live field testing: without this,
        // rendering/GPS/navigation towards the dashboard also paused as soon as the user left
        // every Activity).
        OrganicMaps.setKeepActiveInBackground(true);
        mainThread = new Thread(() -> connectAndStream(motorIp), "moto-main");
        mainThread.start();
        return true;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null; // not a bound service - start/stop happens via Intents
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (sInstance == this) sInstance = null;
        stopAll();
        OrganicMaps.setKeepActiveInBackground(false);
        if (mDisplayManager != null) mDisplayManager.removeListener(DisplayType.Car);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // MIN: no sound/vibration, no status bar icon, only visible when pulled down -
            // it's visible for the entire duration of the stream (see the class header
            // comment on why we don't try to hide it dynamically), so at least keep it as
            // unobtrusive as possible.
            NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(app.organicmaps.R.string.moto_notification_channel_name),
                NotificationManager.IMPORTANCE_MIN);
            channel.setDescription(getString(app.organicmaps.R.string.moto_notification_channel_desc));
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification(String text) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
            | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);

        Intent stopIntent = new Intent(this, MotoStreamService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 0, stopIntent, flags);

        Intent toggleIntent = new Intent(this, MotoStreamService.class);
        toggleIntent.setAction(ACTION_TOGGLE_DISPLAY);
        PendingIntent togglePending = PendingIntent.getService(this, 1, toggleIntent, flags);
        boolean carActive = mDisplayManager != null && mDisplayManager.isCarDisplayUsed();
        String toggleLabel = getString(carActive
            ? app.organicmaps.R.string.moto_notification_switch_to_phone
            : app.organicmaps.R.string.moto_notification_switch_to_car);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(app.organicmaps.R.string.moto_notification_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mapmode)
            .setOngoing(true)
            .addAction(0, toggleLabel, togglePending)
            .addAction(0, getString(app.organicmaps.R.string.moto_stream_stop_btn), stopPending)
            .build();
    }

    private void updateNotification(String text) {
        lastNotificationText = text;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    // ─── Main connection flow ─────────────────────────────────────────────

    private void connectAndStream(String ip) {
        try {
            // 1. Open the ServerSockets (the motorcycle will connect back to us).
            // We open BOTH port pairs (RV: 10711/10710 and Car/ECP: 10921/10920),
            // because we don't know in advance which one the motorcycle will use - the
            // factory app does the same, opening both unconditionally.
            log("Opening ports: ctrl=" + CTRL_PORT + " data=" + DATA_PORT
                + " carCtrl=" + CAR_CTRL_PORT + " carData=" + CAR_DATA_PORT + " pxc=" + PXC_PORT);
            ctrlServer = new ServerSocket(CTRL_PORT);
            dataServer = new ServerSocket(DATA_PORT);
            carCtrlServer = new ServerSocket(CAR_CTRL_PORT);
            carDataServer = new ServerSocket(CAR_DATA_PORT);
            try {
                pxcServer = new ServerSocket(PXC_PORT);
            } catch (Exception e) {
                log("PXC port error (non-critical): " + e.getMessage());
            }

            // 2. Port 10930 handshake with the motorcycle
            motorDataSeen = false;
            if (!doHandshakeWithRetry(ip)) {
                log("Handshake failed - motorcycle rejected it");
                stopAll();
                stopSelf();
                return;
            }
            logElapsed("Handshake OK! Waiting for ports (ctrl/data/carCtrl/carData/pxc)...");
            lastActivityAt = System.currentTimeMillis();
            mainHandler.postDelayed(connectionWatchdog, 2000);
            mainHandler.post(hudDataRefresh);

            // 3a. PXC handshake in parallel (10922) - the motorcycle connects here FIRST
            startPxcHandler();

            // 3b. All four ports (RV ctrl/data, Car/ECP ctrl/data) are each listened to
            // INDEPENDENTLY on their own infinite accept-loop thread - see the comment next
            // to startCtrlAcceptLoop()/startDataAcceptLoop().
            startCtrlAcceptLoop(ctrlServer, "RV");
            startDataAcceptLoop(dataServer, "RV");
            startCtrlAcceptLoop(carCtrlServer, "Car/ECP");
            startDataAcceptLoop(carDataServer, "Car/ECP");

        } catch (Exception e) {
            if (running) log("Connection error (" + e.getClass().getSimpleName() + "): " + e.getMessage());
            Log.e(TAG, "connectAndStream", e);
            stopAll();
            stopSelf();
        }
    }

    // CRITICAL FIX (confirmed via live field testing + factory app logcat, 2026-07-11):
    // the earlier code waited on one thread, IN SEQUENCE, for the ctrl accept() then the
    // data accept(), with a 15 s timeout on data. In live testing a "data connected" log
    // line NEVER appeared - dataSrv.accept() timed out every single time, so the
    // channelStarted fields NEVER got set, and startCtrlHandler()/startDataHandler() NEVER
    // started - this was why the motorcycle's ctrl connection came up ("ctrl connected"),
    // but GetVersion/ConfigCapture/DataStart never arrived afterwards.
    // Confirmed from protocol inspection: in the factory app, the ctrl and data ports each
    // run on their own, COMPLETELY INDEPENDENT, INFINITE accept-loop thread, with no
    // sequencing/timeout dependency between them - exactly like our own PXC (10922) port.
    // We now start two separate, independent accept-loops the same way.
    private final AtomicBoolean ctrlStarted = new AtomicBoolean(false);
    private final AtomicBoolean dataStarted = new AtomicBoolean(false);

    private Thread startCtrlAcceptLoop(ServerSocket ctrlSrv, String label) {
        Thread t = new Thread(() -> {
            try {
                ctrlSrv.setSoTimeout(90000);
                while (running) {
                    Socket ctrl;
                    try {
                        ctrl = ctrlSrv.accept();
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    ctrl.setTcpNoDelay(true);
                    logElapsed(label + " ctrl connected: " + ctrl.getRemoteSocketAddress());
                    if (ctrlStarted.compareAndSet(false, true)) {
                        ctrlSocket = ctrl;
                        startCtrlHandler();
                    } else {
                        log(label + " ctrl: an active ctrl-handler is already running, ignoring this connection");
                        closeQuietly(ctrl);
                    }
                }
            } catch (Exception e) {
                if (running) log(label + " ctrl accept-loop error (" + e.getClass().getSimpleName()
                    + "): " + e.getMessage());
            }
        }, "ctrl-accept-" + label);
        t.start();
        return t;
    }

    private Thread startDataAcceptLoop(ServerSocket dataSrv, String label) {
        Thread t = new Thread(() -> {
            try {
                dataSrv.setSoTimeout(90000);
                while (running) {
                    Socket data;
                    try {
                        data = dataSrv.accept();
                    } catch (java.net.SocketTimeoutException e) {
                        continue;
                    }
                    data.setTcpNoDelay(true);
                    logElapsed(label + " data connected: " + data.getRemoteSocketAddress());
                    if (dataStarted.compareAndSet(false, true)) {
                        dataSocket = data;
                        dataOut = data.getOutputStream();
                        startDataHandler();
                    } else {
                        log(label + " data: an active data-handler is already running, ignoring this connection");
                        closeQuietly(data);
                    }
                }
            } catch (Exception e) {
                if (running) log(label + " data accept-loop error (" + e.getClass().getSimpleName()
                    + "): " + e.getMessage());
            }
        }, "data-accept-" + label);
        t.start();
        return t;
    }

    // PXC port (10922): the motorcycle opens NOT one, but TWO SEPARATE TCP connections
    // here (confirmed from the factory app's own logcat, 2026-07-11):
    //   1. "C2P" channel (Car→Phone): motorcycle sends 0x10000 → we reply 0x10001,
    //      then the motorcycle sends its messages (ClientInfo, CHECK_SN, heartbeat
    //      0x70000000, etc.)
    //   2. "P2C" channel (Phone→Car): motorcycle sends 0x20000 (THERE IS NO reply to this!),
    //      after which the PHONE has to proactively, repeatedly (roughly every 1 s) send a
    //      0x00020020 message with its own screen data: {"displayRotation","width","height",
    //      "enableAccessibility","enableAOAHid","mode"}
    private void startPxcHandler() {
        if (pxcServer == null) return;
        pxcThread = new Thread(() -> {
            try {
                pxcServer.setSoTimeout(60000);
                while (running) {
                    Socket client;
                    try {
                        client = pxcServer.accept();
                    } catch (java.net.SocketTimeoutException e) {
                        continue; // no new connection, but still listening
                    }
                    log("PXC(10922) new connection: " + client.getRemoteSocketAddress());
                    new Thread(() -> handlePxcConnection(client), "pxc-conn-" + client.getPort()).start();
                }
            } catch (Exception e) {
                if (running) log("PXC server error: " + e.getMessage());
            }
        }, "pxc-accept-loop");
        pxcThread.start();
    }

    // Serving a single PXC connection: the type of the first message decides whether this
    // is the C2P (0x10000/0x30000) or the P2C (0x20000) channel.
    private void handlePxcConnection(Socket pxc) {
        try {
            pxc.setSoTimeout(45000);
            pxc.setTcpNoDelay(true); // disable Nagle's algorithm, send immediately
            InputStream  pin  = pxc.getInputStream();
            OutputStream pout = pxc.getOutputStream();
            byte[] hdr = new byte[16];

            if (!readFully(pin, hdr, 16)) {
                log("PXC: connection closed immediately, before the first message");
                return;
            }
            ByteBuffer h = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int pType  = h.getInt(0);
            int pTotal = h.getInt(4);
            int pMagic = h.getInt(8);
            if ((pTotal ^ pType) != pMagic) { log("PXC magic error (first message)"); return; }
            int bodyLen = pTotal - 16;
            byte[] body = new byte[Math.max(0, bodyLen)];
            if (bodyLen > 0) readFully(pin, body, bodyLen);

            if (pType == 0x20000) {
                String initPreview = bodyLen > 0 ? previewBody(body) : "(empty body)";
                log("PXC P2C channel (0x20000 init, len=" + bodyLen + " body=" + initPreview + ")");
                sendPxc(pout, 0x20001, null);
                log("PXC P2C init OK (0x20000->0x20001) - proactive sending starts");
                handleP2cChannel(pin, pout);
                return;
            }

            processEcpMessage(pType, pTotal, body, bodyLen, pout);
            while (running) {
                if (!readFully(pin, hdr, 16)) {
                    log("PXC: motorcycle closed the C2P connection (clean close)");
                    break;
                }
                markMotorActivity();
                h = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
                pType  = h.getInt(0);
                pTotal = h.getInt(4);
                pMagic = h.getInt(8);
                if ((pTotal ^ pType) != pMagic) { log("PXC magic error"); break; }
                bodyLen = pTotal - 16;
                body = new byte[Math.max(0, bodyLen)];
                if (bodyLen > 0) readFully(pin, body, bodyLen);
                processEcpMessage(pType, pTotal, body, bodyLen, pout);
            }
        } catch (java.net.SocketTimeoutException e) {
            log("PXC connection timeout (port " + pxc.getPort() + ")");
        } catch (Exception e) {
            if (running) log("PXC connection error: " + e.getMessage());
        } finally {
            closeQuietly(pxc);
        }
    }

    // Live field-test feedback (2026-07-18): the motorcycle sends a heartbeat (0x70000000)
    // roughly every 1 s, which produces two log lines each time (the raw "PXC type=..."
    // header line, then the named "ECP HEARTBEAT" line) - on long tests this needlessly
    // drowns out the genuinely diagnostic messages. The periodic "Stream stat" summary
    // already indicates the connection is alive, so the heartbeat itself is no longer
    // logged.
    private static boolean isHeartbeat(int pType) {
        return pType == 0x70000000;
    }

    private void processEcpMessage(int pType, int pTotal, byte[] body, int bodyLen, OutputStream pout) throws IOException {
        if (!isHeartbeat(pType))
            log("PXC type=0x" + Integer.toHexString(pType) + " len=" + bodyLen);

        if (pType == 0x30000) {
            sendPxc(pout, 0x30001, null);
            log("PXC init OK (PXCForRV, 0x30000->0x30001)");

        } else if (pType == 0x10000) {
            sendPxc(pout, 0x10001, null);
            log("PXC init OK (ECP, 0x10000->0x10001)");

        } else if (pType == 0x10010) {
            ecpClientInfoCount++;
            log("ECP ClientInfo #" + ecpClientInfoCount);
            try { Thread.sleep(140); } catch (InterruptedException ignored) { }
            handleEcpClientInfo(body, pout);

        } else if (pType == 0x60030050) {
            if (bodyLen >= 8) {
                ByteBuffer bb = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
                int version     = bb.getInt();
                int controlType = bb.getInt();
                log("PXC RvInfo version=" + version + " ctrlType=" + controlType);
            }

        } else if (pType == 0x10450) {
            sendPxc(pout, 0x10451, buildTimeSyncReply());
            log("PXC time-sync reply sent (0x10451)");

        } else {
            if (!isHeartbeat(pType)) {
                String name = ecpMessageName(pType);
                String preview = bodyLen > 0 ? previewBody(body) : "(empty body)";
                log("PXC " + name + ": type=0x" + Integer.toHexString(pType) + " len=" + bodyLen + " body=" + preview);
            }

            if (needsAutoAck(pType)) {
                sendPxc(pout, pType + 1, null);
            }
        }
    }

    private void handleP2cChannel(InputStream pin, OutputStream pout) {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        byte[] cfgBody;
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("displayRotation", 0);
            cfg.put("width", w);
            cfg.put("height", h);
            cfg.put("enableAccessibility", false);
            cfg.put("enableAOAHid", true);
            cfg.put("mode", 2);
            cfgBody = cfg.toString().getBytes(StandardCharsets.UTF_8);
        } catch (Exception e) {
            log("P2C config JSON error: " + e.getMessage());
            return;
        }
        log("PXC P2C outgoing body (" + cfgBody.length + " B): " + new String(cfgBody, StandardCharsets.UTF_8));

        try { Thread.sleep(150); } catch (InterruptedException e) { return; }

        try {
            sendPxc(pout, 0x00020020, cfgBody);
            Log.v(TAG, "PXC P2C -> 0x20020 (" + w + "x" + h + ")");
            if (!readP2cReply(pin, "0x20020")) { reportP2cChannelDead("initial reply missing"); return; }

            int idleCycle = 0;
            while (running) {
                try { Thread.sleep(2000); } catch (InterruptedException e) { return; }

                boolean unsupportProbe = (idleCycle % 7 == 0);
                if (unsupportProbe) {
                    sendPxc(pout, 0x00000000, null);
                    Log.v(TAG, "PXC P2C -> unSupport probe (cmd=0), cycle=" + idleCycle);
                    if (!readP2cReply(pin, "unSupport probe")) {
                        reportP2cChannelDead("unSupport probe reply missing");
                        return;
                    }
                } else {
                    sendPxc(pout, 0x70000000, null);
                    Log.v(TAG, "PXC P2C -> heartbeat (0x70000000), cycle=" + idleCycle);
                    if (!readP2cReply(pin, "heartbeat")) {
                        reportP2cChannelDead("no reply to heartbeat");
                        return;
                    }
                }
                idleCycle++;
            }
        } catch (java.net.SocketTimeoutException e) {
            if (running) {
                log("PXC P2C reply timeout (the motorcycle didn't respond to what we sent)");
                reportP2cChannelDead("reply timeout");
            }
        } catch (IOException e) {
            if (running) {
                log("PXC P2C error: " + e.getMessage());
                reportP2cChannelDead("IO error: " + e.getMessage());
            }
        }
    }

    // Live field test / factory-app comparison (2026-07-19): the factory companion app
    // triggers a full shutdown IMMEDIATELY, without waiting, on a failed heartbeat on its
    // P2C channel - until now, for us this only quietly stopped this one thread, and the
    // main "connection lost" logic (connectionWatchdog/handleConnectionLost()) would only
    // notice INDIRECTLY, through the slow expiry of lastActivityAt (6 s suspicious + 15 s
    // automatic stop, about 21 s total) - and not even reliably, if some other channel
    // (e.g. a data request) gave a sign of life in the meantime. This method copies the
    // factory app's more aggressive behavior: if SPECIFICALLY this channel dies, don't
    // wait for the slow, general watchdog.
    private void reportP2cChannelDead(String reason) {
        mainHandler.post(() -> {
            if (!running) return; // already stopped/stopping - don't run this twice
            log("PXC P2C channel died (" + reason + ") - shutting down immediately, not waiting "
                + "for the general watchdog");
            handleConnectionLost();
        });
    }

    private boolean readP2cReply(InputStream pin, String context) throws IOException {
        byte[] hdr = new byte[16];
        if (!readFully(pin, hdr, 16)) {
            log("PXC P2C: motorcycle closed the connection (waiting for reply to " + context + ")");
            return false;
        }
        ByteBuffer h = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        int pType   = h.getInt(0);
        int pTotal  = h.getInt(4);
        int bodyLen = pTotal - 16;
        byte[] body = new byte[Math.max(0, bodyLen)];
        if (bodyLen > 0) readFully(pin, body, bodyLen);
        if (!"heartbeat".equals(context)) {
            String preview = bodyLen > 0 ? previewBody(body) : "(empty body)";
            log("PXC P2C <- reply (" + context + "): type=0x" + Integer.toHexString(pType)
                + " len=" + bodyLen + " body=" + preview);
        }
        markMotorActivity();
        return true;
    }

    private String previewBody(byte[] body) {
        int len = Math.min(body.length, 200);
        boolean printable = true;
        for (int i = 0; i < len; i++) {
            int b = body[i] & 0xFF;
            if (b != '\n' && b != '\r' && b != '\t' && (b < 0x20 || b > 0x7E)) { printable = false; break; }
        }
        String suffix = body.length > 200 ? "...(" + body.length + " B)" : "";
        if (printable) {
            return new String(body, 0, len, StandardCharsets.UTF_8) + suffix;
        }
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < len; i++) hex.append(String.format("%02X ", body[i]));
        return hex.toString().trim() + suffix;
    }

    private boolean needsAutoAck(int type) {
        if (type == 0x40010 || type == 0x30030 || type == 0x30020
            || type == 0x30040 || type == 0x102B0) return false;
        if ((type & 0xFF000000) == 0x60000000) return false;
        return true;
    }

    private String ecpMessageName(int type) {
        switch (type) {
            case 0x10430: return "ECP SWITCH_TO_APP_PAGE";
            case 0x10670: return "ECP OPEN_ANDROID_APP_VIRTUAL_MACHINE (video start!)";
            case 0x104B0: return "ECP CAR_SUPPORT_CMDS";
            case 0x104A0: return "ECP CAR_INFO";
            case 66480:   return "ECP CHECK_CAR_UUID";
            case 66512:   return "ECP REGISTER_CAR_UUID";
            case 66496:   return "ECP DOWNLOAD_CAR_UUID_LICENSE";
            case 66528:   return "ECP CHECK_SN";
            case 0x106A0: return "ECP CAR_ROUND_SCREEN_MIRROR_POS";
            case 0x10040: return "ECP ENABLE_DOWNLOAD_PHONE_HUD";
            // The motorcycle's OWN heartbeat to us - the same type value as what we send
            // on the P2C channel (see handleP2cChannel()'s "0x70000000" heartbeat) -
            // completely normal, arrives regularly (roughly every 1-2 s), NOT an error.
            case 0x70000000: return "ECP HEARTBEAT (from the motorcycle)";
            default:      return "unknown (type=0x" + Integer.toHexString(type) + ")";
        }
    }

    private byte[] buildTimeSyncReply() {
        JSONObject j = new JSONObject();
        try {
            long nowUtc = System.currentTimeMillis();
            java.util.TimeZone tz = java.util.TimeZone.getDefault();
            long localNaive = nowUtc + tz.getOffset(nowUtc);
            j.put("time", nowUtc);
            j.put("currentTime", localNaive);
            j.put("currentTimeZone", tz.getID());
            java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat(
                "dd.MM.yyyy HH:mm:ss:SSS", java.util.Locale.getDefault());
            j.put("dateTime", sdf.format(new java.util.Date()));
        } catch (Exception ignored) { }
        return j.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void handleEcpClientInfo(byte[] body, OutputStream pout) {
        String carHuid = "";
        int speechEngineType = 2;
        try {
            if (body.length > 0) {
                JSONObject carInfo = new JSONObject(new String(body, StandardCharsets.UTF_8));
                carHuid = carInfo.optString("HUID", "");
                speechEngineType = carInfo.optInt("supportSpeechEngine", 2);
                log("ECP ClientInfo motorcycle: sdkVersion=" + carInfo.optString("sdkVersion")
                    + " pxcVersion=" + carInfo.optString("pxcVersion")
                    + " HUID=" + carHuid
                    + " transportType=" + carInfo.optInt("transportType")
                    + " carBrand=" + carInfo.optString("carBrand")
                    + " carModel=" + carInfo.optString("carModel"));
            }
        } catch (Exception e) {
            log("ECP ClientInfo JSON parse error: " + e.getMessage());
        }

        try {
            JSONObject reply = new JSONObject();
            reply.put("pxcVersion", "1.0.2");
            reply.put("phoneUUID", EcpRsaUtil.getOrCreatePhoneUuid(this));
            reply.put("phoneBrand", android.os.Build.BRAND);
            reply.put("phoneModel", android.os.Build.MODEL);
            reply.put("phoneOsVersion", Integer.toString(android.os.Build.VERSION.SDK_INT));
            reply.put("phoneOs", "Android");
            reply.put("package", CLIENT_PACKAGE);
            reply.put("versionCode", 46);
            reply.put("token", 0);
            reply.put("pubkey", EcpRsaUtil.getPublicKeyBase64(this));
            reply.put("encryptedHUID", EcpRsaUtil.encryptHuid(this, carHuid));
            reply.put("bluetoothName", android.os.Build.MODEL);
            reply.put("supportH264IFrame", true);
            reply.put("supportFunction", 128);
            // CONFIRMED VIA LIVE MEASUREMENT (2026-09-21): this field used to hold the
            // factory app's own build fingerprint ("V:2.3(46)-3dd794f95-ONLINE", together
            // with its git hash). With our own value the motorcycle carried the whole
            // session through just the same - it's a diagnostic/telemetry field, not a
            // gate.
            // Live field-test feedback (2026-09-24): instead of a fixed "1.0", use
            // MOTO_BUILD_TIMESTAMP (see app/build.gradle - the same minute-precision build
            // timestamp also shown on the splash screen), so it's unambiguous from the log/
            // network traffic WHICH build was running - no need to bump a version number by
            // hand separately.
            reply.put("appVersionFingerPrint", "V:" + app.organicmaps.BuildConfig.MOTO_BUILD_TIMESTAMP + "-ARVAIR");
            reply.put("speechEngineType", speechEngineType);

            byte[] replyBytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            sendPxc(pout, 0x10011, replyBytes);
            log("ECP ClientInfo reply sent (0x10011, " + replyBytes.length + " B): " + reply);
        } catch (Exception e) {
            log("ECP ClientInfo reply error: " + e.getMessage());
        }
    }

    private void sendPxc(OutputStream out, int type, byte[] body) throws IOException {
        int bLen  = (body != null) ? body.length : 0;
        int total = 16 + bLen;
        byte[] packet = new byte[total];
        ByteBuffer buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(type);
        buf.putInt(total);
        buf.putInt(total ^ type);
        buf.putInt(0);
        if (bLen > 0) buf.put(body);
        out.write(packet);
        out.flush();
    }

    // ─── Device / network diagnostics ────────────────────────────────────────
    //
    // Riders report connection problems from the road with just the motocarbit.log, so the
    // log itself should answer the usual first questions (phone model, Android version, app
    // build, was the phone on another WiFi / mobile data / a VPN?) and show whether any
    // network came or went during the session - the prime suspect for the ECONNABORTED
    // handshake failures (see doHandshakeWithRetry()). Needs only ACCESS_NETWORK_STATE.

    private ConnectivityManager.NetworkCallback networkWatch;
    private ConnectivityManager.NetworkCallback defaultNetworkWatch;
    private final Map<Network, String> knownNetworks = new ConcurrentHashMap<>();

    private void logDeviceAndNetworkInfo() {
        log("Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + "), Android "
            + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")"
            + (Build.VERSION.SDK_INT >= 23 ? ", security patch " + Build.VERSION.SECURITY_PATCH : "")
            + ", app " + app.organicmaps.BuildConfig.VERSION_NAME
            + " (" + app.organicmaps.BuildConfig.VERSION_CODE + ")"
            + ", Organic Maps base " + app.organicmaps.BuildConfig.ORGANIC_MAPS_BASE);
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            Network def = Build.VERSION.SDK_INT >= 23 ? cm.getActiveNetwork() : null;
            StringBuilder sb = new StringBuilder("Phone networks at connect: ");
            Network[] all = cm.getAllNetworks();
            if (all.length == 0) sb.append("(none)");
            knownNetworks.clear();
            for (Network n : all) {
                String d = describeNetwork(cm, n);
                knownNetworks.put(n, d);
                sb.append(d);
                if (n.equals(def)) sb.append(" [default]");
                sb.append("; ");
            }
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wm != null) sb.append("phone 5GHz supported=").append(wm.is5GHzBandSupported());
            log(sb.toString());
        } catch (Exception e) {
            log("Network info unavailable (" + e.getClass().getSimpleName() + "): " + e.getMessage());
        }
    }

    // e.g. "#105 WiFi 5180MHz", "#106 Mobile", "#107 VPN", "(no-internet)" if not validated
    private static String describeNetwork(ConnectivityManager cm, Network n) {
        NetworkCapabilities c = cm.getNetworkCapabilities(n);
        if (c == null) return "#" + n + " ?";
        StringBuilder sb = new StringBuilder("#").append(n).append(' ');
        boolean any = false;
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN))       { sb.append("VPN ");      any = true; }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))      { sb.append("WiFi ");     any = true; }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))  { sb.append("Mobile ");   any = true; }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))  { sb.append("Ethernet "); any = true; }
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) { sb.append("BT ");       any = true; }
        if (!any) sb.append("other ");
        if (Build.VERSION.SDK_INT >= 29 && c.getTransportInfo() instanceof WifiInfo) {
            int f = ((WifiInfo) c.getTransportInfo()).getFrequency();
            if (f > 0) sb.append(f).append("MHz ");
        }
        if (Build.VERSION.SDK_INT >= 23
            && !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) sb.append("(no-internet)");
        return sb.toString().trim();
    }

    private void startNetworkWatch() {
        stopNetworkWatch();
        try {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            // The default request only matches non-VPN internet networks - widen it so VPNs
            // and internet-less networks (e.g. a hotspot without uplink) show up too.
            NetworkRequest req = new NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build();
            final Set<Network> initial = new java.util.HashSet<>(knownNetworks.keySet());
            networkWatch = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) {
                    // Registration replays the already existing networks - those were logged
                    // in the snapshot above, only report genuinely new ones.
                    if (initial.remove(n)) return;
                    String d = describeNetwork(cm, n);
                    knownNetworks.put(n, d);
                    logElapsed("Phone network UP: " + d);
                }
                @Override public void onLost(Network n) {
                    initial.remove(n);
                    String d = knownNetworks.remove(n);
                    logElapsed("Phone network LOST: " + (d != null ? d : "#" + n));
                }
            };
            if (Build.VERSION.SDK_INT >= 26) cm.registerNetworkCallback(req, networkWatch, mainHandler);
            else cm.registerNetworkCallback(req, networkWatch);
            if (Build.VERSION.SDK_INT >= 26) {
                defaultNetworkWatch = new ConnectivityManager.NetworkCallback() {
                    private boolean first = true;
                    @Override public void onAvailable(Network n) {
                        if (first) { first = false; return; } // the current default, already logged
                        logElapsed("Phone default network changed to " + describeNetwork(cm, n));
                    }
                };
                cm.registerDefaultNetworkCallback(defaultNetworkWatch, mainHandler);
            }
        } catch (Exception e) {
            log("Network watch unavailable (" + e.getClass().getSimpleName() + "): " + e.getMessage());
        }
    }

    private void stopNetworkWatch() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        for (ConnectivityManager.NetworkCallback cb : new ConnectivityManager.NetworkCallback[] {
                 networkWatch, defaultNetworkWatch}) {
            if (cb == null || cm == null) continue;
            try { cm.unregisterNetworkCallback(cb); } catch (Exception ignored) {}
        }
        networkWatch = defaultNetworkWatch = null;
    }

    // ─── Port 10930 handshake ─────────────────────────────────────────────────

    private static final int  HANDSHAKE_MAX_ATTEMPTS  = 5;
    private static final long HANDSHAKE_RETRY_BASE_MS = 500L;

    // Field report (2026-11-29, another rider's dashboard): the handshake connect failed
    // with ECONNABORTED ("Software caused connection abort") only ~20 ms after the WiFi
    // Direct group came up, and the session was stopped on the spot; a manual retry 15 s
    // later went through. ECONNABORTED is raised by the PHONE's own network stack (the
    // dashboard refusing would be ECONNREFUSED) - typically Android tearing sockets down
    // while the interfaces/routes are still settling right after the P2P link appears. So
    // transient connect-level failures are retried with a short, growing back-off instead of
    // giving up. A protocol-level rejection (doHandshake() returning false) is NOT retried.
    private boolean doHandshakeWithRetry(String ip) throws Exception {
        for (int attempt = 1; ; attempt++) {
            log("Handshake: " + ip + ":" + HANDSHAKE_PORT + " (packageName=" + CLIENT_PACKAGE
                + ", attempt " + attempt + "/" + HANDSHAKE_MAX_ATTEMPTS + ") ...");
            try {
                return doHandshake(ip);
            } catch (java.net.SocketException e) {
                // ConnectException / NoRouteToHostException are SocketException subclasses;
                // a connect timeout (SocketTimeoutException) is NOT, and already waited 5 s.
                if (!running || attempt >= HANDSHAKE_MAX_ATTEMPTS) throw e;
                long delay = HANDSHAKE_RETRY_BASE_MS * attempt;
                log("Handshake attempt " + attempt + " failed (" + e.getClass().getSimpleName()
                    + "): " + e.getMessage() + " - retrying in " + delay + " ms");
                Thread.sleep(delay);
                if (!running) throw e;
            }
        }
    }

    private boolean doHandshake(String ip) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(ip, HANDSHAKE_PORT), 5000);
            s.setSoTimeout(5000);

            JSONObject req = new JSONObject();
            req.put("phoneType", "Android");
            req.put("packageName", CLIENT_PACKAGE);
            byte[] body = req.toString().getBytes(StandardCharsets.UTF_8);

            int totalLen = 16 + body.length;
            int magic    = totalLen ^ HANDSHAKE_CMD;
            ByteBuffer hdr = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
            hdr.putInt(HANDSHAKE_CMD);
            hdr.putInt(totalLen);
            hdr.putInt(magic);
            hdr.putInt(0);

            OutputStream out = s.getOutputStream();
            out.write(hdr.array());
            out.write(body);
            out.flush();
            Log.d(TAG, "Handshake sent: " + req);

            InputStream in = s.getInputStream();
            byte[] rHdr = new byte[16];
            readFully(in, rHdr, 16);
            ByteBuffer rh = ByteBuffer.wrap(rHdr).order(ByteOrder.LITTLE_ENDIAN);
            int rCmd   = rh.getInt(0);
            int rTotal = rh.getInt(4);
            int rMagic = rh.getInt(8);

            if ((rTotal ^ rCmd) != rMagic) { log("Handshake: XOR magic error"); return false; }
            if (rCmd != HANDSHAKE_CMD + 1) { log("Handshake: unexpected cmd=0x" + Integer.toHexString(rCmd)); return false; }
            int bLen = rTotal - 16;
            if (bLen < 0) { log("Handshake: negative body length"); return false; }

            byte[] rBody = new byte[bLen];
            if (bLen > 0) readFully(in, rBody, bLen);

            String json = new String(rBody, StandardCharsets.UTF_8);
            Log.d(TAG, "Handshake reply: " + json);
            String status = new JSONObject(json).optString("status", "");
            if (!"true".equalsIgnoreCase(status)) {
                log("Motorcycle rejected the connection (status=" + status + ")");
                return false;
            }
            return true;
        }
    }

    // ─── Control channel ─────────────────────────────────────────────────────

    private void startCtrlHandler() {
        ctrlThread = new Thread(() -> {
            try {
                InputStream  in  = ctrlSocket.getInputStream();
                OutputStream out = ctrlSocket.getOutputStream();
                byte[] header = new byte[8];

                while (running) {
                    if (!readFully(in, header, 8)) break;
                    markMotorActivity();
                    ByteBuffer hdr = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    short cmd     = hdr.getShort(0);
                    short bodyLen = hdr.getShort(2);

                    byte[] body = new byte[Math.max(0, bodyLen)];
                    if (bodyLen > 0 && !readFully(in, body, bodyLen)) break;

                    Log.d(TAG, "CMD: 0x" + Integer.toHexString(cmd & 0xFFFF) + " len=" + bodyLen);

                    if (cmd == REQ_GET_VERSION) {
                        ByteBuffer vb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                        vb.putInt(PROTOCOL_VERSION);
                        vb.putInt(1);
                        sendCtrl(out, RLY_GET_VERSION, vb.array());
                        Log.d(TAG, "GetVersion → " + PROTOCOL_VERSION);

                    } else if (cmd == REQ_RV_CONFIG_CAPTURE) {
                        log("Config request → acknowledgement (HUID bypass)");
                        sendCtrl(out, RLY_RV_CONFIG_CAPTURE, buildConfigReply(body));

                    } else if (cmd == REQ_RV_DATA_START) {
                        logElapsed("Stream request → encoder starting");
                        sendCtrl(out, RLY_RV_DATA_START, null);
                        initEncoderAndStream();

                    } else if (cmd == REQ_HEARTBEAT) {
                        sendCtrl(out, RLY_HEARTBEAT, null);
                        Log.v(TAG, "Heartbeat");

                    } else if (cmd == REQ_SCREEN_EVENT) {
                        processScreenEvent(body, bodyLen);

                    } else {
                        log("Ctrl unknown CMD: 0x" + Integer.toHexString(cmd & 0xFFFF) + " len=" + bodyLen
                            + " body=" + (bodyLen > 0 ? previewBody(body) : "(empty body)"));
                    }
                }
            } catch (Exception e) {
                if (running) log("Ctrl error: " + e.getMessage());
                Log.e(TAG, "ctrlHandler", e);
            }
        }, "ctrl-handler");
        ctrlThread.start();
    }

    // LOGGING ONLY - see the comment on the REQ_SCREEN_EVENT constant: not yet injected
    // into the native map, first we need to see via live field testing what actually
    // arrives (e.g. on a zoom button press).
    private void processScreenEvent(byte[] body, int bodyLen) {
        if (bodyLen < 10) {
            log("Screen event: body too short (" + bodyLen + " B), can't decode");
            return;
        }
        ByteBuffer b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        short eventType = b.getShort();
        short pointX    = b.getShort();
        short pointY    = b.getShort();
        short slot      = b.getShort();
        short keyValue  = b.getShort();
        long timeSpan   = b.remaining() >= 8 ? b.getLong() : -1;
        String typeName = switch (eventType) {
            case 1 -> "UP";
            case 2 -> "DOWN";
            case 3 -> "MOVE";
            case 4 -> "KEY";
            default -> "?" + eventType;
        };
        log("Screen event: type=" + typeName + " x=" + pointX + " y=" + pointY
            + " slot=" + slot + " keyValue=0x" + Integer.toHexString(keyValue & 0xFFFF)
            + " timeSpan=" + timeSpan);
    }

    private void sendCtrl(OutputStream out, short cmd, byte[] body) throws IOException {
        int bLen = (body != null) ? body.length : 0;
        byte[] packet = new byte[8 + bLen];
        ByteBuffer buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        buf.putShort(cmd);
        buf.putShort((short) bLen);
        buf.putInt(0);
        if (bLen > 0) buf.put(body);
        out.write(packet);
        out.flush();
    }

    private byte[] buildConfigReply(byte[] motorReq) {
        int encoder = 2;
        short w = WIDTH, h = HEIGHT;
        if (motorReq != null) {
            StringBuilder hex = new StringBuilder();
            for (byte bb : motorReq) hex.append(String.format("%02x ", bb));
            log("Config request RAW body (" + motorReq.length + " B): " + hex);
        }
        if (motorReq != null && motorReq.length >= 12) {
            ByteBuffer b = ByteBuffer.wrap(motorReq).order(ByteOrder.LITTLE_ENDIAN);
            short rawW = b.getShort(0);
            short rawH = b.getShort(2);
            int wantEncoder = b.getInt(8);
            w = (short) (rawW & 0xFFF0);
            h = (short) (rawH & 0xFFF0);
            if (w <= 0) w = WIDTH;
            if (h <= 0) h = HEIGHT;
            if (wantEncoder == 1 || wantEncoder == 2 || wantEncoder == 4) encoder = wantEncoder;
        }
        // The full field layout of ReqConfigCapture is known from protocol inspection: wantFps
        // is at byte 4-7 (int), bitRate at byte 20-23 (int) - confirmed via live field
        // testing (2026-07-19, real motorcycle): the motorcycle asks for a 4,194,304 bps
        // (~4.19 Mbps) bitrate, while we were only sending 2 Mbps - this alone could explain
        // the "small changes (e.g. the clock) get too few bits" symptoms. wantFps was 0 in
        // this measurement (the motorcycle doesn't dictate a specific value) - in that case
        // the FPS constant that already proved itself in earlier live field testing is kept
        // (see the comment on the FPS field for why NOT 25).
        if (motorReq != null && motorReq.length >= 24) {
            ByteBuffer b = ByteBuffer.wrap(motorReq).order(ByteOrder.LITTLE_ENDIAN);
            int wantFps = b.getInt(4);
            int wantBitrate = b.getInt(20);
            if (wantFps > 0 && wantFps <= 60) encFps = wantFps;
            if (wantBitrate >= 500_000 && wantBitrate <= 12_000_000) encBitrate = wantBitrate;
            // The capScreenMode forceSoftEncode bit is INTENTIONALLY ignored - the choice
            // between hardware/software encoder is our own, manual decision
            // (KEY_FORCE_SOFTWARE_ENCODER), not the motorcycle's to make. The supportCodec
            // field (the int right before byte 24) is also INTENTIONALLY not used for
            // encoder selection - known from investigating the factory app, this field is
            // actually a touchscreen-quirk identifier ("Accessibility only one point
            // support"), not a video codec signal.
            log("Config motorcycle request: wantFps=" + wantFps + " wantBitrate=" + wantBitrate
                + " -> encFps=" + encFps + " encBitrate=" + encBitrate);
        }
        encW = w;
        encH = h;
        log("Config: encoder=" + encoder + " size=" + w + "x" + h);
        ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(encoder);
        buf.putShort(w);
        buf.putShort(h);
        return buf.array();
    }

    // ─── H264 encoder + data channel ──────────────────────────────────────

    // Live field-test feedback (2026-07-17): on a Huawei P30 Pro (Kirin 980) phone the
    // connection was established but a picture never appeared, and there was no trace in
    // the log of why - because up to now MotoHardwareEncoder's errors only went to logcat.
    // This guards against that: (1) on init()'s error path the ACTUAL exception is now
    // also stored in the persisted log, (2) the data-handler (see startDataHandler())
    // counts every "the motorcycle requested a frame, but the encoder gave nothing" case
    // (consecutiveStaleSinceReady) - once this reaches a small threshold, it IMMEDIATELY
    // (not after waiting a fixed timer) suspects the encoder isn't working.
    //
    // CRITICAL FIX (live field test, 2026-07-19, with the local motorcycle emulator): it
    // turned out that a PURE poll-COUNT threshold (point (2) above) isn't reliable, because
    // the "speed" depends on the MOTORCYCLE's own polling rate, which is NOT constant -
    // confirmed via the system log (logcat, CCodec tag): the hardware encoder
    // (c2.mtk.avc.encoder) takes roughly 400-450 ms before it reports the FIRST output
    // format info (this is NOT yet a finished video frame) - with the REAL motorcycle's
    // slower (~12-17 polls/s) polling rate, 8 polls meant roughly 530-660 ms, which was just
    // enough - BUT with a faster poller (e.g. the local test emulator, 60/s) 8 polls is only
    // ~130 ms, which produced a FALSE alarm even though the encoder would actually have
    // started up fine. Because of this the threshold is now also TIME-BASED
    // (STALE_MIN_ELAPSED_MS) - the poll counter ALONE is no longer enough, at least this
    // much REAL time must also have elapsed since encoderReady.
    private static final int STALE_FRAMES_TRIGGER_THRESHOLD = 8;
    private static final long STALE_MIN_ELAPSED_MS = 800;
    private static final long STALE_SAFETY_NET_MS = 6000;
    private static final String PREFS = "moto_prefs";
    private static final String KEY_FORCE_SOFTWARE_ENCODER = "force_software_encoder";

    private int consecutiveStaleSinceReady = 0;
    private long encoderReadyAtMs = 0;
    private boolean encoderRecoveryTriggered = false;

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void initEncoderAndStream() {
        firstFrameSent = false;
        consecutiveStaleSinceReady = 0;
        encoderRecoveryTriggered = false;
        // Live field-test feedback (2026-07-18): on both devices (the author's own Motorola
        // Edge 60 Pro AND a tester's Huawei VOG-L29) the software encoder gave the better,
        // smoother experience - the hardware Surface-based path occasionally (roughly every
        // 3-6 s) "freezes", then suddenly catches up all at once (this was clearly visible
        // on the clock HUD too, so it's not map/zoom-specific, but a general property of the
        // Surface mechanism). Because of this the DEFAULT is now software (the switch on the
        // connect screen can be set back to hardware by hand, if someone wants to try it).
        boolean forceSoftware = prefs().getBoolean(KEY_FORCE_SOFTWARE_ENCODER, true);
        hwEncoder = new MotoHardwareEncoder();
        if (!hwEncoder.init(encW, encH, encBitrate, encFps, forceSoftware)) {
            log("Encoder init error (" + (forceSoftware ? "software" : "hardware") + " MediaCodec): "
                + hwEncoder.getLastError());
            // Live field-test feedback (2026-07-18, Huawei VOG-L29): it turned out this
            // error path never even tried the OTHER mode when the primary encoder failed
            // IMMEDIATELY with an exception (e.g. "CodecException: Error 0x80001001") - the
            // triggerEncoderRecovery() "watchdog" only noticed the SILENT failure (starts up
            // but never produces a frame), because it was only scheduled AFTER a successful
            // init(). Here, on the exceptional error path, we try the OTHER mode RIGHT NOW,
            // synchronously, so a whole separate reconnect doesn't have to be waited for -
            // and if it succeeds, we also save it as this device's own preference.
            boolean fallbackToSoftware = !forceSoftware;
            log("Switching immediately to the " + (fallbackToSoftware ? "software" : "hardware")
                + " encoder (the primary one failed immediately)...");
            prefs().edit().putBoolean(KEY_FORCE_SOFTWARE_ENCODER, fallbackToSoftware).apply();
            hwEncoder = new MotoHardwareEncoder();
            if (!hwEncoder.init(encW, encH, encBitrate, encFps, fallbackToSoftware)) {
                log("Encoder init error (" + (fallbackToSoftware ? "software" : "hardware")
                    + " MediaCodec): " + hwEncoder.getLastError());
                hwEncoder = null;
                return;
            }
        }
        logElapsed("MediaCodec encoder ready (" + encW + "x" + encH + ", "
            + hwEncoder.getSelectedCodecName() + ") - building Presentation/VirtualDisplay");
        // The Presentation/VirtualDisplay is opened NOW, once, onto the encoder's Surface -
        // it stays alive for the entire duration of the stream session (see the comment in
        // MotoMapPresentation's file header). The actual map display (showMap) happens in
        // onDisplayChangedToCar(), which requests control through the shared DisplayManager
        // (which also properly detaches the phone's own MwmActivity, if it's currently
        // active).
        mapPresentation.open(encW, encH, hwEncoder.getInputSurface(), () -> {
            logElapsed("Presentation/native engine ready - switching to the motorcycle's display");
            // CRITICAL bug found via live field testing (2026-07-19, keep-alive
            // architecture): DisplayManager.changeDisplay(Car) is a NO-OP if its state is
            // ALREADY "Car" - this never used to cause a problem before (on a full service
            // restart), because every reconnect started with fresh DisplayManager state.
            // With the keep-alive path, however, a lingering, EARLIER (even from half a
            // minute ago) changeDisplay(Car) call's onDisplayChangedToCar() callback can run
            // out of order, LATE - result: the large speed HUD stayed stuck on the
            // motorcycle's display instead of the map, until the user manually switched
            // over. Here we ALSO call showMap() DIRECTLY, INDEPENDENTLY of the
            // DisplayManager's state machine - this is idempotent, safe even if
            // changeDisplay(Car) above actually already ran.
            mDisplayManager.changeDisplay(DisplayType.Car);
            mapPresentation.showMap(null);
        });
        encoderReady = true;
        encoderReadyAtMs = System.currentTimeMillis();
        logElapsed("Encoder OK (" + encW + "x" + encH + ") - responding to data channel requests...");

        mainHandler.postDelayed(() -> {
            if (!running || firstFrameSent) return;
            triggerEncoderRecovery("even after " + (STALE_SAFETY_NET_MS / 1000) + " s the motorcycle "
                + "never once requested an actual video frame (or never requested data at all - if "
                + "there's no \"Car/ECP data connected\" line in the log, the fault is on the "
                + "connection side, not the encoder)");
        }, STALE_SAFETY_NET_MS);
    }

    // Called when an encoder failure is detected (see above and startDataHandler()), AT
    // MOST ONCE within a single connection attempt (guarded by encoderRecoveryTriggered).
    // If we haven't already tried switching to the software encoder, we save this
    // preference and start a FULL, clean reconnect (stopAll() + start()) - we do NOT try to
    // swap the Surface live, on the fly, under the already-running Presentation/
    // VirtualDisplay, because that code was deliberately designed so the Surface stays
    // stable for the entire session (see the comment in MotoMapPresentation's file header)
    // - a clean restart is far less risky than violating that invariant. If the software
    // encoder ALSO gets stuck, we don't keep retrying automatically, to avoid an endless
    // loop.
    private void triggerEncoderRecovery(String reason) {
        if (encoderRecoveryTriggered) return;
        encoderRecoveryTriggered = true;

        mainHandler.post(() -> {
            log("WARNING - suspected encoder failure: " + reason + " (encoder=" + hwEncoder.getSelectedCodecName()
                + ", last error=" + hwEncoder.getLastError() + ")");

            boolean alreadySoftware = prefs().getBoolean(KEY_FORCE_SOFTWARE_ENCODER, false);
            if (alreadySoftware) {
                log("The software encoder got stuck too - no more automatic retries. "
                    + "This probably isn't about the encoder type, some other cause needs to be found.");
                return;
            }

            log("Automatically switching to the software encoder, starting a full reconnect...");
            prefs().edit().putBoolean(KEY_FORCE_SOFTWARE_ENCODER, true).apply();
            final String ip = motorIp;
            final long startMs = connectStartElapsedMs;
            stopAll();
            mainHandler.postDelayed(() -> MotoStreamService.start(MotoStreamService.this, ip, startMs), 800);
        });
    }

    // Diagnostics for the "choppy picture" complaint (live field test, 2026-07-15): since
    // the REQ_RV_DATA_NEXT poll comes from the motorcycle (pull model), without this there's
    // no way to tell whether the stutter is caused by the motorcycle's slow/uneven polling,
    // our own FPS limit, or the map itself not drawing a new frame often enough
    // (drainEncodedFrame returns empty even though the throttle would already allow it).
    // Through AppLog (see log()) this also ends up in the arvair.log FILE, so it can be
    // reviewed AFTER a multi-hour ride without USB access - that's why we run this on a
    // 30 s window (not 5 s): AppLog is capped at 500 lines, and at 30 s intervals that
    // allows roughly 4+ hours of history without losing anything.
    private static final long STATS_WINDOW_MS = 30_000;

    private void startDataHandler() {
        dataThread = new Thread(() -> {
            byte[] header  = new byte[8];
            long minIntervalMs = 1000L / encFps;
            long lastEncodeAt = 0L;
            long statsWindowStart = System.currentTimeMillis();
            int statsPolls = 0, statsRealFrames = 0, statsThrottled = 0, statsStale = 0;
            try {
                InputStream in = dataSocket.getInputStream();
                while (running) {
                    if (!readFully(in, header, 8)) {
                        log("Data channel: motorcycle closed the connection");
                        break;
                    }
                    markMotorActivity();
                    ByteBuffer hdr = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
                    short cmdType = hdr.getShort(0);
                    short cmdLen  = hdr.getShort(2);
                    byte[] body = new byte[Math.max(0, cmdLen)];
                    if (cmdLen > 0 && !readFully(in, body, cmdLen)) break;

                    if (cmdType == REQ_RV_DATA_NEXT) {
                        long now = System.currentTimeMillis();
                        statsPolls++;
                        if (!encoderReady || now - lastEncodeAt < minIntervalMs) {
                            statsThrottled++;
                            writeVideoZero();
                        } else {
                            lastEncodeAt = now;
                            // The Presentation (map OR HUD, see MotoMapPresentation) draws
                            // continuously - for a hardware (Surface-based) encoder this
                            // goes directly to the encoder's Surface, nothing to do here.
                            // For a software (buffer-based) encoder, though, the Presentation
                            // draws into an intermediate ImageReader, and pumpFrame() reads
                            // the latest RGBA frame from there, converts it to YUV420, and
                            // feeds it into the encoder by hand - see the comment in
                            // MotoHardwareEncoder. In hardware mode this call is a no-op.
                            hwEncoder.pumpFrame();
                            byte[] encodedFrame = hwEncoder.drainEncodedFrame();
                            if (encodedFrame != null && encodedFrame.length > 0) {
                                statsRealFrames++;
                                if (!firstFrameSent) {
                                    firstFrameSent = true;
                                    logElapsed("First video frame sent to the motorcycle (" + encodedFrame.length + " B) - live image from here on");
                                }
                                debugCaptureFrame(encodedFrame);
                                writeVideoFrame(encodedFrame, encodedFrame.length);
                                Log.v(TAG, "Data frame -> " + encodedFrame.length + " B");
                            } else {
                                statsStale++;
                                writeVideoZero();
                                // See the comment on triggerEncoderRecovery(): if the
                                // motorcycle GENUINELY requests data but the encoder never
                                // returns anything, this needs to be noticed quickly (not
                                // after waiting a fixed timer).
                                if (!firstFrameSent) {
                                    consecutiveStaleSinceReady++;
                                    long elapsedSinceReady = now - encoderReadyAtMs;
                                    if (consecutiveStaleSinceReady >= STALE_FRAMES_TRIGGER_THRESHOLD
                                            && elapsedSinceReady >= STALE_MIN_ELAPSED_MS) {
                                        triggerEncoderRecovery("the motorcycle requested a frame "
                                            + consecutiveStaleSinceReady + " times within " + elapsedSinceReady
                                            + " ms, but the encoder never once produced a real one");
                                    }
                                }
                            }
                        }
                        if (now - statsWindowStart >= STATS_WINDOW_MS) {
                            double sec = (now - statsWindowStart) / 1000.0;
                            log(String.format(java.util.Locale.US,
                                "Stream stat: motorcycle polls=%.1f/s, real frames=%.1f/s, "
                                    + "skipped due to throttle=%d, map gave nothing new=%d",
                                statsPolls / sec, statsRealFrames / sec, statsThrottled, statsStale));
                            statsWindowStart = now;
                            statsPolls = statsRealFrames = statsThrottled = statsStale = 0;
                        }
                    } else {
                        Log.w(TAG, "Data channel unknown CMD: 0x" + Integer.toHexString(cmdType & 0xFFFF) + " len=" + cmdLen);
                        writeVideoZero();
                    }
                }
            } catch (Exception e) {
                if (running) log("Data channel error: " + e.getMessage());
            }
        }, "data-handler");
        dataThread.start();
    }

    // Temporary diagnostic tool (2026-07-12): after switching to the hardware MediaCodec
    // encoder, color corruption + green striping appeared on the motorcycle's display.
    // Instead of guessing further, we save the RAW H.264 output of the first few seconds
    // to a file, so it can be checked on a PC with ffplay whether the encoded data itself
    // is broken, or only the display/decoding on the motorcycle's side is at fault.
    private java.io.FileOutputStream debugCaptureStream;
    private int debugFramesLeft = 150; // kb. 6 mp 25 FPS-en
    private boolean debugCaptureDone = false;

    private void debugCaptureFrame(byte[] frame) {
        if (debugCaptureDone) return;
        try {
            if (debugCaptureStream == null) {
                java.io.File f = new java.io.File(getExternalFilesDir(null), "moto_debug.h264");
                debugCaptureStream = new java.io.FileOutputStream(f);
                log("Diagnostic H.264 capture starting: " + f.getAbsolutePath());
            }
            debugCaptureStream.write(frame);
            if (--debugFramesLeft <= 0) {
                debugCaptureStream.close();
                debugCaptureStream = null;
                debugCaptureDone = true;
                log("Diagnostic H.264 capture finished (150 frames)");
            }
        } catch (Exception e) {
            Log.w(TAG, "debugCaptureFrame error: " + e.getMessage());
            debugCaptureDone = true;
        }
    }

    private void writeVideoFrame(byte[] payload, int size) throws IOException {
        byte[] packet = new byte[4 + 8 + size];
        ByteBuffer buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        buf.putInt(size + 8);
        buf.putLong(android.os.SystemClock.elapsedRealtime());
        buf.put(payload, 0, size);
        dataOut.write(packet);
        dataOut.flush();
    }

    private void writeVideoZero() throws IOException {
        dataOut.write(new byte[4]);
        dataOut.flush();
    }

    // A simple HUD that refreshes with live data (speed, altitude, next turn) - shown by
    // MotoMapPresentation as its own View, we only refresh the data on it roughly every 1 s.
    //
    // CRITICAL (confirmed via a live crash, 2026-07-12): native Framework calls
    // (nativeGetRouteFollowingInfo) must ONLY ever be made on the main thread. The native
    // routing engine is NOT thread-safe for such queries from a thread other than the main
    // one - right when navigation was starting, exactly as the native RoutingSession was
    // changing state, this caused an "assertion false failed" SIGABRT crash
    // (routing_session.cpp:163, RoutingSession::IsActive()). This Runnable already runs on
    // the main thread (mainHandler), so it's safe.
    // ELIMINATED BUG (reported via live field testing, 2026-07-13): this Runnable used to
    // keep the LAST SUCCESSFULLY calculated speed text as a "fallback" default value (in a
    // separate hudSpeedText field) on every single cycle - if even ONE SINGLE GPS fix didn't
    // contain a speed field (loc.hasSpeed()==false, which is common e.g. with
    // network-based fallback positioning), or if positioning stopped entirely/stopped
    // updating, this old number stayed stuck on the display forever - this caused the "the
    // km/h doesn't update, it just shows the last value" symptom. The fix: on every cycle we
    // decide FRESH, without any fallback, what to display, and we also check the fix's AGE
    // (not just its existence) - if the most recently known location data is older than
    // 10 s, we'd rather show "--" than a value from minutes ago that falsely looks "live".
    private static final long HUD_LOCATION_MAX_AGE_MS = 10_000L;

    private final Runnable hudDataRefresh = new Runnable() {
        @Override
        public void run() {
            if (!running) return; // the stream stopped - this Runnable stops itself

            String speedText = "--";
            String altText = null;
            // User bug report (2026-12-14): with miles selected in the settings the HUD still
            // showed km/h - follow Organic Maps' own unit setting (metric / imperial).
            final boolean imperial =
                app.organicmaps.sdk.settings.UnitLocale.getUnits() == app.organicmaps.sdk.settings.UnitLocale.UNITS_FOOT;
            try {
                android.location.Location loc = MwmApplication.from(MotoStreamService.this)
                    .getLocationHelper().getSavedLocation();
                long ageMs = (loc != null)
                    ? android.os.SystemClock.elapsedRealtime() - loc.getElapsedRealtimeNanos() / 1_000_000L
                    : Long.MAX_VALUE;
                if (loc != null && ageMs < HUD_LOCATION_MAX_AGE_MS) {
                    if (loc.hasSpeed())
                        speedText = String.format(java.util.Locale.getDefault(), "%.0f",
                            loc.getSpeed() * (imperial ? 2.2369363 : 3.6)); // m/s -> mph / km/h
                    if (loc.hasAltitude())
                        altText = imperial
                            ? String.format(java.util.Locale.getDefault(), "%.0f ft", loc.getAltitude() / 0.3048)
                            : String.format(java.util.Locale.getDefault(), "%.0f m", loc.getAltitude());
                }
            } catch (Exception ignored) { }

            String navArrow = null;
            String navDistance = null;
            try {
                if (app.organicmaps.sdk.routing.RoutingController.get().isNavigating()) {
                    app.organicmaps.sdk.routing.RoutingInfo info = app.organicmaps.sdk.Framework.nativeGetRouteFollowingInfo();
                    if (info != null) {
                        navArrow = carDirectionArrow(info.carDirection);
                        navDistance = info.distToTurn.toString();
                    }
                }
            } catch (Exception ignored) { }
            mapPresentation.updateHud(speedText, imperial, altText, navArrow, navDistance);

            mainHandler.postDelayed(this, 1000);
        }
    };

    private String carDirectionArrow(app.organicmaps.sdk.routing.CarDirection dir) {
        switch (dir) {
            case TurnRight: case TurnSharpRight: return "→";       // →
            case TurnSlightRight: case ExitHighwayToRight: return "↗"; // ↗
            case TurnLeft: case TurnSharpLeft: return "←";         // ←
            case TurnSlightLeft: case ExitHighwayToLeft: return "↖"; // ↖
            case UTurnLeft: return "↶";                            // ↶
            case UTurnRight: return "↷";                           // ↷
            case EnterRoundAbout: case StayOnRoundAbout: case LeaveRoundAbout: return "⟳"; // ⟳
            case GoStraight: case NoTurn: return "↑";              // ↑
            case ReachedYourDestination: return "⚑";               // ⚑
            default: return "↑";
        }
    }

    // ─── Cleanup ────────────────────────────────────────────────────────────

    private void stopAll() {
        // Every shutdown path explicitly calls this BEFORE calling stopSelf() - but
        // stopSelf() also triggers onDestroy() on its own, which ALSO calls this (observed
        // via live field testing, 2026-07-19: two "Stopped" log lines for a single
        // disconnect button press, 23 ms apart). This was harmless on its own (cleanup is
        // idempotent), but here we permanently rule out the duplication.
        if (!running) return;
        running = false;
        sServiceRunning = false;
        if (sLastConnectionLive) {
            sLastConnectionLive = false;
            mapPresentation.setConnectionLive(false);
            ConnectionListener l = sConnectionListener;
            if (l != null) l.onConnectionLive(false);
        }
        if (dataThread    != null) { dataThread.interrupt();    dataThread    = null; }
        if (ctrlThread    != null) { ctrlThread.interrupt();    ctrlThread    = null; }
        if (pxcThread     != null) { pxcThread.interrupt();     pxcThread     = null; }
        if (mainThread    != null) { mainThread.interrupt();    mainThread    = null; }
        // Order matters: first let the Presentation/VirtualDisplay release the encoder's
        // Surface, only then is it safe to release the encoder itself (and with it, the
        // Surface).
        mapPresentation.close();
        if (encoderReady) {
            if (hwEncoder != null) { hwEncoder.release(); hwEncoder = null; }
            encoderReady = false;
        }
        closeQuietly(ctrlSocket);  closeQuietly(dataSocket);
        closeQuietly(ctrlServer);  closeQuietly(dataServer);  closeQuietly(pxcServer);
        closeQuietly(carCtrlServer); closeQuietly(carDataServer);
        // CRITICAL bug found via live field testing (2026-07-19, after introducing the
        // "keep-alive" architecture): the ctrlStarted/dataStarted AtomicBooleans live for
        // the entire lifetime of the SERVICE INSTANCE, not of each individual connection
        // session - since the instance now stays alive even after a disconnect (no more
        // stopSelf()), these "a handler is already running" locks NEVER got released after
        // the first successful connection, so EVERY further reconnect silently dropped its
        // ctrl/data connection ("an active ctrl-handler is already running") - the
        // motorcycle's WiFi icon was live, but a picture never came. These must be reset on
        // every shutdown, so a fresh accept-loop can accept a connection again.
        ctrlStarted.set(false);
        dataStarted.set(false);
        stopNetworkWatch();
        ctrlSocket = dataSocket = null;
        ctrlServer = dataServer = pxcServer = null;
        carCtrlServer = carDataServer = null;
        // CRITICAL gap found via live field testing (2026-07-19): until now this method
        // (unlike the user-facing MotoConnectActivity.disconnectAll()) NEVER tore down the
        // WiFi Direct P2P GROUP itself - we only closed our own TCP connections. Live
        // observation: after the automatic shutdown following a lost connection, the
        // motorcycle's display still showed the "connected" WiFi icon - from the
        // motorcycle's point of view the group was still alive. Because of this, a reconnect
        // attempt starting right afterwards tried to re-invite a device it thought was
        // ALREADY "connected", which the motorcycle rejected ("Invitation result
        // INFORMATION_IS_CURRENTLY_UNAVAILABLE"). Here we explicitly tear down the group on
        // the SHARED (MotoWifiDirectScanner's) Channel, so the motorcycle also correctly
        // sees the disconnect before anything tries to reconnect.
        MotoWifiDirectScanner scanner = MotoWifiDirectScanner.get(this);
        WifiP2pManager p2pManager = scanner.getManager();
        WifiP2pManager.Channel p2pChannel = scanner.getChannel();
        if (p2pManager != null && p2pChannel != null) {
            p2pManager.cancelConnect(p2pChannel, null);
            p2pManager.removeGroup(p2pChannel, null);
        }
        // The motorcycle will soon leave the WiFi Direct group, i.e. become discoverable
        // again - don't wait for the background discovery's periodic cycle, start a fresh
        // one immediately, so the next "Reconnect" button press already has a ready result.
        scanner.restartDiscoveryNow();
        // "Automatically reconnect on connection loss" setting - INTENTIONALLY only when
        // handleConnectionLost() initiated the shutdown (connection loss), not on a
        // user-initiated disconnect (see the comment on connectionLostAutoStop).
        //
        // Called with a DELAY (race condition found via live field testing, 2026-07-19):
        // in the connection-loss case, this stopAll() runs FROM INSIDE
        // mapPresentation.showHud()'s callback, which ITSELF is, at this very moment,
        // switching the phone's own MwmActivity back to the foreground
        // (onTaskFinishedCallback.run() runs immediately BEFORE it). If we tried to start
        // MotoConnectActivity IMMEDIATELY, synchronously, Android's Activity-stack
        // management got into a race condition with this simultaneous MwmActivity-to-
        // foreground switch - the freshly started MotoConnectActivity was destroyed almost
        // instantly (onCreate() didn't even get to run meaningfully) before it could do
        // anything. A short delay lets the screen switch finish before we try to start the
        // automatic connection on top of it.
        if (connectionLostAutoStop) {
            mainHandler.postDelayed(() -> MotoConnectActivity.autoConnectIfEnabled(this,
                MotoConnectActivity.KEY_AUTO_RECONNECT_ON_LOSS), 1500);
        }
        log("Stopped");
    }

    // ─── Helpers ────────────────────────────────────────────────────────────────

    private boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int read = 0;
        while (read < len) {
            int n;
            try {
                n = in.read(buf, read, len - read);
            } catch (java.net.SocketTimeoutException e) {
                if (read > 0) {
                    log("readFully timeout: only " + read + "/" + len + " bytes received, hex=" + bytesToHex(buf, read));
                }
                throw e;
            }
            if (n < 0) return false;
            read += n;
        }
        return true;
    }

    private static String bytesToHex(byte[] buf, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append(String.format("%02X ", buf[i]));
        return sb.toString().trim();
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) try { c.close(); } catch (Exception ignored) {}
    }

    private void log(String msg) {
        String line = AppLog.add(msg); // timestamped line - see AppLog.add()
        Log.d(TAG, msg);
        mainHandler.post(() -> {
            StatusListener listener = sListener;
            if (listener != null) listener.onStatus(line);
        });
    }
}
