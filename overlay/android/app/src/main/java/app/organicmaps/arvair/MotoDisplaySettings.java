package app.organicmaps.arvair;

import android.content.Context;
import android.content.SharedPreferences;
import app.organicmaps.sdk.Framework;

/**
 * User-adjustable settings for the motorcycle display (TODO.TXT, 2026-11-29):
 * <ul>
 *   <li>two zoom presets ("Overview" and "Navigation") that the phone's buttons jump to,</li>
 *   <li>a text-size multiplier for the map labels and the HUD texts.</li>
 * </ul>
 * All of these only affect the motorcycle display - the phone's own map keeps the
 * Organic Maps defaults (map labels are reset to 1.0 in onDisplayChangedToDevice()).
 */
public final class MotoDisplaySettings
{
  private static final String PREFS = "moto_prefs"; // same file as MotoConnectActivity

  public static final String KEY_ZOOM_OVERVIEW = "moto_zoom_overview";
  public static final String KEY_ZOOM_NAVIGATION = "moto_zoom_navigation";
  public static final String KEY_TEXT_SCALE_PCT = "moto_text_scale_pct";

  // Organic Maps draw-scale levels (the same numbers as the "zoom" in geo: links).
  public static final int ZOOM_MIN = 8;
  public static final int ZOOM_MAX = 19;
  public static final int DEFAULT_ZOOM_OVERVIEW = 13;
  public static final int DEFAULT_ZOOM_NAVIGATION = 17;

  // Text size choices, in percent.
  public static final int[] TEXT_SCALE_STEPS = {100, 125, 150, 175, 200};

  private MotoDisplaySettings() {}

  private static SharedPreferences prefs(Context c)
  {
    return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
  }

  private static int clampZoom(int z)
  {
    return Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, z));
  }

  public static int getZoomOverview(Context c)
  {
    return clampZoom(prefs(c).getInt(KEY_ZOOM_OVERVIEW, DEFAULT_ZOOM_OVERVIEW));
  }

  public static int getZoomNavigation(Context c)
  {
    return clampZoom(prefs(c).getInt(KEY_ZOOM_NAVIGATION, DEFAULT_ZOOM_NAVIGATION));
  }

  public static void setZoomOverview(Context c, int z)
  {
    prefs(c).edit().putInt(KEY_ZOOM_OVERVIEW, clampZoom(z)).apply();
  }

  public static void setZoomNavigation(Context c, int z)
  {
    prefs(c).edit().putInt(KEY_ZOOM_NAVIGATION, clampZoom(z)).apply();
  }

  public static int getTextScalePct(Context c)
  {
    final int v = prefs(c).getInt(KEY_TEXT_SCALE_PCT, 100);
    for (int step : TEXT_SCALE_STEPS)
      if (step == v)
        return v;
    return 100;
  }

  public static void setTextScalePct(Context c, int pct)
  {
    prefs(c).edit().putInt(KEY_TEXT_SCALE_PCT, pct).apply();
    MotoStreamService.applyTextScaleLive(c);
  }

  /** One step smaller (dir < 0) or bigger (dir > 0) on TEXT_SCALE_STEPS; returns the new %. */
  public static int stepTextScale(Context c, int dir)
  {
    final int cur = getTextScalePct(c);
    int idx = 0;
    for (int i = 0; i < TEXT_SCALE_STEPS.length; i++)
      if (TEXT_SCALE_STEPS[i] <= cur) idx = i;
    idx = Math.max(0, Math.min(TEXT_SCALE_STEPS.length - 1, idx + Integer.signum(dir)));
    setTextScalePct(c, TEXT_SCALE_STEPS[idx]);
    return TEXT_SCALE_STEPS[idx];
  }

  public static float getTextScale(Context c)
  {
    return getTextScalePct(c) / 100f;
  }

  /**
   * Zooms the currently shown map (the motorcycle display while streaming) to the given
   * draw-scale level, animated, through the same native path as the +/- buttons - so the
   * follow / follow-and-rotate mode stays on. NOTE: during active navigation the native
   * auto-zoom may adjust the zoom again afterwards.
   */
  public static void zoomTo(int targetZoom)
  {
    try
    {
      if (!app.organicmaps.sdk.Map.isEngineCreated())
        return;
      final int current = Framework.nativeGetDrawScale();
      final int diff = clampZoom(targetZoom) - current;
      AppLog.add("Zoom preset: " + current + " -> " + targetZoom);
      if (diff != 0)
        Framework.nativeScale(Math.pow(2.0, diff));
    }
    catch (Throwable t)
    {
      AppLog.add("Zoom preset error: " + t);
    }
  }
}
