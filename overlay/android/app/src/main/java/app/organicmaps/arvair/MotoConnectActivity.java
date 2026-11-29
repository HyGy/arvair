package app.organicmaps.arvair;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.EdgeToEdge;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.activity.result.ActivityResultLauncher;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanIntentResult;
import com.journeyapps.barcodescanner.ScanOptions;
import java.net.URL;
import java.net.URLDecoder;
import java.util.LinkedHashMap;
import java.util.Map;

public class MotoConnectActivity extends AppCompatActivity
    implements MotoWifiDirectScanner.MatchListener, MotoStreamService.StatusListener {

    private static final String TAG = "MotoDisplay";
    private static final String PREFS     = "moto_prefs";
    private static final String KEY_SSID  = "motor_ssid";
    private static final String KEY_PWD   = "motor_pwd";
    private static final String KEY_NAME  = "motor_name";
    private static final String KEY_SN    = "motor_sn";
    private static final String KEY_MAC   = "motor_mac";
    // Live field-test feedback (2026-09-23): the "name" coming from the QR code (e.g.
    // "DIRECT-XX-XX-000000") is a technical, SSID-based identifier, not a human name - the
    // motorcycle's own ECP ClientInfo response also returns the carBrand/carModel fields
    // empty, so the dashboard itself doesn't provide a friendly name. This key stores a
    // USER-EDITABLE nickname (e.g. "My motorcycle") - see getMotorDisplayLabel()/
    // showNicknameDialog().
    private static final String KEY_NICKNAME = "motor_nickname";
    // Switch for automatic background discovery (see MotoWifiDirectScanner,
    // MwmApplication.onCreate() - it ALREADY starts at app launch, not just on this
    // screen) - user-toggleable, ON by default.
    private static final String KEY_AUTO_DISCOVERY = "auto_discovery_enabled";
    // Automatic connect at app (process) startup if there's a saved motorcycle (see
    // autoConnectIfEnabled(), MwmApplication.onCreate()) - OFF by default, because not
    // every user wants the app to try connecting to the motorcycle on its own when they
    // just want to look at the map.
    public static final String KEY_AUTO_CONNECT_ON_STARTUP = "auto_connect_on_startup";
    // Automatic reconnect if the connection to the motorcycle drops while streaming
    // (see MotoStreamService.handleConnectionLost()/stopAll()) - OFF by default, for the
    // same reason.
    public static final String KEY_AUTO_RECONNECT_ON_LOSS = "auto_reconnect_on_loss";
    // This extra is set on the Intent when this Activity starts automatically (not from
    // a user button press) - see autoConnectIfEnabled().
    private static final String EXTRA_AUTO_CONNECT = "auto_connect_trigger";
    // Live field-test feedback (2026-07-19): wifiP2pManager.connect() successfully
    // STARTING (onSuccess) does NOT guarantee the connection actually gets established - in
    // one real case the system log showed an "Invitation result
    // INFORMATION_IS_CURRENTLY_UNAVAILABLE" error (the motorcycle's own WiFi Direct state
    // hadn't yet recovered from a connection that had just been closed), for which we had
    // NO timeout monitoring at all up to this point - the code would have waited forever
    // for a WIFI_P2P_CONNECTION_CHANGED (groupFormed=true) message that never arrives. This
    // trio of constants fills in that missing time limit, and also provides a few retries
    // for automatic (notification-tap) connects.
    private static final long CONNECT_COMPLETE_TIMEOUT_MS = 20000;
    private static final long AUTO_RETRY_DELAY_MS = 15000;
    private static final int MAX_AUTO_RETRIES = 3;
    private boolean autoConnectMode = false;
    private int autoRetryCount = 0;
    // The same key that MotoStreamService also uses (see there) - here it's just read/
    // written as a manual test switch, the actual encoder-selection logic lives there.
    private static final String KEY_FORCE_SOFTWARE_ENCODER = "force_software_encoder";
    // Developer switch (only visible in debug builds) - see emulatorReconnectSwitch.
    private static final String KEY_DEBUG_EMULATOR_RECONNECT = "debug_emulator_reconnect";
    private static final String DEBUG_EMULATOR_IP = "127.0.0.1";
    // Orange - intentionally NOT red: on this screen red means "Disconnect"/error, but
    // this isn't an error, it's an active developer mode.
    private static final int EMULATOR_WARNING_COLOR = 0xFFF57C00;
    private static final int    REQ_PERM  = 100;
    // The factory app waits about this long too for the device known from the QR code to
    // show up in the peer list.
    private static final long   P2P_MATCH_TIMEOUT_MS = 20000;

    // The QR URL prefix we recognize
    private static final String QR_PREFIX = "http://www.carbit.com.cn";

    private WifiManager wifiManager;

    // Real WiFi Direct (WifiP2pManager) - the factory companion app also uses this,
    // confirmed via investigation. The factory app does NOT use "fast connect"
    // (setNetworkName+setPassphrase), it uses real peer discovery instead.
    // The actual discovery/peer-matching runs in the app-level MotoWifiDirectScanner
    // singleton (see there) - this Activity only uses the SAME Channel for the connect()
    // call and for observing WIFI_P2P_CONNECTION_CHANGED.
    private WifiP2pManager wifiP2pManager;
    private WifiP2pManager.Channel wifiP2pChannel;
    private BroadcastReceiver wifiP2pReceiver;
    private boolean wifiP2pReceiverRegistered = false;
    private boolean streamStartedForThisConnect = false;

    // The match target coming from the QR code (this is the name we search for in the peer list)
    private String pendingDeviceName;
    private boolean p2pConnectAttempted = false;
    private long connectAttemptStartMs = 0L;
    // Whether the user actually requested the connection (button/QR) - while false, an
    // onDeviceMatched() hit does NOT lead to an automatic connect (see onCreate(), where we
    // register as a MatchListener on MotoWifiDirectScanner).
    private boolean connectRequested = false;
    private final Handler p2pHandler = new Handler(Looper.getMainLooper());

    // Live field-test feedback (2026-07-17): after many consecutive "code: 0" connect
    // failures, the WifiP2pManager channel can get stuck in the system, previously only a
    // reboot fixed it - see MotoWifiDirectScanner.resetChannel(). We watch this counter: if
    // this many consecutive failures occur, we automatically request a fresh channel
    // before passing the error on to the user.
    private static final int CONSECUTIVE_FAILURES_BEFORE_CHANNEL_RESET = 3;
    private int consecutiveConnectFailures = 0;

    // Legacy (Android < 10) WiFi listener
    private BroadcastReceiver wifiReceiver;
    private boolean wifiReceiverRegistered = false;

    private TextView statusText;
    private TextView savedMotorLabel;
    private android.widget.ImageButton renameMotorBtn;
    private Button reconnectBtn;
    private android.widget.ScrollView connectScrollView;
    // Previously statusText always overwrote itself with the LATEST message - per live
    // user feedback ("I suddenly don't see anything"), this meant that a fast, multi-step
    // process's (e.g. reconnecting) intermediate messages flashed past each other before
    // they could be read. Now we COLLECT all the messages, and automatically scroll to the
    // bottom on every new line.
    private final StringBuilder debugLog = new StringBuilder();

    private final ActivityResultLauncher<ScanOptions> qrLauncher =
        registerForActivityResult(new ScanContract(), this::onQrResult);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // The same edge-to-edge / system-bar handling that BaseMwmFragmentActivity also
        // uses on every regular screen - a bug found via live field testing (2026-07-13):
        // without this the top button overlapped the display cutout/camera hole on some
        // phones, and the native "force dark" conversion also drew strange, overlapping
        // dark boxes behind the background-less TextViews.
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        setContentView(app.organicmaps.R.layout.activity_moto_connect);

        // The android:forceDarkAllowed="false" set on the layout XML (activity_moto_connect.xml
        // root) alone was NOT enough - confirmed via live field testing (2026-07-14) that the
        // static "Debug log" label still showed a dark-green, boxed distortion behind the
        // letters even with that set. This call disables it on the ACTUALLY rendered
        // DecorView (window level), which is the documented, reliable way to do it - rather
        // than relying on some inner ViewGroup whose inheritance/timing was uncertain.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getWindow().getDecorView().setForceDarkAllowed(false);
        }

        statusText       = findViewById(app.organicmaps.R.id.statusText);
        savedMotorLabel  = findViewById(app.organicmaps.R.id.savedMotorLabel);
        renameMotorBtn   = findViewById(app.organicmaps.R.id.renameMotorBtn);
        reconnectBtn     = findViewById(app.organicmaps.R.id.reconnectBtn);
        connectScrollView = findViewById(app.organicmaps.R.id.connectScrollView);

        // Live field-test feedback (2026-09-23): the "✎" mark tacked onto the end of the
        // label wasn't distinctive/tappable enough - now a real, standalone button (see
        // renameMotorBtn in the XML), which only shows up if there's a saved motorcycle
        // (see refreshSavedMotorUi()).
        renameMotorBtn.setOnClickListener(v -> showNicknameDialog());

        wifiManager = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        // We use the SAME Manager/Channel pair that MotoWifiDirectScanner (the app-level
        // singleton) also uses - so there's only ONE WiFi Direct channel in the whole app,
        // no race/conflict between two separate Channels.
        MotoWifiDirectScanner scanner = MotoWifiDirectScanner.get(this);
        wifiP2pManager = scanner.getManager();
        wifiP2pChannel = scanner.getChannel();

        AppLog.init(this);
        // Live field-test feedback (2026-07-17): debugLog used to ALWAYS start out empty
        // with a fresh Activity instance (e.g. after reopening the screen or restarting the
        // phone), while the service kept running in the background - so it looked like the
        // log had "disappeared", when really AppLog's already-existing history (read back
        // from file) just hadn't been loaded (see AppLog.init()/loadFromFile()). With this,
        // the logs persist on screen across restarts too.
        String priorLog = AppLog.getText().stripTrailing();
        if (!priorLog.isEmpty()) {
            debugLog.append(priorLog);
            statusText.setText(debugLog.toString());
        }

        ((Button) findViewById(app.organicmaps.R.id.qrScanBtn)).setOnClickListener(v -> startQrScan());
        reconnectBtn.setOnClickListener(v -> {
            // Manual button press - don't let a possibly still-running automatic retry
            // cycle from an older attempt keep going.
            autoConnectMode = false;
            autoRetryCount = 0;
            reconnectSaved();
        });
        ((Button) findViewById(app.organicmaps.R.id.disconnectBtn)).setOnClickListener(v -> confirmDisconnect());
        findViewById(app.organicmaps.R.id.debugCopyBtn).setOnClickListener(v -> copyDebugLogToClipboard());
        findViewById(app.organicmaps.R.id.debugClearBtn).setOnClickListener(v -> clearDebugLog());

        android.widget.Switch autoDiscoverySwitch = findViewById(app.organicmaps.R.id.autoDiscoverySwitch);
        autoDiscoverySwitch.setChecked(prefs().getBoolean(KEY_AUTO_DISCOVERY, true));
        autoDiscoverySwitch.setOnCheckedChangeListener((btn, checked) -> {
            prefs().edit().putBoolean(KEY_AUTO_DISCOVERY, checked).apply();
            scanner.refreshEnabledState();
        });

        // Both new switches are OFF by default - see the comment on the keys - not every
        // user wants the app to connect/retry on its own.
        android.widget.Switch autoConnectStartupSwitch = findViewById(app.organicmaps.R.id.autoConnectStartupSwitch);
        autoConnectStartupSwitch.setChecked(prefs().getBoolean(KEY_AUTO_CONNECT_ON_STARTUP, false));
        autoConnectStartupSwitch.setOnCheckedChangeListener((btn, checked) ->
            prefs().edit().putBoolean(KEY_AUTO_CONNECT_ON_STARTUP, checked).apply());

        android.widget.Switch autoReconnectLossSwitch = findViewById(app.organicmaps.R.id.autoReconnectLossSwitch);
        autoReconnectLossSwitch.setChecked(prefs().getBoolean(KEY_AUTO_RECONNECT_ON_LOSS, false));
        autoReconnectLossSwitch.setOnCheckedChangeListener((btn, checked) ->
            prefs().edit().putBoolean(KEY_AUTO_RECONNECT_ON_LOSS, checked).apply());

        // Live field-test feedback (2026-07-18): the software encoder path was broken on
        // another manufacturer's phone, but this was only discovered via REMOTE testing,
        // not on our own, already-proven phone - this switch lets the software path be
        // manually tested even on an already-proven (hardware-working) phone, without
        // having to wait for a real hardware encoder failure. It writes the same
        // SharedPreferences key that MotoStreamService's automatic hardware->software
        // fallback also uses (see the "force_software_encoder" key there) - the two don't
        // conflict, the manual switch just overrides the automatically-learned state.
        // Live field-test feedback (2026-07-18): the software encoder turned out to be
        // better (smoother, faster) on both devices tested so far - see MotoStreamService's
        // similar comment - so the default is now software.
        android.widget.Switch forceSoftwareEncoderSwitch = findViewById(app.organicmaps.R.id.forceSoftwareEncoderSwitch);
        forceSoftwareEncoderSwitch.setChecked(prefs().getBoolean(KEY_FORCE_SOFTWARE_ENCODER, true));
        forceSoftwareEncoderSwitch.setOnCheckedChangeListener((btn, checked) ->
            prefs().edit().putBoolean(KEY_FORCE_SOFTWARE_ENCODER, checked).apply());

        setupDisplaySettings();
        setupUpdateSettings();

        // Live field-test feedback (2026-07-18): developer testing with the local
        // motorcycle emulator (see the RIEJU Aventura Rally 307 working directory,
        // motor-emulator/) previously always required manually sending the DEBUG_CONNECT
        // broadcast via adb (see MotoDebugBridge.java) - with this switch the Reconnect
        // button connects directly to the emulator (127.0.0.1), without WiFi Direct/a real
        // motorcycle, no need to run an adb command for every test. ONLY visible in debug
        // builds.
        View emulatorReconnectRow = findViewById(app.organicmaps.R.id.emulatorReconnectRow);
        if (app.organicmaps.BuildConfig.DEBUG) {
            emulatorReconnectRow.setVisibility(View.VISIBLE);
            android.widget.Switch emulatorReconnectSwitch = findViewById(app.organicmaps.R.id.emulatorReconnectSwitch);
            emulatorReconnectSwitch.setChecked(prefs().getBoolean(KEY_DEBUG_EMULATOR_RECONNECT, false));
            emulatorReconnectSwitch.setOnCheckedChangeListener((btn, checked) -> {
                prefs().edit().putBoolean(KEY_DEBUG_EMULATOR_RECONNECT, checked).apply();
                // The Reconnect button's label/color reflect this switch - refresh
                // it immediately, so its effect is visible right away on toggle.
                refreshSavedMotorUi();
            });
        } else {
            emulatorReconnectRow.setVisibility(View.GONE);
        }

        // Subscribe to background-scanner matches - if it already found a matching
        // motorcycle, it notifies IMMEDIATELY (see MotoWifiDirectScanner.addListener()), so
        // if the user just pressed "Reconnect", there's nothing to wait for.
        scanner.addListener(this);
        scanner.refreshEnabledState();

        refreshSavedMotorUi();

        // If this Activity was started due to an automatic (not user-button-press)
        // connect attempt - see autoConnectIfEnabled() - now that the initialization above
        // (wifiP2pManager/Channel, permission prep) is done, we call the same method the
        // user would trigger with the button.
        if (getIntent().getBooleanExtra(EXTRA_AUTO_CONNECT, false)) {
            NotificationManagerCompat.from(this).cancel(AUTO_CONNECT_NOTIFICATION_ID);
            log("Starting automatic connection attempt (notification tapped)...");
            autoConnectMode = true;
            autoRetryCount = 0;
            reconnectSaved();
        }
    }

    private static final int AUTO_CONNECT_NOTIFICATION_ID = 778899;
    private static final String AUTO_CONNECT_CHANNEL_ID = "moto_auto_connect";

    // Called by the caller (MwmApplication.onCreate() at app startup,
    // MotoStreamService.stopAll() after a lost connection) - CHECKS the given setting
    // key, and only does anything if the corresponding "automatic" switch is on, there's
    // a saved motorcycle, and MotoStreamService isn't running/connecting YET.
    //
    // CRITICAL CHANGE (an Android restriction found via live field testing, 2026-07-19):
    // this PREVIOUSLY started this Activity directly, which then tried to start the
    // MotoStreamService foreground service from an async callback AFTER the WiFi Direct
    // connection was established - Android 12+ does NOT allow this without a real user
    // interaction (a tap), and the resulting, uncaught
    // ForegroundServiceStartNotAllowedException crashed the WHOLE app process, which
    // restarted, which tried again - an infinite crash loop. Now we only post a
    // NOTIFICATION - tapping it is a REAL user gesture, which Android allows, and
    // onCreate() then runs the EXISTING, tested connection state machine
    // (reconnectSaved()).
    public static void autoConnectIfEnabled(Context context, String prefsKey) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.getBoolean(prefsKey, false)) return;
        String ssid = p.getString(KEY_SSID, null);
        if (ssid == null) return; // no saved motorcycle
        if (MotoStreamService.isRunning()) return; // already running/connecting
        // NEW (2026-07-19, based on the factory companion app's pattern): if there's
        // ALREADY a live MotoStreamService instance (intentionally kept alive after a
        // lost connection, see MotoStreamService.stopForegroundKeepAlive()), the
        // upcoming stream start will happen DIRECTLY on that instance (a plain instance
        // method call, see MotoStreamService.start()), NOT through the restricted
        // Context.startForegroundService() - so in this case it's SAFE to start this
        // Activity directly, WITHOUT a notification/tap, completely silently. If there's
        // NO live instance (e.g. a "cold" connect at app startup), the WiFi Direct
        // connection started through the Activity would EVENTUALLY still call the
        // restricted API - that's where the notification-based, tap-required path stays.
        if (MotoStreamService.hasLiveInstance()) {
            Intent intent = new Intent(context, MotoConnectActivity.class);
            intent.putExtra(EXTRA_AUTO_CONNECT, true);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            context.startActivity(intent);
            return;
        }
        postAutoConnectNotification(context, getMotorDisplayLabel(context));
    }

    private static void postAutoConnectNotification(Context context, String label) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(AUTO_CONNECT_CHANNEL_ID,
                context.getString(app.organicmaps.R.string.moto_auto_connect_notification_channel),
                NotificationManager.IMPORTANCE_HIGH);
            nm.createNotificationChannel(channel);
        }
        Intent intent = new Intent(context, MotoConnectActivity.class);
        intent.putExtra(EXTRA_AUTO_CONNECT, true);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
            | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent pending = PendingIntent.getActivity(context, 0, intent, flags);

        Notification n = new NotificationCompat.Builder(context, AUTO_CONNECT_CHANNEL_ID)
            .setContentTitle(context.getString(app.organicmaps.R.string.moto_auto_connect_notification_title, label))
            .setContentText(context.getString(app.organicmaps.R.string.moto_auto_connect_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_mapmode)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build();
        nm.notify(AUTO_CONNECT_NOTIFICATION_ID, n);
    }

    @Override
    protected void onStart() {
        super.onStart();
        // Live field-test feedback (2026-07-17): the user found a separate,
        // log-only StreamActivity distracting/unnecessary - now we stay on this screen
        // while streaming too, MotoStreamService's status messages (encoder starting,
        // handshake, etc.) flow into the SAME debugLog as the WiFi Direct connection
        // milestones, on one continuous timeline.
        MotoStreamService.setStatusListener(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        MotoStreamService.setStatusListener(null);
    }

    // MotoStreamService's StatusListener - the received line is ALREADY AppLog-formatted
    // (timestamped, see MotoStreamService.log()), so it goes through appendLine()
    // directly rather than log(String), otherwise it would end up duplicated in the
    // AppLog file / the timestamp would be duplicated too.
    @Override
    public void onStatus(String msg) {
        appendLine(msg);
    }

    private void copyDebugLogToClipboard() {
        android.content.ClipboardManager cm =
            (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("MotoDisplay debug log", debugLog.toString()));
        toast(getString(app.organicmaps.R.string.moto_toast_log_copied));
    }

    private void clearDebugLog() {
        AppLog.clear();
        debugLog.setLength(0);
        statusText.setText("");
        toast(getString(app.organicmaps.R.string.moto_toast_log_cleared));
    }

    // --- Saved motorcycle UI ---------------------------------------------------

    // Live field-test feedback (2026-09-20): the user lost an ENTIRE multi-day
    // motorcycle trip because the emulator switch (see KEY_DEBUG_EMULATOR_RECONNECT)
    // had been left on - reconnectSaved()'s emulator branch redirected EVERY reconnect
    // (including the automatic one after a lost connection) to 127.0.0.1, which failed
    // with ECONNREFUSED, so while sitting on the motorcycle the connection NEVER came
    // back, only a fresh QR scan worked (since that goes through the parseAndConnect()
    // -> connectToMotorWifi() path, alongside the emulator check). This was clearly
    // visible in the log ("DEBUG: connecting to emulator"), but nobody reads the log
    // while riding the motorcycle - so now the BUTTON ITSELF says where it will
    // connect, with an orange background. Deliberate decision (per user request) not to
    // touch the underlying logic: the switch still redirects the automatic reconnect
    // too, it's just no longer silent about it.
    private boolean isEmulatorReconnectActive() {
        return app.organicmaps.BuildConfig.DEBUG
            && prefs().getBoolean(KEY_DEBUG_EMULATOR_RECONNECT, false);
    }

    // We don't control the length of the technical name coming from the QR code, and
    // the user-entered nickname is limited on input by the EditText's InputFilter (see
    // showNicknameDialog()) - but this truncate() still guards against long SSIDs/names
    // too, so the label/button never breaks apart on a small screen.
    private static final int MAX_NAME_PART_LEN = 24;

    private static String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) return s;
        return s.substring(0, maxLen - 1) + "…";
    }

    // Priority: user-set nickname > QR's technical name > raw SSID > generic text.
    // Public, so other screens (e.g. MapPlaceholderActivity) get the SAME display name
    // as the connect screen - the "which name to show" decision lives in one place.
    // Live field-test feedback (2026-09-23): the nickname must NOT replace the technical
    // name coming from the QR code (e.g. "DIRECT-XX-XX-000000") - the motorcycle's OWN display
    // only ever shows this technical name (it doesn't know about our nickname), so if the
    // nickname displaced it, the user couldn't match what they see in the app with what
    // they see on the motorcycle. Hence the "technical name - nickname" format - the
    // nickname only SUPPLEMENTS it, it doesn't replace it.
    public static String getMotorDisplayLabel(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String name = p.getString(KEY_NAME, null);
        if (name == null || name.isEmpty()) name = p.getString(KEY_SSID, null);
        if (name == null || name.isEmpty()) {
            return context.getString(app.organicmaps.R.string.moto_generic_motorcycle_display);
        }
        name = truncate(name, MAX_NAME_PART_LEN);
        String nickname = p.getString(KEY_NICKNAME, null);
        if (nickname != null && !nickname.isEmpty()) return name + " – " + truncate(nickname, MAX_NAME_PART_LEN);
        return name;
    }

    // Live field-test feedback (2026-09-23): the full "technical name - nickname"
    // combination is UNNECESSARY on the Reconnect button, because the technical name is
    // already right above it, in savedMotorLabel - the button only needs the nickname (if
    // any), otherwise the same priority chain as in getMotorDisplayLabel().
    private static String getMotorButtonLabel(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String nickname = p.getString(KEY_NICKNAME, null);
        if (nickname != null && !nickname.isEmpty()) return truncate(nickname, MAX_NAME_PART_LEN);
        String name = p.getString(KEY_NAME, null);
        if (name != null && !name.isEmpty()) return truncate(name, MAX_NAME_PART_LEN);
        String ssid = p.getString(KEY_SSID, null);
        if (ssid != null && !ssid.isEmpty()) return truncate(ssid, MAX_NAME_PART_LEN);
        return context.getString(app.organicmaps.R.string.moto_generic_motorcycle_display);
    }

    // The button NEVER disappears - if there's no saved motorcycle, it stays in a
    // passive (disabled) state, but always in the same place, visible with the other two buttons.
    private void refreshSavedMotorUi() {
        String ssid = prefs().getString(KEY_SSID, null);
        boolean emulator = isEmulatorReconnectActive();
        // Tint the background drawable inherited from the style (MwmWidget.Button.Accent);
        // resetting to null makes it automatically revert to its original, theme-based color.
        reconnectBtn.setBackgroundTintList(emulator
            ? android.content.res.ColorStateList.valueOf(EMULATOR_WARNING_COLOR) : null);
        if (ssid != null) {
            savedMotorLabel.setText(getString(app.organicmaps.R.string.moto_connect_last_used,
                getMotorDisplayLabel(this)));
            // The rename button only shows up if there's actually something to rename.
            renameMotorBtn.setVisibility(View.VISIBLE);
            reconnectBtn.setText(emulator
                ? getString(app.organicmaps.R.string.moto_connect_reconnect_btn_emulator, DEBUG_EMULATOR_IP)
                : getString(app.organicmaps.R.string.moto_connect_reconnect_btn_with_name, getMotorButtonLabel(this)));
            reconnectBtn.setEnabled(true);
            reconnectBtn.setAlpha(1f);
        } else {
            savedMotorLabel.setText(app.organicmaps.R.string.moto_connect_no_saved_motor);
            renameMotorBtn.setVisibility(View.GONE);
            reconnectBtn.setText(app.organicmaps.R.string.moto_connect_reconnect_btn);
            reconnectBtn.setEnabled(false);
            reconnectBtn.setAlpha(0.4f);
        }
    }

    // --- QR scanning -------------------------------------------------------------

    private void startQrScan() {
        if (!checkAndRequestPermissions()) return;
        ScanOptions opts = new ScanOptions();
        opts.setDesiredBarcodeFormats(ScanOptions.QR_CODE);
        opts.setPrompt("Scan the motorcycle's QR code");
        opts.setCameraId(0);
        opts.setBeepEnabled(true);
        opts.setOrientationLocked(false);
        opts.setCaptureActivity(PortraitCaptureActivity.class);
        qrLauncher.launch(opts);
    }

    private void onQrResult(ScanIntentResult result) {
        String content = result.getContents();
        if (content == null) { log("QR scan cancelled"); return; }
        log("QR: " + content);
        parseAndConnect(content);
    }

    // QR URL format (this is what the motorcycle's dashboard provides):
    // http://www.carbit.com.cn/...?ssid=DIRECT-XX-XX-000000&pwd=12345678&auth=WPA-PSK&name=XX-XX-000000&sn=XXXX&...
    private void parseAndConnect(String qrContent) {
        if (!qrContent.startsWith(QR_PREFIX)) {
            toast(getString(app.organicmaps.R.string.moto_toast_not_carbit_qr));
            log("Ismeretlen QR: " + qrContent);
            return;
        }
        Map<String, String> p = parseQueryParams(qrContent);

        String ssid = p.get("ssid");
        String pwd  = p.get("pwd");
        String name = p.get("name");
        String sn   = p.get("sn");
        String mac  = p.get("mac");

        if (ssid == null || ssid.isEmpty()) {
            toast(getString(app.organicmaps.R.string.moto_toast_qr_no_ssid));
            log("QR params: " + p);
            return;
        }
        if (pwd == null) pwd = "";

        log("Motor WiFi: ssid=" + ssid + "  name=" + name + "  sn=" + sn + "  mac=" + mac);
        showQrInfo(p);

        prefs().edit()
            .putString(KEY_SSID, ssid)
            .putString(KEY_PWD,  pwd)
            .putString(KEY_NAME, name != null ? name : "")
            .putString(KEY_SN,   sn   != null ? sn   : "")
            .putString(KEY_MAC,  mac  != null ? mac  : "")
            .apply();
        refreshSavedMotorUi();
        MotoWifiDirectScanner.get(this).refreshEnabledState();

        connectToMotorWifi(name);
    }

    private void reconnectSaved() {
        // Developer shortcut (see the emulatorReconnectSwitch comment) - WiFi Direct/the
        // real motorcycle skipped entirely, connects straight to the local emulator.
        if (app.organicmaps.BuildConfig.DEBUG && prefs().getBoolean(KEY_DEBUG_EMULATOR_RECONNECT, false)) {
            log("DEBUG: connecting to emulator (" + DEBUG_EMULATOR_IP + "), WiFi Direct skipped");
            MotoStreamService.start(this, DEBUG_EMULATOR_IP);
            return;
        }
        String ssid = prefs().getString(KEY_SSID, null);
        String name = prefs().getString(KEY_NAME, null);
        if (ssid == null) { toast(getString(app.organicmaps.R.string.moto_toast_no_saved_motor)); return; }
        connectToMotorWifi((name != null && !name.isEmpty()) ? name : null);
    }

    // Opened by tapping savedMotorLabel - see the OnClickListener comment in
    // onCreate(). Only does anything if there's a saved motorcycle (otherwise there's
    // nothing to rename). Saving an empty text clears the nickname, and the display
    // falls back to the QR's technical name/SSID/generic text - see
    // getMotorDisplayLabel().
    private void showNicknameDialog() {
        if (prefs().getString(KEY_SSID, null) == null) return;
        android.widget.EditText input = new android.widget.EditText(this);
        input.setHint(app.organicmaps.R.string.moto_connect_nickname_hint);
        // The same MAX_NAME_PART_LEN that we also enforce via truncate() at display
        // time - here on the input side, so the user can't even type a nickname long
        // enough to break the label/button width in the first place.
        input.setFilters(new android.text.InputFilter[]{
            new android.text.InputFilter.LengthFilter(MAX_NAME_PART_LEN)});
        String current = prefs().getString(KEY_NICKNAME, "");
        input.setText(current);
        input.setSelection(current.length());
        new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(app.organicmaps.R.string.moto_connect_nickname_dialog_title)
            .setView(input)
            .setPositiveButton(app.organicmaps.R.string.save, (dialog, which) -> {
                prefs().edit().putString(KEY_NICKNAME, input.getText().toString().trim()).apply();
                refreshSavedMotorUi();
            })
            .setNegativeButton(app.organicmaps.R.string.cancel, null)
            .show();
    }

    // Live field-test feedback (2026-07-17): the log showed 3 consecutive
    // "Disconnected" events with nobody touching the phone - vibration in a
    // motorcycle mount can cause an accidental (phantom) touch on the screen. Because
    // of this, pressing the disconnect button now shows a confirmation prompt instead
    // of executing immediately.
    private void confirmDisconnect() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(app.organicmaps.R.string.moto_connect_disconnect_confirm_title)
            .setMessage(app.organicmaps.R.string.moto_connect_disconnect_confirm_message)
            .setPositiveButton(app.organicmaps.R.string.moto_connect_disconnect_confirm_positive,
                (dialog, which) -> disconnectAll())
            .setNegativeButton(app.organicmaps.R.string.moto_connect_disconnect_confirm_negative, null)
            .show();
    }

    // The on-screen "Disconnect" button: stops any connection attempt in progress AND
    // any already-running motorcycle stream too, so a fresh attempt can start from a
    // clean state.
    private void disconnectAll() {
        p2pHandler.removeCallbacks(matchTimeoutRunnable);
        p2pHandler.removeCallbacks(connectCompleteTimeoutRunnable);
        autoConnectMode = false;
        autoRetryCount = 0;
        p2pConnectAttempted = false;
        streamStartedForThisConnect = false;
        connectRequested = false;
        if (wifiP2pManager != null && wifiP2pChannel != null) {
            wifiP2pManager.cancelConnect(wifiP2pChannel, null);
            wifiP2pManager.removeGroup(wifiP2pChannel, null);
        }
        MotoStreamService.stop(this);
        log("Disconnected");
        // cancelConnect()/removeGroup() on the SHARED Channel can also interrupt the
        // background scanner's discovery - restart it, so the next reconnect stays fast
        // too.
        MotoWifiDirectScanner.get(this).refreshEnabledState();
    }

    // --- WiFi connection to the motorcycle's hotspot (real WiFi Direct, per the factory app) --

    // deviceName: the QR code's "name" field, which we match against the
    // WifiP2pDevice.deviceName discovered by MotoWifiDirectScanner (the app-level,
    // ALREADY RUNNING background discovery) - the factory app also identifies the peer
    // in the list by this same name.
    private void connectToMotorWifi(String deviceName) {
        if (!checkAndRequestPermissions()) return;

        if (wifiP2pManager == null) {
            log("WifiP2pManager not available on this device - legacy STA connection");
            String ssid = prefs().getString(KEY_SSID, null);
            String pwd  = prefs().getString(KEY_PWD, "");
            if (ssid != null) connectWifiLegacy(ssid, pwd);
            return;
        }
        if (deviceName == null || deviceName.isEmpty()) {
            toast(getString(app.organicmaps.R.string.moto_toast_qr_no_name));
            return;
        }

        pendingDeviceName = deviceName;
        registerWifiP2pReceiver();
        connectAttemptStartMs = android.os.SystemClock.elapsedRealtime();
        connectRequested = true;
        logElapsed("Starting connection (user request): '" + deviceName + "'");

        MotoWifiDirectScanner scanner = MotoWifiDirectScanner.get(this);
        WifiP2pDevice cached = scanner.getCachedMatchedDevice();
        // If the ALREADY RUNNING background discovery (see MwmApplication.onCreate())
        // has meanwhile found this SAME motorcycle, there's nothing to wait for - connect
        // immediately.
        if (cached != null && deviceName.equals(cached.deviceName) && !p2pConnectAttempted) {
            logElapsed("Motorcycle already known from background discovery - connecting immediately");
            connectToDevice(cached);
            p2pHandler.postDelayed(matchTimeoutRunnable, P2P_MATCH_TIMEOUT_MS);
            return;
        }

        // IMPORTANT: clear the P2P state before connecting - confirmed via live field
        // testing + dumpsys wifip2p that if the previous session wasn't shut down
        // properly, the phone's P2P state machine can get stuck in "GroupCreatedState",
        // and every subsequent connect() then starts from this contaminated state.
        wifiP2pManager.cancelConnect(wifiP2pChannel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { Log.d(TAG, "cancelConnect() OK"); }
            @Override public void onFailure(int reason) { Log.d(TAG, "cancelConnect() nothing to cancel (" + reason + ")"); }
        });
        wifiP2pManager.removeGroup(wifiP2pChannel, new WifiP2pManager.ActionListener() {
            @Override public void onSuccess() { Log.d(TAG, "removeGroup() OK"); }
            @Override public void onFailure(int reason) { Log.d(TAG, "removeGroup() nothing to remove (" + reason + ")"); }
        });
        p2pHandler.removeCallbacks(matchTimeoutRunnable);
        p2pHandler.postDelayed(matchTimeoutRunnable, P2P_MATCH_TIMEOUT_MS);
        // cancelConnect()/removeGroup() may have interrupted the scanner's discovery on
        // the shared Channel - restart it, so it actually finds something.
        //
        // IMPORTANT: DELIBERATELY NOT refreshEnabledState() - that depends on the
        // "background motorcycle search" switch's STATE, and if that's off,
        // refreshEnabledState() would issue a STOP() here, meaning the user's MANUAL,
        // EXPLICIT connect request wouldn't start any active peer search at all (in
        // production this caused consecutive "not found" timeouts, see the comment on
        // startForManualConnect()). Manual intent must ALWAYS start a search - the switch
        // only controls, independently of that, whether the search also runs when nobody
        // has requested a connection.
        scanner.startForManualConnect(deviceName);
        log("Discovery continues - looking for '" + deviceName + "'");
    }

    private final Runnable matchTimeoutRunnable = () -> {
        if (p2pConnectAttempted || streamStartedForThisConnect) return;
        logElapsed("Motorcycle not found among WiFi Direct peers ('" + pendingDeviceName + "'). Are you close enough to the motorcycle?");
        toast(getString(app.organicmaps.R.string.moto_toast_motor_not_found));
    };

    // See the comment on CONNECT_COMPLETE_TIMEOUT_MS - for the case where
    // wifiP2pManager.connect() started successfully, but the connection still never
    // comes together (a silent WiFi Direct-level failure, WIFI_P2P_CONNECTION_CHANGED
    // groupFormed=true never arrives).
    private final Runnable connectCompleteTimeoutRunnable = () -> {
        if (streamStartedForThisConnect) return; // it succeeded after all in the meantime
        p2pConnectAttempted = false;
        // Confirmed via live field testing (2026-09-24): this timeout specifically means
        // that the existing-connection-reuse in connectToDevice() (see there) did NOT find
        // a working, existing group - IF we got this far, the P2P state is GENUINELY stuck
        // (not just that the motorcycle happens to be unreachable, because then
        // matchTimeoutRunnable would have fired, not this one). The same counter/threshold
        // protects this as onFailure() in doConnectToDevice() - after a few repeats,
        // reinitializing the channel (like a WiFi toggle) usually fixes it.
        consecutiveConnectFailures++;
        if (consecutiveConnectFailures >= CONSECUTIVE_FAILURES_BEFORE_CHANNEL_RESET) {
            consecutiveConnectFailures = 0;
            log(CONSECUTIVE_FAILURES_BEFORE_CHANNEL_RESET + " consecutive connection "
                + "timeouts (suspected stuck P2P state) - reinitializing the WiFi Direct "
                + "channel (like a WiFi off/on)");
            MotoWifiDirectScanner.get(this).resetChannel();
        }
        if (autoConnectMode && autoRetryCount < MAX_AUTO_RETRIES) {
            autoRetryCount++;
            log("Connection still not established after " + (CONNECT_COMPLETE_TIMEOUT_MS / 1000)
                + "s (motorcycle's WiFi Direct state not back to normal yet?) - automatic "
                + "retry " + autoRetryCount + "/" + MAX_AUTO_RETRIES + "...");
            p2pHandler.postDelayed(this::reconnectSaved, AUTO_RETRY_DELAY_MS);
        } else if (autoConnectMode) {
            log("Automatic reconnect abandoned after " + MAX_AUTO_RETRIES + " failed "
                + "attempts - try manually.");
            autoConnectMode = false;
        } else {
            log("Connection still not established after " + (CONNECT_COMPLETE_TIMEOUT_MS / 1000) + "s.");
            toast(getString(app.organicmaps.R.string.moto_toast_connect_failed));
        }
    };

    // MotoWifiDirectScanner.MatchListener - called by the discovery running in the
    // background (app-level) as soon as it finds the saved motorcycle, REGARDLESS of
    // whether this screen happens to be open. We only auto-connect if the user actually
    // requested it (connectRequested) - see connectToMotorWifi().
    @Override
    public void onDeviceMatched(WifiP2pDevice device) {
        if (!connectRequested || p2pConnectAttempted || streamStartedForThisConnect) return;
        if (pendingDeviceName == null || !pendingDeviceName.equals(device.deviceName)) return;
        logElapsed("WiFi Direct peer found: " + device.deviceName + " (" + device.deviceAddress + ")");
        p2pHandler.removeCallbacks(matchTimeoutRunnable);
        connectToDevice(device);
    }

    // Confirmed via live field testing (2026-09-24, dumpsys wifip2p
    // "curState=GroupCreatedState" + the WiFi icon also visible on the motorcycle's
    // display + the group owner's IP being pingable): it happens that the WiFi Direct
    // group is ALREADY UP at the LINK LAYER - typically because an earlier session of the
    // app (update/crash) didn't shut down properly, but the actual connection between the
    // phone and the motorcycle survived it. If in this case we STILL called
    // wifiP2pManager.connect() on an already-existing group, the Android P2P stack doesn't
    // handle this meaningfully - the call "starts" (onSuccess), but group formation never
    // happens, in 20-second timeouts, forever. So connectToDevice()'s FIRST step is always
    // to query the ACTUAL connection state - if it's already up, we simply REUSE it, no
    // new connect() needed.
    private void connectToDevice(WifiP2pDevice device) {
        if (p2pConnectAttempted || streamStartedForThisConnect) return;
        wifiP2pManager.requestConnectionInfo(wifiP2pChannel, info -> {
            if (info != null && info.groupFormed && !streamStartedForThisConnect) {
                String ip = (info.groupOwnerAddress != null) ? info.groupOwnerAddress.getHostAddress() : "192.168.49.1";
                logElapsed("Reused existing WiFi Direct connection: " + device.deviceName
                    + " (" + device.deviceAddress + "), motorcycle IP: " + ip);
                p2pHandler.removeCallbacks(matchTimeoutRunnable);
                p2pHandler.removeCallbacks(connectCompleteTimeoutRunnable);
                autoConnectMode = false;
                autoRetryCount = 0;
                consecutiveConnectFailures = 0;
                streamStartedForThisConnect = true;
                startStreamActivity(ip);
                return;
            }
            doConnectToDevice(device);
        });
    }

    // The factory app also follows this pattern: WifiP2pConfig deviceAddress + WPS
    // setup based on the peer's capabilities, NOT setNetworkName()/setPassphrase()
    // "fast connect". Only called if connectToDevice()'s check above determined there's
    // no existing, usable connection already.
    private void doConnectToDevice(WifiP2pDevice device) {
        if (p2pConnectAttempted || streamStartedForThisConnect) return;
        p2pConnectAttempted = true;

        WifiP2pConfig config = new WifiP2pConfig();
        config.deviceAddress = device.deviceAddress;
        config.groupOwnerIntent = -1;
        if (device.wpsPbcSupported()) {
            config.wps.setup = android.net.wifi.WpsInfo.PBC;
        } else if (device.wpsKeypadSupported()) {
            config.wps.setup = android.net.wifi.WpsInfo.KEYPAD;
        } else if (device.wpsDisplaySupported()) {
            config.wps.setup = android.net.wifi.WpsInfo.DISPLAY;
        }

        logElapsed("Starting WiFi Direct connection: " + device.deviceName + " (" + device.deviceAddress + ")");
        wifiP2pManager.connect(wifiP2pChannel, config, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                Log.d(TAG, "WifiP2pManager.connect() started");
                consecutiveConnectFailures = 0;
                p2pHandler.removeCallbacks(connectCompleteTimeoutRunnable);
                p2pHandler.postDelayed(connectCompleteTimeoutRunnable, CONNECT_COMPLETE_TIMEOUT_MS);
            }

            @Override
            public void onFailure(int reason) {
                log("WiFi Direct connection failed (code: " + reason + ")");
                p2pConnectAttempted = false;
                consecutiveConnectFailures++;
                if (consecutiveConnectFailures >= CONSECUTIVE_FAILURES_BEFORE_CHANNEL_RESET) {
                    consecutiveConnectFailures = 0;
                    log(CONSECUTIVE_FAILURES_BEFORE_CHANNEL_RESET + " consecutive failed connections - "
                        + "reinitializing the WiFi Direct channel (like a WiFi off/on)");
                    MotoWifiDirectScanner.get(MotoConnectActivity.this).resetChannel();
                }
            }
        });
    }

    private void registerWifiP2pReceiver() {
        if (wifiP2pReceiverRegistered) return;
        wifiP2pReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                // WIFI_P2P_PEERS_CHANGED_ACTION (peer list refresh) is now watched by
                // the app-level MotoWifiDirectScanner singleton, with its own,
                // continuously-registered BroadcastReceiver - here we only watch the
                // actual connection state.
                if (!WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(intent.getAction())) return;

                // CRITICAL FIX (a bug found via live field testing, 2026-07-12): the
                // earlier code relied on the deprecated NetworkInfo.isConnected(), and if
                // that returned false, it never even checked the actual connection info.
                // Confirmed via live field testing that this signal is unreliable on modern
                // Android - the WiFi icon appeared on the motorcycle's display (the group had
                // actually formed), while ni.isConnected() kept returning false, so the code
                // never reached the streaming step. Now we ALWAYS query the actual
                // connection info (requestConnectionInfo's groupFormed field is the reliable
                // signal), NetworkInfo is only used for logging.
                NetworkInfo ni = intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
                Log.d(TAG, "WiFi P2P connection state: connected=" + (ni != null && ni.isConnected())
                    + " (info only, the actual decision is based on groupFormed)");
                if (streamStartedForThisConnect) return;

                wifiP2pManager.requestConnectionInfo(wifiP2pChannel, info -> {
                    if (info == null || !info.groupFormed) {
                        Log.w(TAG, "WiFi P2P: connected, but groupFormed=false still");
                        return;
                    }
                    if (streamStartedForThisConnect) return;
                    String motorIp = (info.groupOwnerAddress != null)
                        ? info.groupOwnerAddress.getHostAddress() : null;
                    if (motorIp == null) motorIp = "192.168.49.1";
                    streamStartedForThisConnect = true;
                    p2pHandler.removeCallbacks(matchTimeoutRunnable);
                    p2pHandler.removeCallbacks(connectCompleteTimeoutRunnable);
                    autoConnectMode = false;
                    autoRetryCount = 0;
                    final String ip = motorIp;
                    logElapsed("WiFi Direct connected! Motorcycle IP: " + ip
                        + " (isGroupOwner=" + info.isGroupOwner + ")");
                    startStreamActivity(ip);
                });
            }
        };
        IntentFilter f = new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        registerReceiver(wifiP2pReceiver, f);
        wifiP2pReceiverRegistered = true;
    }

    private void unregisterWifiP2pReceiver() {
        if (!wifiP2pReceiverRegistered) return;
        try { unregisterReceiver(wifiP2pReceiver); } catch (Exception ignored) {}
        wifiP2pReceiverRegistered = false;
    }

    // Android < 10 (API 26-28): WifiConfiguration (deprecated, but it works)
    @SuppressWarnings({"deprecation", "MissingPermission"})
    private void connectWifiLegacy(String ssid, String pwd) {
        android.net.wifi.WifiConfiguration config = new android.net.wifi.WifiConfiguration();
        config.SSID = "\"" + ssid + "\"";
        config.preSharedKey = "\"" + pwd + "\"";
        config.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK);
        config.allowedProtocols.set(android.net.wifi.WifiConfiguration.Protocol.RSN);

        int netId = wifiManager.addNetwork(config);
        if (netId == -1) {
            log("Adding WiFi config failed");
            return;
        }
        wifiManager.disconnect();
        wifiManager.enableNetwork(netId, true);
        wifiManager.reconnect();
        log("WiFi connection started (legacy mode): " + ssid);

        // Register a listener for the connection notification
        registerLegacyWifiReceiver(ssid);
    }

    @SuppressWarnings("deprecation")
    private void registerLegacyWifiReceiver(String targetSsid) {
        if (wifiReceiverRegistered) return;
        wifiReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (!WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(intent.getAction())) return;
                NetworkInfo ni = intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO);
                if (ni == null || !ni.isConnected()) return;

                android.net.wifi.WifiInfo wi = wifiManager.getConnectionInfo();
                if (wi == null) return;
                String connSsid = wi.getSSID().replace("\"", "");
                if (!connSsid.equals(targetSsid)) return;

                unregisterLegacyWifiReceiver();
                String motorIp = getGatewayFromDhcp();
                if (motorIp == null) motorIp = "192.168.49.1";
                log("WiFi connected! Motorcycle IP: " + motorIp);
                startStreamActivity(motorIp);
            }
        };
        IntentFilter f = new IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        registerReceiver(wifiReceiver, f);
        wifiReceiverRegistered = true;
    }

    private void unregisterLegacyWifiReceiver() {
        if (!wifiReceiverRegistered) return;
        try { unregisterReceiver(wifiReceiver); } catch (Exception ignored) {}
        wifiReceiverRegistered = false;
    }

    // --- Extracting the gateway IP (for the legacy path) --------------------------

    @SuppressWarnings("deprecation")
    private String getGatewayFromDhcp() {
        try {
            android.net.DhcpInfo dhcp = wifiManager.getDhcpInfo();
            if (dhcp == null || dhcp.gateway == 0) return null;
            int g = dhcp.gateway;
            return (g & 0xFF) + "." + ((g >> 8) & 0xFF) + "." + ((g >> 16) & 0xFF) + "." + ((g >> 24) & 0xFF);
        } catch (Exception e) {
            return null;
        }
    }

    // --- Starting the stream --------------------------------------------------------

    // Live field-test feedback (2026-07-17): this used to open a separate
    // StreamActivity (a full-screen, log-only Activity) - per the user, this
    // needlessly covered everything up, the buttons "disappeared". Now we STAY HERE,
    // on the connect screen, while streaming too - through the StatusListener
    // registered in MotoStreamService's onStart() (see above), the stream milestones
    // flow into the SAME log as the WiFi Direct connection messages.
    private void startStreamActivity(String motorIp) {
        runOnUiThread(() -> {
            // Pass along the WiFi Direct connection's start timestamp, so
            // MotoStreamService-side logging continues its milestone timing measured
            // against the SAME zero point - so the whole "button press to live picture"
            // chain appears on one timeline in the debug log, not two separate,
            // incomparable sections.
            MotoStreamService.start(this, motorIp, connectAttemptStartMs);
        });
    }

    // --- Permissions -------------------------------------------------------------------

    private boolean checkAndRequestPermissions() {
        String[] needed = requiredPermissions();
        for (String perm : needed) {
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, needed, REQ_PERM);
                return false;
            }
        }
        return true;
    }

    private String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return new String[]{ Manifest.permission.CAMERA, Manifest.permission.NEARBY_WIFI_DEVICES };
        } else {
            return new String[]{ Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION };
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, @NonNull String[] perms, @NonNull int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_PERM) return;
        for (int r : results) {
            if (r != PackageManager.PERMISSION_GRANTED) {
                toast(getString(app.organicmaps.R.string.moto_toast_permissions_required));
                return;
            }
        }
    }

    // --- Cleanup ---------------------------------------------------------------------

    @Override
    protected void onDestroy() {
        super.onDestroy();
        unregisterLegacyWifiReceiver();
        p2pHandler.removeCallbacks(matchTimeoutRunnable);
        // We do NOT unsubscribe from the background discovery (MotoWifiDirectScanner) in
        // the sense of "stopping" the scanner - it keeps running at the app level,
        // independently of this Activity. We only remove our own MatchListener
        // registration, so we don't get called on an already-destroyed Activity.
        MotoWifiDirectScanner.get(this).removeListener(this);
        // IMPORTANT: we DELIBERATELY no longer call removeGroup() here. Confirmed via live
        // field testing (2026-07-12): this used to disconnect the motorcycle every time the
        // user left this screen via the back button (because the Activity's onDestroy() ran
        // while the connection in MotoStreamService kept living on, independently of it).
        // The protection against getting stuck in "GroupCreatedState"
        // (cancelConnect()+removeGroup()) already exists at the start of
        // connectToMotorWifi(), and runs before every NEW connection - it wasn't needed
        // here too, here it only did harm.
        unregisterWifiP2pReceiver();
    }

    // --- Helpers -----------------------------------------------------------------------

    private void showQrInfo(Map<String, String> params) {
        StringBuilder sb = new StringBuilder("QR adatok:\n");
        String[] order = {"ssid", "pwd", "auth", "name", "sn", "modelid", "action"};
        for (String key : order) {
            if (params.containsKey(key)) {
                sb.append("  ").append(key).append(": ").append(params.get(key)).append("\n");
            }
        }
        for (Map.Entry<String, String> e : params.entrySet()) {
            boolean shown = false;
            for (String k : order) if (k.equals(e.getKey())) { shown = true; break; }
            if (!shown) sb.append("  ").append(e.getKey()).append(": ").append(e.getValue()).append("\n");
        }
        log(sb.toString().trim());
    }

    private Map<String, String> parseQueryParams(String urlStr) {
        Map<String, String> params = new LinkedHashMap<>();
        try {
            String query = new URL(urlStr).getQuery();
            if (query == null) return params;
            for (String pair : query.split("&")) {
                int idx = pair.indexOf('=');
                if (idx < 0) continue;
                String key = URLDecoder.decode(pair.substring(0, idx), "UTF-8");
                String val = URLDecoder.decode(pair.substring(idx + 1), "UTF-8");
                params.put(key, val);
            }
        } catch (Exception e) {
            Log.e(TAG, "parseQueryParams", e);
        }
        return params;
    }

    // Motorcycle display settings (TODO.TXT 2026-11-29) - see MotoDisplaySettings.
    private void setupDisplaySettings() {
        final int zoomRange = MotoDisplaySettings.ZOOM_MAX - MotoDisplaySettings.ZOOM_MIN;
        setupSeek(app.organicmaps.R.id.zoomOverviewSeek, app.organicmaps.R.id.zoomOverviewLabel,
            zoomRange, MotoDisplaySettings.getZoomOverview(this) - MotoDisplaySettings.ZOOM_MIN,
            p -> getString(app.organicmaps.R.string.moto_connect_zoom_overview_label, p + MotoDisplaySettings.ZOOM_MIN),
            p -> MotoDisplaySettings.setZoomOverview(this, p + MotoDisplaySettings.ZOOM_MIN));
        setupSeek(app.organicmaps.R.id.zoomNavigationSeek, app.organicmaps.R.id.zoomNavigationLabel,
            zoomRange, MotoDisplaySettings.getZoomNavigation(this) - MotoDisplaySettings.ZOOM_MIN,
            p -> getString(app.organicmaps.R.string.moto_connect_zoom_navigation_label, p + MotoDisplaySettings.ZOOM_MIN),
            p -> MotoDisplaySettings.setZoomNavigation(this, p + MotoDisplaySettings.ZOOM_MIN));
        final int[] steps = MotoDisplaySettings.TEXT_SCALE_STEPS;
        int cur = 0;
        for (int i = 0; i < steps.length; i++)
            if (steps[i] == MotoDisplaySettings.getTextScalePct(this)) cur = i;
        setupSeek(app.organicmaps.R.id.textScaleSeek, app.organicmaps.R.id.textScaleLabel,
            steps.length - 1, cur,
            p -> getString(app.organicmaps.R.string.moto_connect_text_scale_label, steps[p]),
            p -> MotoDisplaySettings.setTextScalePct(this, steps[p]));
    }

    private void setupUpdateSettings() {
        TextView versionLabel = findViewById(app.organicmaps.R.id.updateVersionLabel);
        versionLabel.setText(getString(app.organicmaps.R.string.arvair_update_installed_version,
            ArvairUpdater.installedVersion()));
        android.widget.Switch autoUpdate = findViewById(app.organicmaps.R.id.autoUpdateSwitch);
        autoUpdate.setChecked(ArvairUpdater.isAutoCheckEnabled(this));
        autoUpdate.setOnCheckedChangeListener((btn, checked) -> ArvairUpdater.setAutoCheckEnabled(this, checked));
        findViewById(app.organicmaps.R.id.checkUpdateButton).setOnClickListener(v -> ArvairUpdater.checkNow(this));
    }

    private void setupSeek(int seekId, int labelId, int max, int progress,
                           java.util.function.IntFunction<String> label,
                           java.util.function.IntConsumer save) {
        android.widget.SeekBar seek = findViewById(seekId);
        TextView labelView = findViewById(labelId);
        seek.setMax(max);
        seek.setProgress(progress);
        labelView.setText(label.apply(progress));
        seek.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(android.widget.SeekBar s, int p, boolean fromUser) {
                labelView.setText(label.apply(p));
                if (fromUser) save.accept(p);
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar s) {}
            @Override public void onStopTrackingTouch(android.widget.SeekBar s) {}
        });
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // Timestamped milestone log for the connection process - added on request
    // (2026-07-14) so the actual bottleneck behind the "have to wait a few seconds"
    // complaint could be measured (WiFi Direct negotiation vs. discovery vs. the
    // stream-side pipeline building up in MotoStreamService), rather than optimizing
    // based on guesswork.
    private void logElapsed(String milestone) {
        long elapsed = android.os.SystemClock.elapsedRealtime() - connectAttemptStartMs;
        log(milestone + " (+" + elapsed + " ms)");
    }

    private void log(String msg) {
        String line = AppLog.add(msg); // timestamped line - see AppLog.add()
        Log.d(TAG, msg);
        appendLine(line);
    }

    // Prints an ALREADY timestamped, ready-made line (either from log() above, or
    // directly from MotoStreamService's StatusListener, see onStatus()).
    private void appendLine(String line) {
        runOnUiThread(() -> {
            if (debugLog.length() > 0) debugLog.append('\n');
            debugLog.append(line);
            statusText.setText(debugLog.toString());
            if (connectScrollView != null)
                connectScrollView.post(() -> connectScrollView.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void toast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }
}
