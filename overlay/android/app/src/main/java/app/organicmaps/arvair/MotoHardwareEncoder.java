package app.organicmaps.arvair;

import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

// Native Android H.264 encoder - replacing an earlier approach built on the factory app's
// own native encoder library, which was dropped because of this.
//
// There are TWO completely separate input paths, depending on device type:
//  - HARDWARE encoder: Surface-based input (the system/GPU draws directly onto this
//    Surface, no manual YUV byte manipulation) - this is the fastest, and we always try this
//    FIRST. Confirmed via live field testing + ffplay (2026-07-12) that Flexible/Image-based
//    buffer input produces a broken, striped picture on the MediaTek hardware encoder
//    (c2.mtk.avc.encoder) - Surface input works around this vendor encoder quirk.
//  - SOFTWARE encoder: manual buffer (Image/ByteBuffer) input. A live field test
//    (2026-07-18, Huawei VOG-L29) proved that Surface input is NOT reliable on software
//    encoders - BOTH available software encoders (c2.android.avc.encoder,
//    OMX.google.h264.encoder) failed with the same IllegalArgumentException at configure().
//    The pattern known from investigating the factory companion app confirms this too:
//    there, createInputSurface() is NEVER called, configure() is always set up with
//    Surface=null, and the YUV420 buffer is fed manually (dequeueInputBuffer ->
//    getInputImage()/getInputBuffer() -> queueInputBuffer). The rewrite after the git
//    history's "before-buffer-encoder-rewrite" tag follows exactly this pattern on the
//    software path.
final class MotoHardwareEncoder {

    private static final String TAG = "MotoHwEncoder";
    private static final String MIME = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final long DEQUEUE_TIMEOUT_US = 10_000;

    // YUV420 color format codes (MediaCodecInfo.CodecCapabilities constants, referenced
    // here by number, the same way the factory companion app does).
    private static final int COLOR_FormatYUV420Planar     = 19;
    private static final int COLOR_FormatYUV420SemiPlanar = 21;
    private static final int COLOR_FormatYUV420Flexible   = 2135033992;

    private MediaCodec codec;
    private Surface inputSurface;
    // Live field-test feedback (2026-07-17): on another manufacturer's phone (Huawei P30
    // Pro, Kirin 980) the connection was established but a picture never appeared - yet
    // there was no trace of it in the log, BECAUSE this class only ever wrote to logcat
    // (Log.e/Log.w) on error, which a remote tester without USB access never sees. From now
    // on the error DETAIL (exception class + message) is stored here, so the caller
    // (MotoStreamService) can print it through its own log(), which is also saved to a file.
    private String lastError;

    // Which encoder we actually ended up selecting (for diagnostics, see MotoStreamService).
    private String selectedCodecName;

    // Buffer-mode (manual YUV feeding) state - used ONLY with the software encoder.
    // imageReader != null <=> we're in buffer mode (getInputSurface()/pumpFrame() decide
    // which path to use based on this).
    private ImageReader imageReader;
    private int bufferColorFormat = -1;
    private int frameW, frameH;

    boolean init(int w, int h, int bitrate, int fps) {
        return init(w, h, bitrate, fps, false);
    }

    // Live field-test feedback (2026-07-17): on a Huawei P30 Pro (Kirin 980) phone the
    // connection was established successfully, but a picture NEVER appeared - no exception,
    // no error, the hardware encoder simply never returned an encoded frame. There's no
    // universal upfront test for this (`codec.start()` looks successful, only the actual
    // data flow afterwards "goes silent") - so instead of trying to guess vendor-specific
    // quirks upfront here, the caller (MotoStreamService) uses a "watchdog" timer to decide
    // whether to switch to the software encoder (see the watchdog logic there), and calls
    // this method again with forceSoftware=true.
    boolean init(int w, int h, int bitrate, int fps, boolean forceSoftware) {
        // IMPORTANT (live regression, 2026-07-17): in the NORMAL case (forceSoftware=false)
        // we select via the OLD, proven createEncoderByType() approach - this uses the
        // system's own, vendor-tested preference order. Our own search that walks the
        // MediaCodecList (listCandidateCodecs()) ONLY runs when explicitly forcing software -
        // it turned out that when this search also ran in the NORMAL, hardware case, it could
        // pick a DIFFERENT (worse-performing) hardware encoder than what the system would
        // have given by default - this broke the picture even on an already-working phone
        // (Motorola Edge 60 Pro).
        // Live field-test experiment (2026-07-19): the Surface-input HW path struggled for a
        // whole evening with unexplainable "freezes every 3-6s, then catches up" / clock
        // jump-back symptoms (suspected B-frames, didn't go away even with the Baseline
        // profile). It's known from investigation that the factory companion app selects a
        // hardware-accelerated encoder by DEFAULT on most devices, BUT - as the comment at
        // the top of this file also says - it NEVER uses Surface input, it always feeds
        // manually via buffers (dequeueInputBuffer/queueInputBuffer), even when the selected
        // encoder itself is hardware. Here we try the same thing: we select a
        // hardware-accelerated encoder BY NAME (listCandidateCodecs(false)), but feed it via
        // the already-proven, stable buffer-input path (until now this only ran when
        // forceSoftware=true) - the goal is to keep the speed of hardware acceleration
        // without the Surface mechanism's (presumed) buffering/ordering problems. The
        // software branch (below) remains INTENTIONALLY unchanged until this experiment
        // proves itself on the actual motorcycle.
        if (!forceSoftware) {
            List<String> hwCandidates = listCandidateCodecs(false); // false = look for hardware encoders
            Exception lastHwException = null;
            String lastHwAttemptedName = null;
            for (String name : hwCandidates) {
                lastHwAttemptedName = name;
                try {
                    codec = MediaCodec.createByCodecName(name);
                    selectedCodecName = name;
                    MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(MIME);
                    int colorFormat = chooseBufferColorFormat(caps, name);
                    if (colorFormat == -1) {
                        throw new IllegalStateException("no supported YUV420 buffer format");
                    }
                    MediaFormat format = buildBufferFormat(w, h, bitrate, fps, colorFormat);
                    // The settings previously proven separately via live field testing for HW
                    // (Baseline profile against B-frames, 0.1s I-frame interval) stay in
                    // effect here too - see the comment on buildSurfaceFormat(), HW_I_FRAME_INTERVAL_SEC.
                    format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                    format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, HW_I_FRAME_INTERVAL_SEC);
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    codec.start();
                    bufferColorFormat = colorFormat;
                    frameW = w;
                    frameH = h;
                    imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
                    Log.i(TAG, "Hardware H.264 encoder started with BUFFER (not Surface) input ("
                        + w + "x" + h + ", codec=" + selectedCodecName + ")");
                    return true;
                } catch (Exception e) {
                    Log.w(TAG, "Hardware (buffer-mode) encoder candidate failed: " + name, e);
                    lastHwException = e;
                    release();
                }
            }
            if (lastHwException != null) {
                recordError(lastHwException, lastHwAttemptedName);
                lastError += " (none of " + hwCandidates.size() + " hardware candidates started: "
                    + hwCandidates + ")";
            } else {
                lastError = "No hardware AVC encoder available on this device";
            }
            return false;
        }

        // Live field-test feedback (2026-07-18, Huawei VOG-L29): BOTH available software
        // encoder candidates (c2.android.avc.encoder, OMX.google.h264.encoder) failed with
        // the same error with Surface input - following the factory companion app's pattern,
        // we switch to manual buffer input here (see buildBufferFormat()/pumpFrame()).
        List<String> candidates = listCandidateCodecs(true);
        Exception lastException = null;
        String lastAttemptedName = null;
        for (String name : candidates) {
            lastAttemptedName = name;
            try {
                codec = MediaCodec.createByCodecName(name);
                selectedCodecName = name;
                MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(MIME);
                int colorFormat = chooseBufferColorFormat(caps, name);
                if (colorFormat == -1) {
                    throw new IllegalStateException("no supported YUV420 buffer format");
                }
                MediaFormat format = buildBufferFormat(w, h, bitrate, fps, colorFormat);
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                bufferColorFormat = colorFormat;
                frameW = w;
                frameH = h;
                // The VirtualDisplay/Presentation (see MotoMapPresentation) will draw INTO
                // this ImageReader (getInputSurface() returns it) - pumpFrame() reads the
                // raw RGBA frames from here, converts them to YUV420, and feeds them into
                // the encoder manually.
                imageReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
                Log.i(TAG, "Software H.264 encoder started with buffer (YUV420, format=" + colorFormat
                    + ") input (" + w + "x" + h + ", codec=" + selectedCodecName + ")");
                return true;
            } catch (Exception e) {
                Log.w(TAG, "Software encoder candidate failed: " + name, e);
                lastException = e;
                release();
            }
        }
        if (lastException != null) {
            recordError(lastException, lastAttemptedName);
            lastError += " (none of " + candidates.size() + " software candidates started: "
                + candidates + ")";
        } else {
            lastError = "No software AVC encoder available on this device";
        }
        return false;
    }

    private MediaFormat buildSurfaceFormat(int w, int h, int bitrate, int fps, boolean wantLowLatency) {
        MediaFormat format = MediaFormat.createVideoFormat(MIME, w, h);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        // Live field-test feedback (2026-07-19, real motorcycle): the clock display
        // sometimes "jumped back" (e.g. 42 -> 41 -> 42 -> 43) - this is the classic symptom
        // of a decode/display reordering caused by B-frames (bidirectionally-predicted
        // frames that reference a future frame). Without specifying a profile, the encoder
        // is free to choose Main/High profile, which allows B-frames - real-time streaming
        // applications (e.g. video calls) therefore always force the Baseline profile,
        // which the CDD requires to be supported on every Android H.264 encoder, and it
        // doesn't allow B-frames, so no reordering can happen either.
        format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        applyCommonFormatFields(format, bitrate, fps, HW_I_FRAME_INTERVAL_SEC);
        // The motorcycle expects a raw, container-less H.264 byte stream - there's no
        // out-of-band channel for SPS/PPS, so they have to be attached to every key frame,
        // it's not enough to send them once at the start of the stream. Hardware encoders
        // handle this themselves if we ask - see the comment on buildBufferFormat() for why
        // this is NOT the case with software encoders.
        format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1);
        if (wantLowLatency) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        return format;
    }

    // Live field test + system log (2026-07-18, own Motorola Edge 60 Pro, with a REAL
    // motorcycle): the software Codec2 encoder (both c2.android.avc.encoder and
    // OMX.google.h264.encoder) does NOT support the KEY_PREPEND_HEADER_TO_SYNC_FRAMES
    // setting AT ALL - the native log literally said: "CCodec: Failed to set
    // KEY_PREPEND_HEADER_TO_SYNC_FRAMES", which made the whole configure() fail with an
    // IllegalArgumentException. This previously looked, mistakenly, like a Huawei-specific/
    // vendor quirk, but it's actually a GENERAL limitation of software encoders. Because of
    // this, we don't ask the encoder for it here - we do the header-repeating manually
    // ourselves (see drainEncodedFrame()/cachedSpsPps).
    private MediaFormat buildBufferFormat(int w, int h, int bitrate, int fps, int colorFormat) {
        MediaFormat format = MediaFormat.createVideoFormat(MIME, w, h);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        // The factory companion app explicitly requests CBR (constant bitrate) mode from
        // the encoder on certain channels/devices - we apply this to both buffer-based
        // branches (HW AND SW), since both call this same method. If a given encoder
        // candidate were to reject it (configure() throwing), the calling loop (on both
        // branches) just tries the NEXT candidate anyway, so this doesn't risk a full
        // shutdown, it just skips that candidate.
        format.setInteger(MediaFormat.KEY_BITRATE_MODE,
            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        applyCommonFormatFields(format, bitrate, fps, 1f);
        return format;
    }

    // Live field-test experiment (2026-07-19): A/B/C test, under clean (improved
    // watchdog-measured) conditions - KEY_I_FRAME_INTERVAL actually accepts a
    // floating-point value too (see applyCommonFormatFields, setFloat), not just an
    // integer, so a key-frame frequency denser than 1 second (e.g. 0.5s) can also be
    // requested, for experimentation.
    private static final float HW_I_FRAME_INTERVAL_SEC = 0.1f;

    private void applyCommonFormatFields(MediaFormat format, int bitrate, int fps, float iFrameIntervalSec) {
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec);
    }

    // Which YUV420 buffer format to choose, following the factory companion app's pattern:
    // in the colorFormats array advertised by the encoder we look, in order, for the
    // flexible/semiPlanar/planar formats, and prefer flexible - EXCEPT for the MediaTek
    // hardware encoder, which the factory app also specifically avoids (not relevant to us
    // here, since this method only runs for software encoders, but we keep the pattern for
    // consistency, in case some mixed-vendor encoder that's nominally "software" but
    // actually mixed shows up).
    private int chooseBufferColorFormat(MediaCodecInfo.CodecCapabilities caps, String codecName) {
        boolean hasFlexible = false, hasSemiPlanar = false, hasPlanar = false;
        for (int cf : caps.colorFormats) {
            if (cf == COLOR_FormatYUV420Flexible) hasFlexible = true;
            else if (cf == COLOR_FormatYUV420SemiPlanar) hasSemiPlanar = true;
            else if (cf == COLOR_FormatYUV420Planar) hasPlanar = true;
        }
        Log.i(TAG, "chooseBufferColorFormat(" + codecName + "): flexible=" + hasFlexible
            + " semiPlanar=" + hasSemiPlanar + " planar=" + hasPlanar);
        boolean avoidFlexible = codecName.toLowerCase(java.util.Locale.ROOT).contains("mtk");
        if (hasFlexible && !avoidFlexible) return COLOR_FormatYUV420Flexible;
        if (hasSemiPlanar) return COLOR_FormatYUV420SemiPlanar;
        if (hasPlanar) return COLOR_FormatYUV420Planar;
        if (hasFlexible) return COLOR_FormatYUV420Flexible; // avoidFlexible, but nothing else is available
        return -1;
    }

    // Live field-test feedback (2026-07-18, Huawei VOG-L29): we include both the exception's
    // original source line (1st stack trace element) and the name of the attempted encoder
    // in the error message, so it's unambiguous from a remote log which exact call and which
    // encoder crashed.
    private void recordError(Exception e, String codecName) {
        StackTraceElement[] trace = e.getStackTrace();
        String origin = trace.length > 0 ? trace[0].toString() : "?";
        lastError = e.getClass().getSimpleName() + ": " + e.getMessage()
            + " [codec=" + codecName + ", origin=" + origin + "]";
        Log.e(TAG, "Encoder init error (" + codecName + ")", e);
    }

    // Known software AVC encoder names, in case the MediaCodecList search below doesn't
    // find anything for some reason - these are present on every Android at the AOSP
    // baseline level.
    private static final String[] KNOWN_SOFTWARE_AVC_NAMES = {
        "c2.android.avc.encoder", "OMX.google.h264.encoder"
    };

    // Collects (not just the FIRST, but ALL) hardware OR software H.264 encoders, as
    // requested, in the system's preference order, plus the known names above at the end
    // (in case they aren't otherwise listed in the MediaCodecList).
    private List<String> listCandidateCodecs(boolean wantSoftware) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (!info.isEncoder()) continue;
                boolean mimeSupported = false;
                for (String type : info.getSupportedTypes()) {
                    if (type.equalsIgnoreCase(MIME)) { mimeSupported = true; break; }
                }
                if (!mimeSupported) continue;

                boolean isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? info.isHardwareAccelerated()
                    : !info.getName().toLowerCase(java.util.Locale.ROOT).startsWith("omx.google");
                if (isHardware == wantSoftware) continue; // wantSoftware -> keep software, else keep hardware

                names.add(info.getName());
            }
        } catch (Exception e) {
            Log.w(TAG, "listCandidateCodecs error: " + e.getMessage());
        }
        if (wantSoftware) {
            for (String name : KNOWN_SOFTWARE_AVC_NAMES) names.add(name);
        }
        return new ArrayList<>(names);
    }

    // See the comment on the lastError field - the caller writes this into the persisted
    // log if init() returned false.
    String getLastError() {
        return lastError;
    }

    String getSelectedCodecName() {
        return selectedCodecName;
    }

    // The VirtualDisplay (live map) OR the HUD renderer (see MotoStreamService) draws here,
    // never simultaneously - see the coordination in MotoMapPresentation.isActive(). In
    // buffer mode (software encoder) this is the ImageReader's Surface, NOT the encoder's
    // Surface - the encoder doesn't have its own input Surface at all in that case, see
    // pumpFrame().
    Surface getInputSurface() {
        return imageReader != null ? imageReader.getSurface() : inputSurface;
    }

    // In buffer mode (software encoder): reads the latest RGBA frame rendered by the
    // Presentation from the ImageReader, converts it to YUV420, and manually feeds it into
    // a free input buffer of the encoder. In Surface mode (hardware encoder) there's
    // nothing to do - the system/GPU has already drawn directly onto the encoder's Surface,
    // so this call is a no-op there. The caller (MotoStreamService) calls this before every
    // drainEncodedFrame(), so there's fresh input before we ask for output.
    boolean pumpFrame() {
        if (imageReader == null || codec == null) return false;
        Image img = null;
        try {
            img = imageReader.acquireLatestImage();
            if (img == null) return false;

            int inIndex = codec.dequeueInputBuffer(0);
            if (inIndex < 0) return false;

            int w = frameW, h = frameH;
            int cw = w / 2, ch = h / 2;
            byte[] y = new byte[w * h];
            byte[] u = new byte[cw * ch];
            byte[] v = new byte[cw * ch];
            Image.Plane rgbaPlane = img.getPlanes()[0];
            convertRgbaToYuv420(rgbaPlane.getBuffer(), rgbaPlane.getRowStride(),
                rgbaPlane.getPixelStride(), w, h, y, u, v);

            long ptsUs = System.nanoTime() / 1000;
            int totalSize = y.length + u.length + v.length;
            if (bufferColorFormat == COLOR_FormatYUV420Flexible) {
                Image encImg = codec.getInputImage(inIndex);
                if (encImg == null) throw new IllegalStateException("getInputImage() null");
                Image.Plane[] planes = encImg.getPlanes();
                writePlaneBytes(planes[0], y, w, h);
                writePlaneBytes(planes[1], u, cw, ch);
                writePlaneBytes(planes[2], v, cw, ch);
            } else {
                ByteBuffer buf = codec.getInputBuffer(inIndex);
                buf.clear();
                if (bufferColorFormat == COLOR_FormatYUV420SemiPlanar) {
                    buf.put(y);
                    for (int i = 0; i < u.length; i++) {
                        buf.put(u[i]);
                        buf.put(v[i]);
                    }
                } else { // COLOR_FormatYUV420Planar
                    buf.put(y);
                    buf.put(u);
                    buf.put(v);
                }
            }
            codec.queueInputBuffer(inIndex, 0, totalSize, ptsUs, 0);
            return true;
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            Log.w(TAG, "pumpFrame error: " + e.getMessage());
            return false;
        } finally {
            if (img != null) img.close();
        }
    }

    // Writes the tightly, row-contiguously stored source bytes into one of the encoder's
    // YUV planes (Y, U or V), respecting the plane's ACTUAL memory layout (rowStride/
    // pixelStride - these can vary by device/encoder, so we CANNOT assume they're stored
    // tightly, without padding).
    private static void writePlaneBytes(Image.Plane plane, byte[] src, int planeW, int planeH) {
        ByteBuffer buf = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        if (pixelStride == 1 && rowStride == planeW) {
            buf.put(src, 0, planeW * planeH);
            return;
        }
        int srcIdx = 0;
        for (int row = 0; row < planeH; row++) {
            int rowStart = row * rowStride;
            for (int col = 0; col < planeW; col++) {
                buf.put(rowStart + col * pixelStride, src[srcIdx++]);
            }
        }
    }

    // RGBA8888 -> YUV420 (BT.601, "studio range") conversion, with standard
    // integer-arithmetic formulas. The chroma (U/V) sampling is SIMPLIFIED: it's computed
    // from the TOP-LEFT pixel of every 2x2 pixel block (not the average of 4 pixels) - this
    // is an acceptable quality tradeoff for speed on the software-encoder fallback path
    // (which only runs anyway when the hardware encoder doesn't work on the device).
    private static void convertRgbaToYuv420(ByteBuffer rgba, int rowStride, int pixelStride,
                                             int w, int h, byte[] y, byte[] u, byte[] v) {
        int cw = w / 2;
        for (int row = 0; row < h; row++) {
            int rowBase = row * rowStride;
            boolean evenRow = (row & 1) == 0;
            int uvRowBase = (row / 2) * cw;
            for (int col = 0; col < w; col++) {
                int idx = rowBase + col * pixelStride;
                int r = rgba.get(idx) & 0xFF;
                int g = rgba.get(idx + 1) & 0xFF;
                int b = rgba.get(idx + 2) & 0xFF;

                int yVal = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                y[row * w + col] = (byte) clamp(yVal);

                if (evenRow && (col & 1) == 0) {
                    int uVal = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                    int vVal = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                    int uvIdx = uvRowBase + (col / 2);
                    u[uvIdx] = (byte) clamp(uVal);
                    v[uvIdx] = (byte) clamp(vVal);
                }
            }
        }
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }

    // In buffer mode (software encoder) the encoder itself doesn't attach SPS/PPS to key
    // frames (see the comment on buildBufferFormat()) - we store it here once, when the
    // encoder signals the format change (INFO_OUTPUT_FORMAT_CHANGED), so we can manually
    // attach it to every key frame afterwards.
    private byte[] cachedSpsPps;

    // Checks whether a new encoded frame has been produced from the content received so
    // far on the Surface/into the buffer. Doesn't block for long - if there's no frame
    // ready at the moment of the call (e.g. because of the encoder's internal pipeline
    // delay), it returns null, which isn't an error.
    byte[] drainEncodedFrame() {
        if (codec == null) return null;
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int outIndex = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US);
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (imageReader != null) {
                    cachedSpsPps = extractSpsPps(codec.getOutputFormat());
                    Log.i(TAG, "Buffer mode: SPS/PPS header cached (" + cachedSpsPps.length + " B)");
                }
                return null;
            }
            if (outIndex >= 0) {
                ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                byte[] result = new byte[info.size];
                outBuf.get(result);
                codec.releaseOutputBuffer(outIndex, false);
                if (result.length == 0) return null;

                boolean isKeyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                if (imageReader != null && isKeyFrame && cachedSpsPps != null && cachedSpsPps.length > 0) {
                    byte[] withHeader = new byte[cachedSpsPps.length + result.length];
                    System.arraycopy(cachedSpsPps, 0, withHeader, 0, cachedSpsPps.length);
                    System.arraycopy(result, 0, withHeader, cachedSpsPps.length, result.length);
                    return withHeader;
                }
                return result;
            }
            return null;
        } catch (Exception e) {
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            Log.w(TAG, "drainEncodedFrame error: " + e.getMessage());
            return null;
        }
    }

    // Concatenates the SPS (csd-0) and PPS (csd-1) into a single raw (Annex-B,
    // start-code-prefixed) byte array that can be sent to the motorcycle - MediaCodec
    // already returns these in this format, no further packaging is needed.
    private static byte[] extractSpsPps(MediaFormat format) {
        int total = 0;
        ByteBuffer csd0 = format.containsKey("csd-0") ? format.getByteBuffer("csd-0") : null;
        ByteBuffer csd1 = format.containsKey("csd-1") ? format.getByteBuffer("csd-1") : null;
        if (csd0 != null) total += csd0.remaining();
        if (csd1 != null) total += csd1.remaining();
        byte[] out = new byte[total];
        int pos = 0;
        if (csd0 != null) {
            ByteBuffer dup = csd0.duplicate();
            int n = dup.remaining();
            dup.get(out, pos, n);
            pos += n;
        }
        if (csd1 != null) {
            ByteBuffer dup = csd1.duplicate();
            int n = dup.remaining();
            dup.get(out, pos, n);
            pos += n;
        }
        return out;
    }

    void release() {
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) { }
            try { codec.release(); } catch (Exception ignored) { }
            codec = null;
        }
        if (inputSurface != null) {
            try { inputSurface.release(); } catch (Exception ignored) { }
            inputSurface = null;
        }
        if (imageReader != null) {
            try { imageReader.close(); } catch (Exception ignored) { }
            imageReader = null;
        }
        bufferColorFormat = -1;
        cachedSpsPps = null;
    }
}
