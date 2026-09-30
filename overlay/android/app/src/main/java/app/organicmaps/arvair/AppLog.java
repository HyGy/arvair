package app.organicmaps.arvair;

import android.content.Context;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

public class AppLog {
    private static final int MAX_LINES = 500;
    private static final String LOG_FILE = "arvair.log";
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault());

    private static final List<String> lines = new ArrayList<>();
    private static Context appContext;
    private static boolean initialized = false;

    public static void init(Context ctx) {
        appContext = ctx.getApplicationContext();
        if (!initialized) {
            initialized = true;
            loadFromFile();

            try {
                android.content.pm.PackageInfo pi = appContext.getPackageManager()
                    .getPackageInfo(appContext.getPackageName(), 0);
                long versionCode = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                    ? pi.getLongVersionCode() : pi.versionCode;
                // versionCode/versionName have day-level granularity (see build.gradle), so
                // multiple builds within the same day can't be told apart - so we also print
                // the ACTUAL install/update time (lastUpdateTime), which is guaranteed to
                // change on every APK swap.
                String installedAt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                    .format(new Date(pi.lastUpdateTime));
                add("=== App starting: version=" + pi.versionName + " (" + versionCode
                    + "), installed/updated=" + installedAt + " ===");
            } catch (Exception ignored) { }
        }
    }

    // Callers (the log() methods in MotoConnectActivity/MotoStreamService) also reuse the
    // returned, timestamped line in the on-screen text - so timestamp formatting happens in
    // this one place only, not duplicated.
    public static synchronized String add(String msg) {
        String line = FMT.format(new Date()) + "  " + msg;
        lines.add(line);
        if (lines.size() > MAX_LINES) lines.remove(0);
        appendToFile(line);
        return line;
    }

    public static synchronized String getText() {
        StringBuilder sb = new StringBuilder();
        for (String l : lines) sb.append(l).append("\n");
        return sb.toString();
    }

    public static synchronized void clear() {
        lines.clear();
        if (appContext != null) new File(appContext.getFilesDir(), LOG_FILE).delete();
    }

    private static void loadFromFile() {
        if (appContext == null) return;
        File f = new File(appContext.getFilesDir(), LOG_FILE);
        if (!f.exists()) return;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String l;
            while ((l = br.readLine()) != null) lines.add(l);
            while (lines.size() > MAX_LINES) lines.remove(0);
        } catch (IOException ignored) {}
    }

    private static void appendToFile(String line) {
        if (appContext == null) return;
        try (FileWriter fw = new FileWriter(new File(appContext.getFilesDir(), LOG_FILE), true)) {
            fw.write(line + "\n");
        } catch (IOException ignored) {}
    }
}
