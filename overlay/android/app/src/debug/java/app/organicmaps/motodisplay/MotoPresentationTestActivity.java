package app.organicmaps.motodisplay;

import android.Manifest;
import android.app.Presentation;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import app.organicmaps.MwmApplication;
import app.organicmaps.sdk.MapController;
import app.organicmaps.sdk.MapRenderingListener;
import app.organicmaps.sdk.MapView;
import app.organicmaps.sdk.display.DisplayType;
import app.organicmaps.sdk.location.LocationHelper;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

// Step 2: place the MapView NOT in the visible Activity window, but on our own,
// app-created virtual display via a Presentation - exactly the same pattern that the
// VdmTestActivity TickPresentation test already proved to work. No motorcycle needed: the
// frame captured with ImageReader is saved to a file so it can be checked with adb pull,
// to confirm the map actually renders on it.
public class MotoPresentationTestActivity extends AppCompatActivity implements MapRenderingListener
{
  private static final String TAG = "MotoPresentationTest";
  private static final int W = 800, H = 480, DPI = 160;

  private MapController mMapController;
  private VirtualDisplay mVirtualDisplay;
  private ImageReader mImageReader;
  private Presentation mPresentation;
  private TextView mStatusText;
  private final Handler mHandler = new Handler(Looper.getMainLooper());

  @Override
  protected void onCreate(Bundle savedInstanceState)
  {
    super.onCreate(savedInstanceState);

    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(24, 24, 24, 24);
    mStatusText = new TextView(this);
    mStatusText.setText("Starting...");
    root.addView(mStatusText);
    Button saveBtn = new Button(this);
    saveBtn.setText("Save frame to file");
    saveBtn.setOnClickListener(v -> captureFrame());
    root.addView(saveBtn);
    setContentView(root);

    MwmApplication app = MwmApplication.from(this);
    if (app.getOrganicMaps().arePlatformAndCoreInitialized())
    {
      startVirtualDisplayAndMap();
      return;
    }
    try
    {
      app.initOrganicMaps(this::startVirtualDisplayAndMap);
    }
    catch (IOException e)
    {
      Log.e(TAG, "initOrganicMaps failed", e);
      status("Hiba: initOrganicMaps: " + e.getMessage());
    }
  }

  private void startVirtualDisplayAndMap()
  {
    DisplayManager dm = getSystemService(DisplayManager.class);
    mImageReader = ImageReader.newInstance(W, H, PixelFormat.RGBA_8888, 2);
    mVirtualDisplay = dm.createVirtualDisplay(
        "MotoPresentationTest", W, H, DPI, mImageReader.getSurface(),
        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
    if (mVirtualDisplay == null)
    {
      status("createVirtualDisplay failed (null)");
      return;
    }

    MapView mapView = new MapView(this, DisplayType.Device);
    LocationHelper locationHelper = MwmApplication.from(this).getLocationHelper();
    mMapController = new MapController(mapView, locationHelper, this, null, false);
    getLifecycle().addObserver(mMapController);
    if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED
        && !locationHelper.isActive())
    {
      locationHelper.start();
    }

    mPresentation = new Presentation(this, mVirtualDisplay.getDisplay());
    mPresentation.setContentView(mapView);
    mPresentation.show();

    status("Virtual display + Presentation started (" + W + "x" + H + "). Wait a few seconds "
        + "for the map to load, then press the save button.");
  }

  private void captureFrame()
  {
    if (mImageReader == null) { status("No virtual display yet"); return; }
    Image image = mImageReader.acquireLatestImage();
    if (image == null)
    {
      status("No frame available yet (wait a bit and try again)");
      return;
    }
    try
    {
      Image.Plane plane = image.getPlanes()[0];
      ByteBuffer buffer = plane.getBuffer();
      int pixelStride = plane.getPixelStride();
      int rowStride = plane.getRowStride();
      int rowPadding = rowStride - pixelStride * W;

      Bitmap bitmap = Bitmap.createBitmap(W + rowPadding / pixelStride, H, Bitmap.Config.ARGB_8888);
      bitmap.copyPixelsFromBuffer(buffer);

      File dir = getExternalFilesDir(null);
      File out = new File(dir, "moto_presentation_frame.png");
      try (FileOutputStream fos = new FileOutputStream(out))
      {
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos);
      }
      bitmap.recycle();
      status("Saved: " + out.getAbsolutePath());
      Log.i(TAG, "Frame saved to " + out.getAbsolutePath());
    }
    catch (Exception e)
    {
      Log.e(TAG, "captureFrame failed", e);
      status("Save error: " + e.getMessage());
    }
    finally
    {
      image.close();
    }
  }

  private void status(String msg)
  {
    Log.i(TAG, msg);
    mHandler.post(() -> mStatusText.setText(msg));
  }

  @Override
  protected void onDestroy()
  {
    super.onDestroy();
    if (mPresentation != null) { mPresentation.dismiss(); mPresentation = null; }
    if (mVirtualDisplay != null) { mVirtualDisplay.release(); mVirtualDisplay = null; }
    if (mImageReader != null) { mImageReader.close(); mImageReader = null; }
  }
}
