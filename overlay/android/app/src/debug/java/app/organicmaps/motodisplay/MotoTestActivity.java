package app.organicmaps.motodisplay;

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import app.organicmaps.MwmApplication;
import app.organicmaps.R;
import app.organicmaps.sdk.MapController;
import app.organicmaps.sdk.MapRenderingListener;
import app.organicmaps.sdk.MapView;
import app.organicmaps.sdk.location.LocationHelper;
import java.io.IOException;

// Minimal test: does the map actually render in a plain Activity, without a motorcycle or
// virtual display. Following SplashActivity's pattern, the native Framework must be
// initialized first (MwmApplication.initOrganicMaps) before a MapController may be created.
public class MotoTestActivity extends AppCompatActivity implements MapRenderingListener
{
  private static final String TAG = "MotoTestActivity";

  private MapController mMapController;

  @Override
  protected void onCreate(Bundle savedInstanceState)
  {
    super.onCreate(savedInstanceState);

    // Intentionally NOT calling setContentView() here: the MapView registers its
    // SurfaceHolder callback right at creation, and the Surface could become ready before
    // native Framework/LocationHelper initialization finishes. So the MapView (and its
    // layout) is only created AFTER init COMPLETES.
    MwmApplication app = MwmApplication.from(this);
    if (app.getOrganicMaps().arePlatformAndCoreInitialized())
    {
      createMapController();
      return;
    }

    try
    {
      app.initOrganicMaps(this::createMapController);
    }
    catch (IOException e)
    {
      Log.e(TAG, "initOrganicMaps failed", e);
    }
  }

  private void createMapController()
  {
    setContentView(R.layout.activity_moto_test);
    MapView mapView = findViewById(R.id.map);
    LocationHelper locationHelper = MwmApplication.from(this).getLocationHelper();
    mMapController = new MapController(mapView, locationHelper, this, null, false);
    getLifecycle().addObserver(mMapController);

    // The minimal test hasn't started GPS tracking so far (in the real app SplashActivity
    // does this on first launch) - without it the "center on GPS" button just spins.
    if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            == PackageManager.PERMISSION_GRANTED
        && !locationHelper.isActive())
    {
      locationHelper.start();
    }
  }
}
