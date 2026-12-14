package app.organicmaps.arvair;

import android.Manifest;
import android.app.Presentation;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.annotation.Nullable;
import androidx.core.app.ActivityCompat;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.Map;
import app.organicmaps.sdk.MapController;
import app.organicmaps.sdk.MapRenderingListener;
import app.organicmaps.sdk.MapView;
import app.organicmaps.sdk.display.DisplayType;
import app.organicmaps.sdk.location.LocationHelper;

// The source of the image going to the motorcycle: ONE Presentation/VirtualDisplay, alive
// continuously for the whole streaming session, rendering directly onto MotoHardwareEncoder's
// encoder input Surface. Its content switches between the MapView (live map) and a simple
// HUD (speed/altitude/navigation), BUT the Surface's producer (the VirtualDisplay) NEVER
// goes away or restarts during the stream.
//
// CRITICAL FIX (bug discovered via live field testing, 2026-07-12): previously the HUD was
// drawn SOFTWARE-side, directly onto the encoder Surface, via surface.lockCanvas()/
// unlockCanvasAndPost(), while the map wrote to the same Surface HARDWARE-side (through
// the VirtualDisplay's GPU window composition). Confirmed via live field testing: if the
// same Surface alternates between a hardware and a software producer, the MediaCodec input
// buffer gets confused, and from then on the map-side (hardware) frames show up on the
// motorcycle as unreadable "garbage" - while the HUD (software) side worked fine on its
// own. The fix: the HUD is ALSO shown through the VirtualDisplay, as a real View (not direct
// Canvas drawing), so the Surface's producer stays uniformly hardware-based for the whole
// session.
final class MotoMapPresentation implements MapRenderingListener {

    private static final String TAG = "MotoMapPresentation";

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // Text-size multiplier for the HUD/overlay texts (MotoDisplaySettings, user setting).
    // Read when the Presentation opens, and changed LIVE via setTextScale() (user request
    // 2026-11-30: no disconnect/reconnect just for a font size change). The big HUD speed
    // digits are capped at 1.25x, because they already fill ~42% of the display height.
    private float textScale = 1f;
    private int displayH;
    @Nullable private android.graphics.drawable.Drawable mountainIcon;

    private VirtualDisplay virtualDisplay;
    private Presentation presentation;
    private MapController mapController;
    private MapView mapView;
    private FrameLayout hudLayout;
    private TextView hudSpeedView;
    private TextView hudUnitView;
    private TextView hudAltView;
    private TextView hudNavArrowView;
    private TextView hudNavDistView;
    private FrameLayout mapOverlay;
    private TextView mapOverlaySpeedView;
    private TextView mapOverlayAltView;
    private TextView clockView;
    // Color finalized via live field testing on the actual motorcycle (2026-09-25) -
    // previously adjustable live via sliders (photo-based calibration proved unreliable
    // due to camera distortion/lighting differences), the slider UI was removed once
    // calibration was finished.
    private static final int CLOCK_BG_COLOR = 0xFF00131D;
    // See the 2026-09-24 comment on openOnMainThread() - true if the LocationHelper.start()
    // call had to be deferred because the native engine wasn't ready yet.
    private boolean pendingLocationStart = false;
    // Live field-test feedback (2026-07-18): 24-hour format instead of AM/PM. Later
    // (2026-07-19) the seconds were dropped - just hour:minute, per the user's request.
    //
    // MEASUREMENT RESULT (2026-09-23): could NOT reproduce the "the clock on the motorcycle
    // display occasionally jumps back" symptom across 553 frames of the moto_debug.h264
    // diagnostic capture with frame-by-frame OCR checking - the clock increased strictly
    // monotonically throughout. What WAS real and distracting: because of the per-frame
    // update, a given second would persist for 2-3 frames due to the actual ~3 fps frame
    // rate, while another second would get skipped entirely (sampling aliasing, not a bug).
    // The clockTickRunnable below fixes this: the clock updates on its OWN schedule,
    // INDEPENDENT of frame sending - confirmed via live field testing on the motorcycle,
    // with the diagnostic seconds format (HH:mm:ss), that the ticking artifact disappeared.
    // Live field-test feedback (2026-09-23): the seconds were REMOVED again after the
    // measurement, back to "HH:mm" as the user originally requested - the independently-
    // scheduled update stays, it just only needs to fire once per minute.
    private final java.text.SimpleDateFormat clockFormat =
        new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US);
    private static final long CLOCK_TICK_INTERVAL_MS = 1000;
    // Self-rescheduling Runnable - as long as clockView exists (i.e. the Presentation is
    // open), it updates the clock on the schedule above, INDEPENDENT of whether we're
    // currently sending a video frame. Nulling out clockView in close() automatically stops
    // the chain.
    private final Runnable clockTickRunnable = new Runnable() {
        @Override public void run() {
            if (clockView == null) return; // close() already ran - the chain stops
            clockView.setText(clockFormat.format(new java.util.Date()));
            mainHandler.postDelayed(this, CLOCK_TICK_INTERVAL_MS);
        }
    };
    private boolean mapControllerStarted = false;

    MotoMapPresentation(Context context) {
        this.appContext = context.getApplicationContext();
    }

    // Creates the Presentation/VirtualDisplay if it doesn't exist yet (only actually runs
    // ONCE per streaming session) - shows the HUD initially. onComplete only runs if the
    // Presentation has actually started / is already running.
    void open(int w, int h, Surface targetSurface, @Nullable Runnable onComplete) {
        mainHandler.post(() -> {
            if (presentation == null) openOnMainThread(w, h, targetSurface);
            if (onComplete != null) onComplete.run();
        });
    }

    // ROOT CAUSE DISCOVERED VIA A REAL, LIVE MOTORCYCLE CRASH (2026-09-24): the native
    // "Framework" C++ singleton (reached from the native side as "frm()") is NOT created
    // when the app process starts, but at the end of the ASYNCHRONOUS
    // MwmApplication.initOrganicMaps() call kicked off from SplashActivity. The motorcycle
    // connection flow (MotoConnectActivity -> MotoStreamService -> here), however, is NOT
    // guaranteed to always start via SplashActivity (e.g. the process's automatic restore
    // after a crash, or when the user returns to an already-open connect screen) - if
    // native init never ran up to this point, THIS method is the FIRST code in the
    // process's life that touches the Framework at all (the WiFi Direct/handshake/ECP/
    // encoder layers are all pure Java/socket code, not Framework-dependent, so they run
    // fine up to this point regardless). Confirmed via live field testing: a
    // "check_impl::not_null" SIGABRT occurs right here, while the Presentation is being
    // built - the handshake/ECP/encoder-init had ALL completed successfully before that.
    // The safeguard: we check here (a cheap call that only looks at pure Java-side flags,
    // does NOT touch frm()) on EVERY single open, and if needed, patch in the native
    // bootstrap right here - initOrganicMaps() itself is idempotent (a repeated call is a
    // harmless no-op).
    private void openOnMainThread(int w, int h, Surface targetSurface) {
        MwmApplication mwmApp = MwmApplication.from(appContext);
        if (!mwmApp.getOrganicMaps().arePlatformAndCoreInitialized()) {
            Log.w(TAG, "Native Framework not initialized yet - patching in initOrganicMaps() "
                + "before building the motorcycle Presentation");
            try {
                mwmApp.initOrganicMaps(() -> mainHandler.post(
                    () -> openOnMainThreadImpl(w, h, targetSurface)));
            } catch (java.io.IOException e) {
                Log.e(TAG, "initOrganicMaps() failed - motorcycle stream cannot start", e);
            }
            return;
        }
        openOnMainThreadImpl(w, h, targetSurface);
    }

    private void openOnMainThreadImpl(int w, int h, Surface targetSurface) {
        DisplayManager dm = (DisplayManager) appContext.getSystemService(Context.DISPLAY_SERVICE);
        virtualDisplay = dm.createVirtualDisplay(
            "ARVAIRMap", w, h, 160, targetSurface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
        if (virtualDisplay == null) {
            Log.e(TAG, "createVirtualDisplay failed");
            return;
        }

        mapView = new MapView(appContext) /* DisplayType.Device is the default */;
        mapView.setVisibility(View.GONE); // showMap() makes it visible

        FrameLayout root = new FrameLayout(appContext);
        root.addView(mapView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        textScale = MotoDisplaySettings.getTextScale(appContext);
        displayH = h;
        hudLayout = buildHudView(appContext, w, h);
        root.addView(hudLayout, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // Small speed/altitude readout over the LIVE MAP, aligned BELOW the native scale
        // ruler (bottom left) - see buildMapOverlay(). Only visible during showMap()
        // (during showHud() the big, full-screen HUD already shows the same info anyway).
        mapOverlay = buildMapOverlay(appContext, w, h);
        mapOverlay.setVisibility(View.GONE);
        root.addView(mapOverlay, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        applyTextSizes();

        // clockView was already created above, in buildMapOverlay() - from here on it
        // updates on its own schedule, independent of video frame sending (see the
        // clockTickRunnable comment). The first firing already runs here, no need to wait
        // for the first HUD data.
        mainHandler.post(clockTickRunnable);

        // CRITICAL ORDERING (confirmed via a live crash, 2026-07-12): the MapController
        // has to be created BEFORE presentation.show(), otherwise the MapView's Surface
        // (which gets created immediately on show(), since it would default to VISIBLE)
        // gets its "surfaceCreated" call before the MapController initializes the
        // LocationHelper state it needs - leading to an "AssertionError: LocationHelper
        // must be initialized before calling onSurfaceCreated" crash. For the same reason
        // mapView stays visually GONE until showMap() explicitly sets it to VISIBLE - but
        // the MapController itself already exists at this point, ahead of time.
        MwmApplication app = MwmApplication.from(appContext);
        LocationHelper locationHelper = app.getLocationHelper();
        mapController = new MapController(mapView, locationHelper, this, null, false);
        // BUG DISCOVERED VIA A LIVE CRASH (2026-09-24): a native SIGABRT
        // ("check_impl::not_null" in frm()", from the LocationHelper.start() ->
        // calcLocationUpdatesInterval() -> TrackRecorder.nativeIsTrackRecordingEnabled()
        // call chain) - this call used to run UNCONDITIONALLY, synchronously, right after
        // creating the MapController, under the assumption that the native engine
        // (Framework) already existed by then. That was USUALLY true, because the phone's
        // own MwmActivity had long since created it during normal app startup - BUT after
        // today's fast "reuse an existing connection" fix (see MotoConnectActivity), the
        // moto-stream can now reach this point BEFORE the native engine is ready, after a
        // fresh app start / fast reconnect - the earlier, slow WiFi Direct discovery
        // happened to mask this race condition. The same Map.isEngineCreated() check that
        // updateHud() already uses (see below) guards this too - if it's not ready yet, we
        // start it in onRenderingCreated() (see there) as soon as the native engine
        // actually signals readiness.
        if (ActivityCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
            && !locationHelper.isActive()) {
            if (Map.isEngineCreated()) {
                locationHelper.start();
            } else {
                pendingLocationStart = true;
                Log.w(TAG, "Native engine not ready yet - deferring LocationHelper.start() until onRenderingCreated()");
            }
        }

        presentation = new Presentation(appContext, virtualDisplay.getDisplay());
        presentation.setContentView(root);
        presentation.show();

        Log.i(TAG, "Motorcycle-display Presentation started (" + w + "x" + h + ")");
    }

    // Changes the HUD/overlay text size live (any thread). The map labels are changed
    // separately, via Framework.nativeSetFontScaleFactor() - see MotoStreamService.
    void setTextScale(float scale) {
        mainHandler.post(() -> {
            textScale = scale;
            applyTextSizes();
        });
    }

    // All HUD/overlay text sizes in one place, as a fraction of the display height.
    private void applyTextSizes() {
        if (hudSpeedView == null || mapOverlaySpeedView == null) return; // not open / closed
        final float h = displayH;
        final int px = android.util.TypedValue.COMPLEX_UNIT_PX;
        hudSpeedView.setTextSize(px, h * 0.42f * Math.min(textScale, 1.25f));
        hudUnitView.setTextSize(px, h * 0.08f * textScale);
        hudAltView.setTextSize(px, h * 0.08f * textScale);
        hudNavArrowView.setTextSize(px, h * 0.11f * textScale);
        hudNavDistView.setTextSize(px, h * 0.06f * textScale);
        mapOverlaySpeedView.setTextSize(px, h * 0.075f * textScale);
        mapOverlayAltView.setTextSize(px, h * 0.05f * textScale);
        if (mountainIcon != null) {
            int iconSize = (int) (h * 0.05f * textScale);
            mountainIcon.setBounds(0, 0, iconSize, iconSize);
            mapOverlayAltView.setCompoundDrawables(mountainIcon, null, null, null);
        }
        if (clockView != null) clockView.setTextSize(px, h * 0.055f * textScale);
    }

    // Layout: speed large, centered (unit small below it), altitude top-right in small
    // text with an icon, navigation (arrow+distance) bottom-center - only if there's an
    // active route (in updateHud() we clear it when navArrow==null).
    private FrameLayout buildHudView(Context ctx, int w, int h) {
        FrameLayout hud = new FrameLayout(ctx);
        hud.setBackgroundColor(Color.rgb(20, 20, 30));

        hudSpeedView = new TextView(ctx);
        hudSpeedView.setTextColor(Color.WHITE);
        hudSpeedView.setTypeface(Typeface.DEFAULT_BOLD);
        hudSpeedView.setGravity(Gravity.CENTER);
        hudSpeedView.setText("--");
        FrameLayout.LayoutParams speedLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        hud.addView(hudSpeedView, speedLp);

        hudUnitView = new TextView(ctx);
        hudUnitView.setTextColor(Color.WHITE);
        hudUnitView.setText(appContext.getString(app.organicmaps.R.string.moto_hud_unit_kmh));
        FrameLayout.LayoutParams unitLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        unitLp.topMargin = (int) (h * 0.24f);
        hud.addView(hudUnitView, unitLp);

        hudAltView = new TextView(ctx);
        hudAltView.setTextColor(Color.WHITE);
        hudAltView.setVisibility(View.GONE);
        FrameLayout.LayoutParams altLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.END);
        altLp.topMargin = (int) (h * 0.06f);
        altLp.rightMargin = (int) (w * 0.06f);
        hud.addView(hudAltView, altLp);

        hudNavArrowView = new TextView(ctx);
        hudNavArrowView.setTextColor(Color.WHITE);
        hudNavArrowView.setGravity(Gravity.CENTER);
        hudNavArrowView.setVisibility(View.GONE);
        FrameLayout.LayoutParams navArrowLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        navArrowLp.bottomMargin = (int) (h * 0.10f);
        hud.addView(hudNavArrowView, navArrowLp);

        hudNavDistView = new TextView(ctx);
        hudNavDistView.setTextColor(Color.WHITE);
        hudNavDistView.setGravity(Gravity.CENTER);
        hudNavDistView.setVisibility(View.GONE);
        FrameLayout.LayoutParams navDistLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        navDistLp.bottomMargin = (int) (h * 0.02f);
        hud.addView(hudNavDistView, navDistLp);

        return hud;
    }

    // The native OrganicMaps scale ruler's (bottom-left) left margin - see
    // android/sdk/.../Map.java updateRulerOffset() / dimens.xml margin_ruler=10dp. The
    // VirtualDisplay is 160dpi (see open()), so there 1dp==1px. We only reuse the LEFT
    // margin (for horizontal alignment) - per live field-test feedback (2026-07-17) the
    // speed/altitude readout is taller than the ruler's own strip for readability, so the
    // earlier, strict "never overlap the ruler" height limit was dropped (the boxless,
    // shadowed text no longer obscures it distractingly because of this).
    private static final int RULER_MARGIN_PX = 10;

    // Small speed/altitude readout WITHOUT a background (transparent, shadowed text) over
    // the LIVE MAP, in the strip next to the ruler, plus a clock in the bottom-right corner.
    private FrameLayout buildMapOverlay(Context ctx, int w, int h) {
        FrameLayout overlay = new FrameLayout(ctx);

        // Speed + altitude: STACKED (live field-test feedback, 2026-07-17: the earlier,
        // single-line version squeezed into the ruler's 42px strip was unreadably small) -
        // no background, white, bold, with a black shadow for contrast, which provides the
        // contrast even without a solid box, even if it means overlapping the ruler a bit.
        android.widget.LinearLayout speedAltStack = new android.widget.LinearLayout(ctx);
        speedAltStack.setOrientation(android.widget.LinearLayout.VERTICAL);

        // 2026-07-17: smaller (0.11->0.075, 0.075->0.05) per live field-test feedback, AND
        // closer together - setIncludeFontPadding(false) trims the typeface's extra line
        // padding, plus a small negative top margin on the altitude line, so they actually
        // pull together, not just look closer due to the smaller font size.
        mapOverlaySpeedView = new TextView(ctx);
        mapOverlaySpeedView.setTextColor(Color.WHITE);
        mapOverlaySpeedView.setTypeface(Typeface.DEFAULT_BOLD);
        mapOverlaySpeedView.setShadowLayer(4f, 0f, 0f, 0xFF000000);
        mapOverlaySpeedView.setIncludeFontPadding(false);
        mapOverlaySpeedView.setText("--");
        speedAltStack.addView(mapOverlaySpeedView);

        mapOverlayAltView = new TextView(ctx);
        mapOverlayAltView.setTextColor(Color.WHITE);
        mapOverlayAltView.setTypeface(Typeface.DEFAULT_BOLD);
        mapOverlayAltView.setShadowLayer(4f, 0f, 0f, 0xFF000000);
        mapOverlayAltView.setIncludeFontPadding(false);
        // 2026-07-17: live field-test feedback - the earlier Unicode "⛰" character
        // rendered as a plain triangle depending on the phone's font, not mountain-like.
        // A custom vector drawing (a real, 2-3-peak mountain-range silhouette) as a
        // compound drawable, sized to match the text height - more reliable than a font
        // glyph.
        mountainIcon =
            androidx.core.content.ContextCompat.getDrawable(ctx, app.organicmaps.R.drawable.ic_moto_mountain);
        if (mountainIcon != null) {
            mountainIcon = mountainIcon.mutate(); // sized in applyTextSizes()
            mapOverlayAltView.setCompoundDrawablePadding((int) (w * 0.01f));
        }
        mapOverlayAltView.setVisibility(View.GONE);
        android.widget.LinearLayout.LayoutParams altStackLp = new android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        altStackLp.topMargin = (int) (-h * 0.015f);
        speedAltStack.addView(mapOverlayAltView, altStackLp);

        FrameLayout.LayoutParams stackLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.START);
        stackLp.leftMargin = RULER_MARGIN_PX;
        stackLp.bottomMargin = 3;
        overlay.addView(speedAltStack, stackLp);

        // Clock bottom-right - along the right and bottom edges, with its free (top-left)
        // corner slightly rounded. The background color (CLOCK_BG_COLOR) was finalized via
        // live field testing on the motorcycle - see the field's comment.
        clockView = new TextView(ctx);
        clockView.setTextColor(Color.WHITE);
        clockView.setTypeface(Typeface.DEFAULT_BOLD);
        // 2026-07-17: 0.09 -> 0.055 per live field-test feedback (was too big).
        clockView.setGravity(Gravity.CENTER);
        clockView.setText("--:--");
        GradientDrawable clockBg = new GradientDrawable();
        clockBg.setColor(CLOCK_BG_COLOR);
        float radius = h * 0.03f;
        // 8 values: (x,y) radius for each corner, order: top-left, top-right, bottom-right,
        // bottom-left. Only the top-left (free) corner should be rounded.
        clockBg.setCornerRadii(new float[]{radius, radius, 0, 0, 0, 0, 0, 0});
        clockView.setBackground(clockBg);
        int clockPadH = (int) (w * 0.02f);
        int clockPadV = (int) (h * 0.012f);
        clockView.setPadding(clockPadH, clockPadV, clockPadH, clockPadV);
        FrameLayout.LayoutParams clockLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.END);
        overlay.addView(clockView, clockLp);

        return overlay;
    }

    // Called by hudDataRefresh (MotoStreamService, runs on the main thread) roughly every
    // 1 second with live data. Always runs on the main thread, no further scheduling
    // needed. Updates both the full-screen HUD AND the small readout over the live map at
    // once - only one of them is visible at any given time anyway (see showMap()/
    // showHud()).
    void updateHud(String speedText, boolean imperial, @Nullable String altText, @Nullable String navArrow, @Nullable String navDistance) {
        if (hudSpeedView == null) return;
        hudSpeedView.setText(speedText);
        hudUnitView.setText(appContext.getString(imperial
            ? app.organicmaps.R.string.moto_hud_unit_mph : app.organicmaps.R.string.moto_hud_unit_kmh));
        if (altText != null) {
            hudAltView.setText(altText);
            hudAltView.setVisibility(View.VISIBLE);
        } else {
            hudAltView.setVisibility(View.GONE);
        }
        if (navArrow != null) {
            hudNavArrowView.setText(navArrow);
            hudNavArrowView.setVisibility(View.VISIBLE);
            if (navDistance != null) {
                hudNavDistView.setText(navDistance);
                hudNavDistView.setVisibility(View.VISIBLE);
            } else {
                hudNavDistView.setVisibility(View.GONE);
            }
        } else {
            hudNavArrowView.setVisibility(View.GONE);
            hudNavDistView.setVisibility(View.GONE);
        }

        if (mapOverlaySpeedView != null) {
            // Live field-test feedback (2026-07-17): the "km/h" label at the same large
            // size as the number itself blurred together almost unreadably on the small
            // display (looked like "0k") - the unit is now about half the number's size,
            // but stays in the SAME TextView (SpannableString + RelativeSizeSpan), so
            // their baselines line up naturally, no need to position two Views separately.
            String speedFull = appContext.getString(imperial
                ? app.organicmaps.R.string.moto_map_overlay_speed_mph
                : app.organicmaps.R.string.moto_map_overlay_speed, speedText);
            android.text.SpannableString speedSpan = new android.text.SpannableString(speedFull);
            int unitStart = speedFull.indexOf(' ');
            if (unitStart >= 0) {
                speedSpan.setSpan(new android.text.style.RelativeSizeSpan(0.55f), unitStart, speedFull.length(),
                    android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            mapOverlaySpeedView.setText(speedSpan);
            if (altText != null) {
                // The mountain-range icon is now set as a compound drawable (see
                // buildMapOverlay()), only the text is set here.
                mapOverlayAltView.setText(altText);
                mapOverlayAltView.setVisibility(View.VISIBLE);
            } else {
                mapOverlayAltView.setVisibility(View.GONE);
            }
        }
        // The clock is NOT updated here anymore - see the clockTickRunnable comment: it
        // runs on its own schedule, independent of video frame sending.
    }

    // Shows the map View (starts the MapController - takes ownership of the native
    // Surface). The MapController itself was already created in open(), here we just start
    // its lifecycle.
    void showMap(@Nullable Runnable onComplete) {
        mainHandler.post(() -> {
            if (presentation == null || mapController == null) { if (onComplete != null) onComplete.run(); return; }
            if (!mapControllerStarted) {
                mapController.onStart(new SimpleLifecycleOwner());
                mapController.onResume(new SimpleLifecycleOwner());
                mapControllerStarted = true;
            }
            mapView.setVisibility(View.VISIBLE);
            hudLayout.setVisibility(View.GONE);
            if (mapOverlay != null) mapOverlay.setVisibility(View.VISIBLE);
            ensureFollowAndRotateMode();
            if (onComplete != null) onComplete.run();
        });
    }

    // Live field-test feedback (2026-07-16): "choppy" map movement + very slowly updating
    // speed readout. Cause: LocationHelper.calcLocationUpdatesInterval() only requests
    // 100ms GPS updates when the "my position" mode is FOLLOW/FOLLOW_AND_ROTATE (or an
    // active navigation is running) - if the native mode gets stuck on NOT_FOLLOW (e.g.
    // because someone flicked the map on the phone's screen before switching to the
    // motorcycle), the interval jumps to 3000ms, which causes exactly these two symptoms.
    // The motorcycle's display has no "GPS button" to press, so here we force
    // FOLLOW_AND_ROTATE mode from code every time the map becomes active. LocationState only
    // allows switching to the "next mode" (there's no direct "set to X" native call), so we
    // step through it in a loop until we reach it - at most as many times as there are
    // modes, so we never get stuck in an infinite loop on an unexpected native state.
    private void ensureFollowAndRotateMode() {
        try {
            if (!app.organicmaps.sdk.Map.isEngineCreated()) return;
            for (int i = 0; i < 5 && app.organicmaps.sdk.location.LocationState.getMode()
                    != app.organicmaps.sdk.location.LocationState.FOLLOW_AND_ROTATE; i++) {
                app.organicmaps.sdk.location.LocationState.nativeSwitchToNextMode();
            }
        } catch (Exception e) {
            Log.w(TAG, "ensureFollowAndRotateMode error: " + e.getMessage());
        }
    }

    // Shows the HUD, and RELEASES the native Surface (MapController pause/stop) - this is
    // what lets the phone's own MwmActivity connect to the shared native engine while the
    // HUD is showing on the motorcycle's display. The MapController INSTANCE itself is kept
    // (not nulled out) - only its lifecycle is stopped, so showMap() can later restart the
    // same controller.
    void showHud(@Nullable Runnable onComplete) {
        mainHandler.post(() -> {
            if (presentation == null) { if (onComplete != null) onComplete.run(); return; }
            if (mapControllerStarted && mapController != null) {
                SimpleLifecycleOwner owner = new SimpleLifecycleOwner();
                mapController.onPause(owner);
                mapController.onStop(owner);
                mapControllerStarted = false;
            }
            mapView.setVisibility(View.GONE);
            hudLayout.setVisibility(View.VISIBLE);
            if (mapOverlay != null) mapOverlay.setVisibility(View.GONE);
            if (onComplete != null) onComplete.run();
        });
    }

    // Full shutdown - should ONLY be called at the end of the stream
    // (MotoStreamService.stopAll()), not when switching between map/HUD (see the file
    // header comment for why the Surface's producer has to stay stable for the whole
    // session).
    void close() {
        mainHandler.post(() -> {
            if (mapControllerStarted && mapController != null) {
                SimpleLifecycleOwner owner = new SimpleLifecycleOwner();
                mapController.onPause(owner);
                mapController.onStop(owner);
            }
            if (presentation != null) { presentation.dismiss(); presentation = null; }
            if (virtualDisplay != null) { virtualDisplay.release(); virtualDisplay = null; }
            mapController = null;
            mapControllerStarted = false;
            mapView = null;
            hudLayout = null;
            mapOverlay = null;
            mapOverlaySpeedView = null;
            mapOverlayAltView = null;
            clockView = null;
            pendingLocationStart = false;
        });
    }

    // Live field-test feedback (2026-07-17): the top-right live/dead connection indicator
    // dot was removed per request (the connection always stayed reliably alive, the
    // indicator became unnecessary) - we leave the MotoStreamService calls to this method
    // in place (no-op), so nothing needs to change there either.
    void setConnectionLive(boolean live) {
    }

    // See the 2026-09-24 comment on openOnMainThread(): if the LocationHelper.start() call
    // had to be deferred there (because the native engine wasn't ready yet), we patch it in
    // here, when the native engine ACTUALLY signals readiness - this is now safe, because
    // the Framework is guaranteed to exist at this point.
    @Override
    public void onRenderingCreated() {
        if (!pendingLocationStart) return;
        pendingLocationStart = false;
        LocationHelper locationHelper = MwmApplication.from(appContext).getLocationHelper();
        if (!locationHelper.isActive()) {
            Log.i(TAG, "Native engine ready - running the deferred LocationHelper.start()");
            locationHelper.start();
        }
    }

    @Override
    public void onRenderingRestored() {}

    @Override
    public void onRenderingInitializationFinished() {}

    // MapController.onStart()/onResume() expect Lifecycle.Events, but we don't have a real
    // Activity/Fragment lifecycle - we call them with a minimal, static owner instead.
    private static final class SimpleLifecycleOwner implements androidx.lifecycle.LifecycleOwner {
        private final androidx.lifecycle.LifecycleRegistry registry =
            new androidx.lifecycle.LifecycleRegistry(this);
        SimpleLifecycleOwner() {
            registry.setCurrentState(androidx.lifecycle.Lifecycle.State.RESUMED);
        }
        @Override
        public androidx.lifecycle.Lifecycle getLifecycle() { return registry; }
    }
}
