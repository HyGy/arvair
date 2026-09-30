package app.organicmaps.arvair;

import android.graphics.Rect;
import android.hardware.Camera;
import android.os.Bundle;
import android.util.Log;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import com.journeyapps.barcodescanner.BarcodeView;
import com.journeyapps.barcodescanner.CaptureActivity;
import com.journeyapps.barcodescanner.DecoratedBarcodeView;
import com.journeyapps.barcodescanner.camera.CameraInstance;
import com.journeyapps.barcodescanner.camera.CameraSettings;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class PortraitCaptureActivity extends CaptureActivity {

    private static final String TAG = "PortraitCapture";
    private static final float MAX_ZOOM = 6.0f;
    private static final long CAMERA_READY_DELAY_MS = 800;

    private DecoratedBarcodeView scannerView;
    private ScaleGestureDetector scaleDetector;
    private GestureDetector tapDetector;
    private float currentZoom = 1.0f;

    private Spinner cameraSpinner;
    private SeekBar exposureSeekBar;
    private SeekBar zoomSeekBar;
    private TextView exposureLabel;
    private TextView zoomLabel;

    private final List<Integer> cameraIds = new ArrayList<>();
    private int minExposure = 0;
    private int maxExposure = 0;
    private boolean cameraSpinnerReady = false;

    // The library's default initializeContent() loads its own zxing_capture layout; here we
    // load our own instead (with the same zxing_barcode_scanner ID).
    @Override
    protected DecoratedBarcodeView initializeContent() {
        setContentView(app.organicmaps.R.layout.activity_moto_qr_scan);
        scannerView = findViewById(app.organicmaps.R.id.zxing_barcode_scanner);
        return scannerView;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        scaleDetector = new ScaleGestureDetector(this,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                @Override
                public boolean onScale(ScaleGestureDetector d) {
                    currentZoom = Math.max(1.0f, Math.min(MAX_ZOOM, currentZoom * d.getScaleFactor()));
                    applyZoom(currentZoom);
                    updateZoomUi();
                    return true;
                }
            });

        tapDetector = new GestureDetector(this,
            new GestureDetector.SimpleOnGestureListener() {
                @Override
                public boolean onSingleTapConfirmed(MotionEvent e) {
                    focusAt(e.getX(), e.getY());
                    return true;
                }
            });

        if (scannerView != null) {
            scannerView.setOnTouchListener((v, event) -> {
                scaleDetector.onTouchEvent(event);
                if (!scaleDetector.isInProgress()) {
                    tapDetector.onTouchEvent(event);
                }
                return true;
            });
        }

        exposureLabel = findViewById(app.organicmaps.R.id.exposure_label);
        zoomLabel = findViewById(app.organicmaps.R.id.zoom_label);
        cameraSpinner = findViewById(app.organicmaps.R.id.camera_spinner);
        exposureSeekBar = findViewById(app.organicmaps.R.id.exposure_seekbar);
        zoomSeekBar = findViewById(app.organicmaps.R.id.zoom_seekbar);

        setupCameraSpinner();
        setupZoomSeekBar();

        // The camera opens asynchronously, we read its parameters after a short delay
        if (scannerView != null) {
            scannerView.postDelayed(this::setupExposureSeekBar, CAMERA_READY_DELAY_MS);
        }
    }

    // List available cameras and populate the dropdown
    private void setupCameraSpinner() {
        if (cameraSpinner == null) return;
        cameraIds.clear();
        List<String> labels = new ArrayList<>();
        int count = Camera.getNumberOfCameras();
        int defaultSelection = 0;
        for (int i = 0; i < count; i++) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(i, info);
            String facing = (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK)
                ? "back" : "front";
            labels.add("Camera " + i + " (" + facing + ")");
            cameraIds.add(i);
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK && defaultSelection == 0) {
                defaultSelection = i;
            }
        }

        if (labels.isEmpty()) {
            labels.add("No camera available");
            cameraSpinner.setEnabled(false);
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(
            this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        cameraSpinner.setAdapter(adapter);
        cameraSpinner.setSelection(defaultSelection);

        cameraSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!cameraSpinnerReady) {
                    // The first call comes automatically at startup, no need to switch
                    cameraSpinnerReady = true;
                    return;
                }
                if (position >= 0 && position < cameraIds.size()) {
                    switchCamera(cameraIds.get(position));
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void switchCamera(int cameraId) {
        if (scannerView == null) return;
        Log.i(TAG, "Camera switch: " + cameraId);
        try {
            CameraSettings settings = new CameraSettings();
            settings.setRequestedCameraId(cameraId);
            scannerView.getBarcodeView().setCameraSettings(settings);
            scannerView.pause();
            scannerView.resume();
        } catch (Exception e) {
            Log.w(TAG, "Camera switch error: " + e.getMessage());
        }

        // The new camera may have a different zoom/exposure range -> reset
        currentZoom = 1.0f;
        updateZoomUi();
        if (zoomSeekBar != null) zoomSeekBar.setProgress(0);
        scannerView.postDelayed(this::setupExposureSeekBar, CAMERA_READY_DELAY_MS);
    }

    // Focus + exposure at the touch point
    private void focusAt(float touchX, float touchY) {
        if (scannerView == null) return;
        BarcodeView bv = scannerView.getBarcodeView();
        int w = scannerView.getWidth();
        int h = scannerView.getHeight();
        if (w == 0 || h == 0) return;

        // In portrait mode the sensor is rotated by 90°:
        // screen-X → camera-Y, screen-Y → camera-X (reversed)
        int camX = (int) ((1.0f - touchY / h) * 2000 - 1000);
        int camY = (int) ((touchX / w) * 2000 - 1000);
        camX = Math.max(-900, Math.min(900, camX));
        camY = Math.max(-900, Math.min(900, camY));

        final Rect focusRect = new Rect(camX - 150, camY - 150, camX + 150, camY + 150);
        final Camera.Area area = new Camera.Area(focusRect, 1000);

        bv.changeCameraParameters(params -> {
            if (params.getMaxNumFocusAreas() > 0) {
                params.setFocusAreas(Collections.singletonList(area));
            }
            if (params.getMaxNumMeteringAreas() > 0) {
                params.setMeteringAreas(Collections.singletonList(area));
            }
            params.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
            return params;
        });

        Camera camera = getCameraViaReflection(bv);
        if (camera != null) {
            try {
                camera.cancelAutoFocus();
                camera.autoFocus(null);
            } catch (Exception e) {
                Log.w(TAG, "autoFocus error: " + e.getMessage());
            }
        }
    }

    // Wire up the zoom slider (0-100 -> 1.0x-MAX_ZOOMx)
    private void setupZoomSeekBar() {
        if (zoomSeekBar == null) return;
        zoomSeekBar.setMax(100);
        zoomSeekBar.setProgress(0);
        zoomSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                currentZoom = 1.0f + (MAX_ZOOM - 1.0f) * progress / 100f;
                applyZoom(currentZoom);
                updateZoomUi();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
    }

    private void updateZoomUi() {
        if (zoomLabel != null) {
            zoomLabel.setText(getString(app.organicmaps.R.string.moto_qr_zoom_format, currentZoom));
        }
        if (zoomSeekBar != null) {
            int progress = Math.round((currentZoom - 1.0f) / (MAX_ZOOM - 1.0f) * 100);
            if (zoomSeekBar.getProgress() != progress) {
                zoomSeekBar.setProgress(progress);
            }
        }
    }

    // Set zoom from a pinch gesture or from the slider
    private void applyZoom(float scale) {
        if (scannerView == null) return;
        scannerView.getBarcodeView().changeCameraParameters(params -> {
            if (!params.isZoomSupported()) return params;
            int maxZoom = params.getMaxZoom();
            int zoomIdx = Math.round((scale - 1.0f) / (MAX_ZOOM - 1.0f) * maxZoom);
            params.setZoom(Math.max(0, Math.min(maxZoom, zoomIdx)));
            return params;
        });
    }

    // Wire up the exposure (brightness) slider - the range is queried from the camera
    private void setupExposureSeekBar() {
        if (scannerView == null || exposureSeekBar == null) return;
        scannerView.getBarcodeView().changeCameraParameters(params -> {
            minExposure = params.getMinExposureCompensation();
            maxExposure = params.getMaxExposureCompensation();
            runOnUiThread(this::configureExposureSeekBar);
            return params;
        });
    }

    private void configureExposureSeekBar() {
        if (exposureSeekBar == null) return;
        if (minExposure == 0 && maxExposure == 0) {
            exposureSeekBar.setEnabled(false);
            if (exposureLabel != null) exposureLabel.setText(app.organicmaps.R.string.moto_qr_exposure_unsupported);
            return;
        }
        exposureSeekBar.setEnabled(true);
        exposureSeekBar.setMax(maxExposure - minExposure);
        exposureSeekBar.setProgress(-minExposure); // 0 = default
        if (exposureLabel != null) exposureLabel.setText(app.organicmaps.R.string.moto_qr_exposure_default);

        exposureSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!fromUser) return;
                int compensation = progress + minExposure;
                applyExposure(compensation);
                if (exposureLabel != null)
                    exposureLabel.setText(getString(app.organicmaps.R.string.moto_qr_exposure_format, compensation));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
    }

    private void applyExposure(int compensation) {
        if (scannerView == null) return;
        scannerView.getBarcodeView().changeCameraParameters(params -> {
            params.setExposureCompensation(compensation);
            return params;
        });
    }

    // Get the Camera: BarcodeView → CameraInstance.cameraManager → CameraManager.camera
    private Camera getCameraViaReflection(BarcodeView bv) {
        try {
            CameraInstance ci = bv.getCameraInstance();
            if (ci == null) return null;
            Field mgrField = ci.getClass().getDeclaredField("cameraManager");
            mgrField.setAccessible(true);
            Object mgr = mgrField.get(ci);
            if (mgr == null) return null;
            Field camField = mgr.getClass().getDeclaredField("camera");
            camField.setAccessible(true);
            return (Camera) camField.get(mgr);
        } catch (Exception e) {
            Log.w(TAG, "Camera reflection error: " + e.getMessage());
            return null;
        }
    }
}
