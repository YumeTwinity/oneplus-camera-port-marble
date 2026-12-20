package com.oplus.camera;

import android.app.Application;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.media.ExifInterface;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaActionSound;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.util.Size;
import android.view.Surface;
import android.view.View;
import android.widget.Toast;

import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Direct Camera2 capture/video/lens backend wired into OPlus Camera's NATIVE UI
 * (zero custom overlay views).
 */
public final class MarbleCaptureHelper {
    private static final String TAG = "MarbleCapture";

    private static volatile Object sOcsDevice;
    private static volatile Surface sPreviewSurface;
    private static volatile Surface sSessionPreviewSurface;
    private static volatile String sCurrentCamId = "0";
    private static volatile String sLastRearCamId = "0";
    private static volatile float sZoomRatio = 1.0f;
    private static CameraDevice sActiveCamDevice;
    private static CameraDevice sLastCamDevice;
    private static CameraCaptureSession sCaptureSession;
    private static ImageReader sJpegReader;
    private static String sJpegReaderCamId;
    private static boolean sNightJpegReader;
    private static boolean sPortraitJpegReader;
    private static HandlerThread sBgThread;
    private static Handler sBgHandler;
    private static MediaActionSound sSound;
    private static volatile boolean sCapturing = false;
    private static volatile NightCaptureProgress sNightCapture;
    private static volatile boolean sSwitching = false;
    private static volatile Surface sPendingReadySurface = null;
    private static final java.util.concurrent.atomic.AtomicLong sOpenToken =
        new java.util.concurrent.atomic.AtomicLong();
    private static volatile int sLastIso = 0;
    private static volatile long sLastExposureNs = 0L;
    private static volatile float sLastAperture = 0f;

    // Video recording state + OPlus native VideoRecordingTimeUI (Lzp/u0; -> w0:Lxq/z2;)
    private static volatile boolean sRecording = false;
    private static volatile boolean sVideoBusy = false;
    private static MediaRecorder sMediaRecorder;
    private static Surface sRecordSurface;
    private static ParcelFileDescriptor sVideoPfd;
    private static Uri sVideoUri;
    private static String sVideoName;

    private static final Handler sMainHandler = new Handler(Looper.getMainLooper());
    private static volatile Object sNativeCameraUI; // Lzp/u0;
    private static volatile Object sBlurAnimator;   // Lxq/f;
    private static volatile Object sThumbnailUI;    // Lcq/x1;
    private static volatile Object sFocusPresenter; // Lug/i0;
    private static volatile Object sFocusStateMgr;  // Lug/z1;
    private static volatile Uri sLastSavedUri;
    private static volatile String sLastSavedMime;
    private static volatile long sRecStartElapsed;
    private static volatile long sVideoPausedAt;
    private static volatile boolean sVideoControlsEnabled;
    private static final int VIDEO_SNAPSHOT_BUTTON = 0x7f0905ee;
    private static final int VIDEO_PAUSE_BUTTON = 0x7f090836;
    private static final int VIDEO_MAIN_SHUTTER = 0x7f090684;
    private static final int VIDEO_PAUSE_ICON = 0x7f0802dd;
    private static final int VIDEO_RESUME_ICON = 0x7f0802cb;
    private static final int VIDEO_PAUSE_LABEL = 0x7f110239;
    private static final int VIDEO_RESUME_LABEL = 0x7f11023a;
    private static final int CAMERA_SWITCH_BUTTON = 0x7f090714;
    private static final int GALLERY_THUMBNAIL = 0x7f09076e;
    private static final java.util.Map<android.view.View, Integer> sHiddenVideoViews =
        new java.util.HashMap<>();

    public static void setFocusPresenter(Object p) {
        sFocusPresenter = p;
        Log.i(TAG, "setFocusPresenter: " + p);
    }

    public static void setFocusStateManager(Object m) {
        sFocusStateMgr = m;
        Log.i(TAG, "setFocusStateManager: " + m);
        updateProVideoOverlayVisibility("professional".equals(sCameraMode));
    }

    private static void triggerNativeFocusUI(final int x, final int y, final int w, final int h) {
        sMainHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    Object fsm = sFocusStateMgr;
                    if (fsm != null) {
                        setField(fsm, "c", Boolean.TRUE);
                        if (w > 0) setField(fsm, "n", Integer.valueOf(w));
                        if (h > 0) setField(fsm, "o", Integer.valueOf(h));
                    }
                    Object fp = sFocusPresenter;
                    if (fp != null) {
                        Method i1 = fp.getClass().getMethod("I1", int.class, int.class, int.class, boolean.class);
                        i1.invoke(fp, x, y, 1, false);
                        Log.i(TAG, "triggerNativeFocusUI called fp.I1(" + x + "," + y + ") fsm=" + fsm);
                    } else {
                        Log.w(TAG, "triggerNativeFocusUI: sFocusPresenter is null!");
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "triggerNativeFocusUI failed", t);
                }
            }
        });
    }

    public static void setThumbnailUI(Object thumbUi) {
        sThumbnailUI = thumbUi;
    }

    public static boolean onThumbnailClick(Object thumbUi) {
        if (!sRecording && !sVideoBusy) openGalleryDirect();
        return true;
    }

    public static boolean openQrScanner(Activity activity) {
        if (activity == null) return false;
        android.content.Intent scan = new android.content.Intent("coloros.intent.action.OBJECT_SCANNER")
            .setPackage("com.coloros.ocrscanner")
            .putExtra("extra_from_package", activity.getPackageName())
            .putExtra("need_show_backicon", true);
        try {
            activity.startActivity(scan);
            return true;
        } catch (android.content.ActivityNotFoundException | SecurityException error) {
            Log.w(TAG, "Unable to open ColorOS QR scanner", error);
            return false;
        }
    }

    private static void refreshThumbnail(final Uri uri, final String mime) {
        if (uri == null) return;
        sLastSavedUri = uri;
        sLastSavedMime = mime;
        // Native thumbnail refresh can make the Gallery control visible during recording.
        if (sRecording && "image/jpeg".equals(mime)) return;
        ensureBg();
        sBgHandler.post(new Runnable() {
            @Override public void run() {
                android.graphics.Bitmap thumb = null;
                try {
                    Application app = getApp();
                    if (app != null) {
                        thumb = app.getContentResolver().loadThumbnail(uri, new Size(240, 240), null);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "refreshThumbnail decode failed", t);
                }
                final android.graphics.Bitmap finalThumb = thumb;
                sMainHandler.post(new Runnable() {
                    @Override public void run() {
                        if (sRecording && "image/jpeg".equals(mime)) return;
                        Object ui = sThumbnailUI;
                        if (ui == null) return;
                        try {
                            setField(ui, "Z", uri);
                            Object iv = getField(ui, "d");
                            if (iv != null && finalThumb != null) {
                                Method z2 = iv.getClass().getMethod("z2", android.graphics.Bitmap.class, int.class, boolean.class, boolean.class);
                                z2.invoke(iv, finalThumb, 0, true, false);
                                Log.i(TAG, "Thumbnail updated instantly for uri=" + uri);
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "refreshThumbnail UI update failed", t);
                        }
                    }
                });
            }
        });
    }

    public static void setBlurAnimator(Object anim) {
        sBlurAnimator = anim;
    }

    private static void dismissBlur() {
        Runnable r = new Runnable() {
            @Override public void run() {
                Object anim = sBlurAnimator;
                if (anim == null) return;
                try {
                    Method m7 = anim.getClass().getMethod("M7");
                    m7.invoke(anim);
                } catch (Throwable ignored) {}
                try {
                    Method k7 = anim.getClass().getMethod("K7", boolean.class, boolean.class, boolean.class);
                    k7.invoke(anim, true, true, true);
                } catch (Throwable ignored) {}
                try {
                    Method h7 = anim.getClass().getMethod("H7");
                    h7.invoke(anim);
                } catch (Throwable ignored) {}
            }
        };
        sMainHandler.postDelayed(r, 80L);
        sMainHandler.postDelayed(r, 350L);
    }

    private static final Runnable sNativeTimerTick = new Runnable() {
        @Override public void run() {
            if (!sRecording) return;
            long pausedAt = sVideoPausedAt;
            long elapsedMs = (pausedAt == 0 ? SystemClock.elapsedRealtime() : pausedAt) - sRecStartElapsed;
            updateNativeRecTimer(elapsedMs);
            if (sVideoControlsEnabled) {
                alignNativeVideoButtons();
                for (int id : new int[] {GALLERY_THUMBNAIL, CAMERA_SWITCH_BUTTON}) {
                    hideIdleVideoControl(nativeVideoButton(id));
                }
            }
            sMainHandler.postDelayed(this, 500L);
        }
    };

    private static volatile boolean sProMode;
    private static volatile boolean sProVideoMode = false;
    private static volatile boolean sProRawEnabled = false;
    private static volatile boolean sLivePhotoEnabled = false;
    private static ImageReader sRawReader;
    private static String sRawReaderCamId;
    private static volatile boolean sSessionHasRaw = false;
    private static final Object sRawLock = new Object();
    private static Image sPendingRawImage;
    private static TotalCaptureResult sPendingRawResult;
    private static CameraCharacteristics sPendingRawChars;
    private static int sPendingRawOrientation;
    private static boolean sRawCapturePending;
    private static volatile String sCameraMode = "common";
    private static volatile int sMiviSessionOp = 0;
    private static volatile boolean sWarmSessionPending = false;
    private static volatile boolean sSnapWhenWarmReady = false;
    private static final int MIVI_OP_NORMAL = 0xff0a;
    private static final int MIVI_OP_SUPER_NIGHT = 0xff0c;
    private static final int MIVI_OP_ANTI_SHAKE = 0xff0d;
    private static final int MIVI_OP_VIDEO_HDR = 0xff10;
    private static final int MIVI_OP_BOKEH = 0xff12;
    // Xiaomi's Bokeh tags use a NUL-terminated aperture string in a byte array.
    private static final byte[] REAR_BOKEH_APERTURE = {'2', '.', '0', 0};
    private static final int MIVI_OP_VIDEO_NORMAL = 0xff13;
    private static final int MIVI_OP_VIDEO_HDR10 = 0xff14;
    private static volatile String sVideoSizePref;
    private static volatile int sVideoFpsPref;
    private static volatile Boolean sVideoSuperEis;
    private static volatile boolean sVideoSuperEisWide;
    private static volatile Boolean sVideoHdr;
    private static volatile Boolean sMainVideoHdrSupported;
    private static volatile Boolean sVideoHevc;
    private static volatile int sActiveVideoFps = 30;
    private static volatile boolean sActiveVideoEis = false;
    private static volatile boolean sActiveVideoHdr = false;
    private static volatile boolean sVideoSessionActive = false;
    private static volatile Size sActiveVideoSize = new Size(1920, 1080);
    private static volatile long sResumeModePreviewUntil;
    private static volatile String sPreviewMode;
    private static volatile boolean sPhotoPreviewFromNight;
    private static volatile Size sPendingWarmPreviewSize;
    private static volatile Object sWarmPreviewToken;
    private static volatile Size sActivePreviewSize;
    private static volatile String sPhotoRatioPref;
    private static volatile Object sLastShutterMode;
    private static volatile boolean sIntervalShotInFlight;
    private static volatile long sIntervalActiveReqId;
    private static final java.util.concurrent.atomic.AtomicLong sIntervalReqSeq =
        new java.util.concurrent.atomic.AtomicLong(1L);
    private static volatile boolean sFullResolutionReader;
    private static volatile int sProWhiteBalanceKelvin;
    private static volatile int sProMeteredIso;
    private static volatile long sProMeteredExposure;
    private static final java.util.concurrent.ExecutorService sPhotoWriter =
        java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.concurrent.atomic.AtomicInteger sPendingPhotos =
        new java.util.concurrent.atomic.AtomicInteger();

    private static final CameraCaptureSession.CaptureCallback sProMetering =
        new CameraCaptureSession.CaptureCallback() {
            @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                                     TotalCaptureResult result) {
                if (!sProMode || hasFullManualExposure()) return;
                Integer iso = result.get(TotalCaptureResult.SENSOR_SENSITIVITY);
                Long exposure = result.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME);
                if (iso != null && iso > 0) sProMeteredIso = iso;
                if (exposure != null && exposure > 0) sProMeteredExposure = exposure;
            }
        };

    public static List<Integer> getProWhiteBalanceValues(List<Integer> values) {
        if (!sProMode || (values != null && !values.isEmpty())) return values;
        List<Integer> fallback = new ArrayList<>();
        for (int kelvin = 2000; kelvin <= 8000; kelvin += 100) fallback.add(kelvin);
        return fallback;
    }

    public static void onProPreference(String key, Object value) {
        onVideoPreference(key, value);
        if (key != null && key.startsWith("pref_live_photo_key") && value != null) {
            String lp = String.valueOf(value);
            boolean enabled = "on".equalsIgnoreCase(lp) || "1".equals(lp) || "true".equalsIgnoreCase(lp);
            if (enabled != sLivePhotoEnabled) {
                sLivePhotoEnabled = enabled;
                if (!enabled) MarbleLivePhoto.stop();
                Log.i(TAG, "Live Photo preference " + key + "=" + lp + " -> enabled=" + enabled);
            }
            return;
        }
        if (key != null && (key.startsWith("pref_raw_control_key") || key.startsWith("pref_super_raw_control_key")
                || key.startsWith("pref_raw_key"))
                && value != null) {
            String rawStr = String.valueOf(value);
            boolean enabled = !"off".equalsIgnoreCase(rawStr)
                && !"0".equals(rawStr)
                && !"false".equalsIgnoreCase(rawStr)
                && !"jpg".equalsIgnoreCase(rawStr)
                && !rawStr.isEmpty();
            if (enabled != sProRawEnabled) {
                sProRawEnabled = enabled;
                Log.i(TAG, "Pro RAW preference " + key + "=" + rawStr + " -> enabled=" + enabled);
                if ("professional".equals(sCameraMode)) {
                    requestPhotoPreviewRefresh();
                }
            }
            return;
        }
        if (key != null && key.startsWith("pref_camera_photo_ratio_key") && value != null) {
            String ratio = String.valueOf(value);
            if (!ratio.equals(sPhotoRatioPref)) {
                sPhotoRatioPref = ratio;
                armPreviewTransition();
                requestPhotoPreviewRefresh();
                Log.i(TAG, "Native photo ratio preference " + key + "=" + ratio);
            }
            return;
        }
        if (!sProMode || !"pref_professional_whitebalance_key".equals(key)) return;
        try {
            int kelvin = Integer.parseInt(String.valueOf(value));
            setProWhiteBalance(kelvin >= 2000 && kelvin <= 8000 ? kelvin : 0);
        } catch (NumberFormatException ignored) {
            setProWhiteBalance(0);
        }
    }

    private static volatile long sLastVideoPreviewFrame;
    private static volatile boolean sVideoPreviewEis;

    private static final Runnable sRefreshPhotoPreview = () -> {
        Object ocsDevice = sOcsDevice;
        Surface preview = sPreviewSurface;
        if (isVideoMode(sCameraMode) || sRecording || sVideoBusy || sSwitching || sCapturing
                || sWarmSessionPending || ocsDevice == null || preview == null || !preview.isValid()
                || !(getField(ocsDevice, "mCameraDevice") instanceof CameraDevice)) return;
        String cid = sCurrentCamId != null ? sCurrentCamId : "0";
        Size desired = pickPreviewSize(cid, sCameraMode);
        if (desired.equals(sActivePreviewSize) && sSessionHasRaw == shouldUseProRaw(cid)) return;
        armPreviewTransition();
        sCaptureSession = null;
        sLastCamDevice = null;
        sActivePreviewSize = null;
        setField(ocsDevice, "mFirstFrame", false);
        onDeviceReady(ocsDevice, preview);
    };

    private static void requestPhotoPreviewRefresh() {
        if (isVideoMode(sCameraMode) || sRecording || sVideoBusy || sOcsDevice == null) return;
        ensureBg();
        sBgHandler.removeCallbacks(sRefreshPhotoPreview);
        sBgHandler.postDelayed(sRefreshPhotoPreview, 150L);
    }

    private static final Runnable sRefreshVideoPreview = () -> {
        Object ocsDevice = sOcsDevice;
        Surface preview = sPreviewSurface;
        if (!isVideoMode(sCameraMode) || sRecording || sVideoBusy || sSwitching
                || ocsDevice == null || preview == null || !preview.isValid()
                || !(getField(ocsDevice, "mCameraDevice") instanceof CameraDevice)) return;
        CameraCaptureSession session = sCaptureSession;
        boolean requestedEis = Boolean.TRUE.equals(sVideoSuperEis) && !"1".equals(sCurrentCamId);
        if (session != null && requestedEis == sVideoPreviewEis
                && SystemClock.elapsedRealtime() - sLastVideoPreviewFrame < 250L) {
            notifyVideoPreviewReady(session, ocsDevice);
            return;
        }
        if (sWarmSessionPending) return;
        armPreviewTransition();
        sCaptureSession = null;
        sLastCamDevice = null;
        setField(ocsDevice, "mFirstFrame", false);
        onDeviceReady(ocsDevice, preview);
    };

    private static void requestVideoPreviewRefresh() {
        if (!isVideoMode(sCameraMode) || sRecording || sVideoBusy || sOcsDevice == null) return;
        ensureBg();
        sBgHandler.removeCallbacks(sRefreshVideoPreview);
        sBgHandler.postDelayed(sRefreshVideoPreview, 500L);
    }

    private static void onVideoPreference(String key, Object value) {
        if (key == null || value == null) return;
        String str = String.valueOf(value);
        if (key.startsWith("pref_video_size_key")) {
            if (str.contains("4k") || str.contains("720") || str.contains("1080")) {
                sVideoSizePref = str;
                requestVideoPreviewRefresh();
                Log.i(TAG, "Native video size preference " + key + "=" + str);
            }
        } else if (key.startsWith("pref_video_fps_key")) {
            try {
                int fps = Integer.parseInt(str.trim());
                if (fps == 30 || fps == 60 || fps == 24) {
                    int selected = fps == 60 ? 60 : 30;
                    if (sVideoFpsPref != selected) {
                        sVideoFpsPref = selected;
                        requestVideoPreviewRefresh();
                        Log.i(TAG, "Native video fps preference " + key + "=" + selected);
                    }
                }
            } catch (NumberFormatException ignored) {}
        } else if (key.startsWith("pref_video_super_eis_key") || key.startsWith("pref_master_video_eis_key")) {
            boolean enabled = "on".equalsIgnoreCase(str) || Boolean.TRUE.equals(value);
            sVideoSuperEis = enabled;
            Log.i(TAG, "Native video Super EIS preference " + key + "=" + enabled);
            if (!enabled && sVideoSuperEisWide) {
                sVideoSuperEisWide = false;
                if (isVideoMode(sCameraMode) && !sRecording && !sSwitching && "2".equals(sCurrentCamId)) {
                    openCameraId("0", null);
                    return;
                }
            }
            requestVideoPreviewRefresh();
        } else if (key.startsWith("pref_super_eis_wide_key")) {
            boolean wide = "true".equalsIgnoreCase(str) || "on".equalsIgnoreCase(str) || Boolean.TRUE.equals(value);
            if (sVideoSuperEisWide != wide) {
                sVideoSuperEisWide = wide;
                Log.i(TAG, "Native video Super EIS wide preference " + key + "=" + wide);
                if (isVideoMode(sCameraMode) && !sRecording && !sSwitching && !"1".equals(sCurrentCamId)) {
                    String target = wide ? "2" : "0";
                    if (!target.equals(sCurrentCamId)) {
                        sZoomRatio = 1.0f;
                        openCameraId(target, null);
                    }
                }
            }
        } else if (key.startsWith("key_video_hdr") || key.startsWith("key_video_dolby")
                || key.startsWith("key_ai_enhancement_video")) {
            if (!key.endsWith("_switch_type") && !key.contains("guide") && !key.contains("last")) {
                boolean hdr = "on".equalsIgnoreCase(str) || Boolean.TRUE.equals(value);
                sVideoHdr = hdr;
                requestVideoPreviewRefresh();
                Log.i(TAG, "Native video HDR preference " + key + "=" + hdr + " (raw=" + str + ")");
            }
        } else if (key.startsWith("pref_video_codec_key")) {
            sVideoHevc = "H265".equalsIgnoreCase(str) || "HEVC".equalsIgnoreCase(str);
            Log.i(TAG, "Native video codec preference " + key + "=" + str + " -> hevc=" + sVideoHevc);
        }
    }

    public static void clearProWhiteBalance(int index) {
        if (sProMode && index == 4) setProWhiteBalance(0);
    }

    private static void setProWhiteBalance(int kelvin) {
        if (sProWhiteBalanceKelvin == kelvin) return;
        sProWhiteBalanceKelvin = kelvin;
        ensureBg();
        sBgHandler.removeCallbacks(sEvApplyRunnable);
        sBgHandler.post(sEvApplyRunnable);
        Log.i(TAG, "PRO white balance Kelvin=" + kelvin);
    }

    private static final java.util.concurrent.ConcurrentHashMap<CaptureRequest.Key<?>, Object> sProParameters
        = new java.util.concurrent.ConcurrentHashMap<>();

    public static Object proPreviewParameter(CaptureRequest.Key<?> key, Object value) {
        if (sProMode && CaptureRequest.CONTROL_AE_MODE.equals(key)) {
            return CaptureRequest.CONTROL_AE_MODE_ON;
        }
        return value;
    }

    public static void onProParameter(CaptureRequest.Key<?> key, Object value) {
        if (!sProMode || key == null) return;
        if (!key.equals(CaptureRequest.CONTROL_AE_MODE)
                && !key.equals(CaptureRequest.CONTROL_AF_MODE)
                && !key.equals(CaptureRequest.CONTROL_AWB_MODE)
                && !key.equals(CaptureRequest.SENSOR_SENSITIVITY)
                && !key.equals(CaptureRequest.SENSOR_EXPOSURE_TIME)
                && !key.equals(CaptureRequest.LENS_FOCUS_DISTANCE)
                && !key.equals(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)
                && !key.equals(CaptureRequest.COLOR_CORRECTION_GAINS)
                && !key.equals(CaptureRequest.COLOR_CORRECTION_MODE)
                && !key.equals(CaptureRequest.COLOR_CORRECTION_TRANSFORM)) return;
        if (value instanceof Number) {
            double number = ((Number) value).doubleValue();
            if ((key.equals(CaptureRequest.SENSOR_SENSITIVITY)
                    || key.equals(CaptureRequest.SENSOR_EXPOSURE_TIME)) && number <= 0
                    || key.equals(CaptureRequest.LENS_FOCUS_DISTANCE) && number < 0) {
                value = null;
            }
        }
        Object previous = value == null ? sProParameters.remove(key) : sProParameters.put(key, value);
        if (java.util.Objects.equals(previous, value)) return;
        ensureBg();
        sBgHandler.removeCallbacks(sEvApplyRunnable);
        sBgHandler.post(sEvApplyRunnable);
        Log.i(TAG, "PRO " + key.getName() + "=" + value);
    }

    private static boolean hasFullManualExposure() {
        return sProParameters.containsKey(CaptureRequest.SENSOR_SENSITIVITY)
            && sProParameters.containsKey(CaptureRequest.SENSOR_EXPOSURE_TIME);
    }

    private static void applyProPreviewExposure(CaptureRequest.Builder request, CameraCharacteristics characteristics) {
        if (!hasFullManualExposure() || sProMeteredIso <= 0 || sProMeteredExposure <= 0) return;
        Integer iso = (Integer) sProParameters.get(CaptureRequest.SENSOR_SENSITIVITY);
        Long shutter = (Long) sProParameters.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
        android.util.Range<Integer> range = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        android.util.Rational step = characteristics.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        if (iso == null || shutter == null || range == null || step == null || step.floatValue() <= 0) return;
        double ratio = ((double) iso * shutter) / ((double) sProMeteredIso * sProMeteredExposure);
        int previewEv = (int) Math.round(Math.log(ratio) / (Math.log(2) * step.doubleValue()));
        request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, range.clamp(previewEv));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void applyProParameters(CaptureRequest.Builder request, CameraCharacteristics characteristics, boolean still) {
        if (!sProMode) return;
        List<CaptureRequest.Key<?>> available = characteristics.getAvailableCaptureRequestKeys();
        if (available == null) return;
        for (java.util.Map.Entry<CaptureRequest.Key<?>, Object> entry : sProParameters.entrySet()) {
            CaptureRequest.Key key = entry.getKey();
            if (!available.contains(key)) continue;
            if (key.equals(CaptureRequest.CONTROL_AE_MODE)
                    || (!still && (key.equals(CaptureRequest.SENSOR_SENSITIVITY)
                                  || key.equals(CaptureRequest.SENSOR_EXPOSURE_TIME)))) continue;
            Object value = entry.getValue();
            if (key.equals(CaptureRequest.SENSOR_SENSITIVITY)) {
                android.util.Range<Integer> range = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
                if (range == null || (Integer) value <= 0) continue;
                value = range.clamp((Integer) value);
            } else if (key.equals(CaptureRequest.SENSOR_EXPOSURE_TIME)) {
                android.util.Range<Long> range = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
                if (range == null || (Long) value <= 0) continue;
                value = range.clamp((Long) value);
            } else if (key.equals(CaptureRequest.LENS_FOCUS_DISTANCE)) {
                Float limit = characteristics.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                if (limit == null || limit <= 0 || (Float) value < 0) continue;
                value = Math.min(limit, (Float) value);
            }
            request.set(key, value);
        }
        boolean manualIso = request.get(CaptureRequest.SENSOR_SENSITIVITY) != null
            && sProParameters.containsKey(CaptureRequest.SENSOR_SENSITIVITY);
        boolean manualShutter = request.get(CaptureRequest.SENSOR_EXPOSURE_TIME) != null
            && sProParameters.containsKey(CaptureRequest.SENSOR_EXPOSURE_TIME);
        if (still && (manualIso || manualShutter)) {
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            android.util.Range<Integer> iso = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
            android.util.Range<Long> exposure = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
            int meteredIso = sProMeteredIso > 0 ? sProMeteredIso : (sLastIso > 0 ? sLastIso : 100);
            long meteredTime = sProMeteredExposure > 0 ? sProMeteredExposure
                : (sLastExposureNs > 0 ? sLastExposureNs : 33333333L);
            double meteredExposure = (double) meteredIso * meteredTime;
            if (iso != null && !manualIso) {
                long shutter = request.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
                request.set(CaptureRequest.SENSOR_SENSITIVITY,
                    iso.clamp((int) Math.min(Integer.MAX_VALUE, Math.round(meteredExposure / shutter))));
            }
            if (exposure != null && !manualShutter) {
                int sensitivity = request.get(CaptureRequest.SENSOR_SENSITIVITY);
                request.set(CaptureRequest.SENSOR_EXPOSURE_TIME,
                    exposure.clamp(Math.round(meteredExposure / sensitivity)));
            }
            Long shutter = request.get(CaptureRequest.SENSOR_EXPOSURE_TIME);
            Long maxFrame = characteristics.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
            if (shutter != null && maxFrame != null && available.contains(CaptureRequest.SENSOR_FRAME_DURATION)) {
                request.set(CaptureRequest.SENSOR_FRAME_DURATION,
                    Math.min(maxFrame, Math.max(shutter, 33333333L)));
            }
        }
        if (!still) applyProPreviewExposure(request, characteristics);
        if (available.contains(CaptureRequest.LENS_FOCUS_DISTANCE)
                && sProParameters.containsKey(CaptureRequest.LENS_FOCUS_DISTANCE)) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
        }
        int kelvin = sProWhiteBalanceKelvin;
        if (kelvin > 0 && available.contains(CaptureRequest.COLOR_CORRECTION_GAINS)
                && available.contains(CaptureRequest.COLOR_CORRECTION_MODE)) {
            // Use a continuous warm/cool gain curve when the vendor Kelvin control is unavailable.
            float warmth = kelvin / 5500f;
            float red = Math.max(1f, warmth);
            float blue = Math.max(1f, 1f / warmth);
            request.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF);
            request.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX);
            request.set(CaptureRequest.COLOR_CORRECTION_GAINS,
                new android.hardware.camera2.params.RggbChannelVector(red, 1f, 1f, blue));
        }
    }

    public static java.util.Set<String> getDefaultFeatureSet(String mode) {
        if (!java.util.Objects.equals(mode, sCameraMode)) {
            sPhotoPreviewFromNight = "common".equals(mode) && "night".equals(sCameraMode);
            armPreviewTransition();
            sPhotoRatioPref = null;
            if (!isVideoMode(mode)) {
                sVideoSuperEis = false;
                sVideoSuperEisWide = false;
                if (sBgHandler != null) sBgHandler.removeCallbacks(sRefreshVideoPreview);
            }
        }
        sCameraMode = mode;
        NightCaptureProgress nightCapture = sNightCapture;
        if (nightCapture != null && !"night".equals(mode)) {
            sBgHandler.post(nightCapture);
        }
        boolean pro = "professional".equals(mode);
        if (sProMode != pro) {
            sProParameters.clear();
            sProWhiteBalanceKelvin = 0;
            sProMeteredIso = 0;
            sProMeteredExposure = 0;
            sProMode = pro;
        }
        if ("professional".equals(mode)) {
            syncProRawPref();
        } else {
            if (sProVideoMode) {
                sProVideoMode = false;
                sVideoSuperEis = false;
            }
        }
        updateProVideoOverlayVisibility("professional".equals(mode));
        if ("common".equals(mode)) {
            String lp = getOplusScopedPref("pref_live_photo_key", "off");
            sLivePhotoEnabled = "on".equalsIgnoreCase(lp) || "1".equals(lp) || "true".equalsIgnoreCase(lp);
        } else {
            MarbleLivePhoto.stop();
        }
        java.util.HashSet<String> set = new java.util.HashSet<String>();
        set.add("com.oplus.camera.feature.zoom");
        set.add("com.oplus.camera.feature.focus_exposure");
        if ("common".equals(mode)) {
            set.add("com.oplus.camera.feature.live_photo");
        }
        if (supportsPhotoRatioMode(mode)) {
            set.add("com.oplus.camera.feature.frame_ratio");
            set.add("com.oplus.camera.feature.time_shutter");
        } else if ("highPixel".equals(mode) || "macro".equals(mode)) {
            set.add("com.oplus.camera.feature.time_shutter");
        }
        if (shouldEnablePhotoFilter("pref_filter_menu")) {
            set.add("com.oplus.camera.feature.filter");
        }
        if ("commonVideo".equals(mode)) {
            set.add("com.oplus.camera.feature.video_size");
            set.add("com.oplus.configure.video.fps");
            set.add("com.oplus.configure.video.stabilization");
            set.add("com.oplus.preview.capture.hdrMode");
            set.add("com.oplus.configure.video.encoder");
            set.add("com.oplus.preview.flash.mode");
        }
        if ("professional".equals(mode)) {
            set.add("com.oplus.camera.feature.capture_params");
        }
        return set;
    }

    private static volatile android.hardware.camera2.params.MeteringRectangle[] sActiveRegions = null;
    private static volatile int sEvComp = 0;
    private static volatile CameraDevice sLockedDevice;

    public static boolean isAeAfLocked() {
        CameraDevice locked = sLockedDevice;
        return locked != null && locked == sActiveCamDevice;
    }

    public static long adjustFocusUiTimeout(android.os.Message message, long when) {
        // Message 7 dismisses the focus controls. The stock pinch path queues it at 1.5 s.
        if (message.what != 7 || message.getCallback() != null || message.obj != null) return when;
        long delay = when - SystemClock.uptimeMillis();
        return delay >= 1000L && delay <= 1500L ? when + 6500L : when;
    }

    public static void onAeAfLockChanged(final boolean locked) {
        ensureBg();
        sBgHandler.post(() -> {
            CameraDevice dev = sActiveCamDevice;
            CameraCaptureSession session = sCaptureSession;
            if (session == null && sOcsDevice != null) {
                session = (CameraCaptureSession) getField(sOcsDevice, "mSession");
            }
            Surface preview = sPreviewSurface;
            if (preview == null || !preview.isValid()) preview = getLiveSurface();
            if (locked && (sSwitching || sCapturing || sVideoBusy)) return;
            if (locked ? (dev != null && sLockedDevice == dev) : sLockedDevice == null) return;
            if (dev == null || session == null || preview == null || !preview.isValid()) {
                if (!locked) sLockedDevice = null;
                return;
            }
            sBgHandler.removeCallbacks(sResetAfRunnable);
            sLockedDevice = locked ? dev : null;
            try {
                CameraCharacteristics characteristics = getCameraManager().getCameraCharacteristics(dev.getId());
                int[] afModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                boolean canAf = afModes != null && Arrays.stream(afModes)
                    .anyMatch(mode -> mode == CaptureRequest.CONTROL_AF_MODE_AUTO);
                boolean canAeLock = Boolean.TRUE.equals(
                    characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE));
                Surface record = sRecording ? sRecordSurface : null;
                CaptureRequest.Builder request = dev.createCaptureRequest(
                    record != null ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
                request.addTarget(preview);
                if (record != null) request.addTarget(record);
                request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                request.set(CaptureRequest.CONTROL_AF_MODE, canAf
                    ? CaptureRequest.CONTROL_AF_MODE_AUTO : CaptureRequest.CONTROL_AF_MODE_OFF);
                applyZoom(request);
                if (canAf) {
                    request.set(CaptureRequest.CONTROL_AF_TRIGGER, locked
                        ? CaptureRequest.CONTROL_AF_TRIGGER_START : CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                    session.capture(request.build(), null, sBgHandler);
                }
                request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                if (!locked) {
                    request.set(CaptureRequest.CONTROL_AF_MODE, canAf
                        ? (record != null ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                          : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        : CaptureRequest.CONTROL_AF_MODE_OFF);
                }
                session.setRepeatingRequest(request.build(), new CameraCaptureSession.CaptureCallback() {
                    private boolean reported;
                    @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                                             TotalCaptureResult result) {
                        if (reported) return;
                        Integer af = result.get(TotalCaptureResult.CONTROL_AF_STATE);
                        Integer ae = result.get(TotalCaptureResult.CONTROL_AE_STATE);
                        boolean afLocked = af != null && (af == TotalCaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                            || af == TotalCaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED);
                        boolean aeLocked = ae != null && ae == TotalCaptureResult.CONTROL_AE_STATE_LOCKED;
                        if ((!canAf || afLocked == locked) && (!canAeLock || aeLocked == locked)) {
                            reported = true;
                            Log.i(TAG, "AE/AF lock result locked=" + locked + " ae=" + ae + " af=" + af);
                        }
                    }
                }, sBgHandler);
            } catch (Exception e) {
                sLockedDevice = null;
                Log.w(TAG, "AE/AF lock request failed", e);
            }
        });
    }


    private static volatile boolean sTorchEnabled;
    private static volatile int sPhotoFlashAeMode = CaptureRequest.CONTROL_AE_MODE_ON;

    public static void onTorchSettingChanged(String key, Object value) {
        onVideoPreference(key, value);
        boolean torchMenu = "pref_camera_torch_mode_key".equals(key)
            || "pref_camera_videoflashmode_key".equals(key);
        if (!torchMenu && !"pref_camera_flashmode_key".equals(key)) return;
        Log.i(TAG, "Native flash preference " + key + "=" + value);
        if (torchMenu != isVideoMode(sCameraMode)) return;
        if (!torchMenu) updatePhotoFlashMode(value);

        boolean enabled = isTorchSelection(value, torchMenu);
        if (sTorchEnabled == enabled) return;
        sTorchEnabled = enabled;
        ensureBg();
        sBgHandler.post(sEvApplyRunnable);
        Log.i(TAG, "Native torch selected: " + enabled + " (value=" + value + ")");
    }

    private static void updatePhotoFlashMode(Object value) {
        if ("on".equals(value)) {
            sPhotoFlashAeMode = CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH;
        } else if ("auto".equals(value)) {
            sPhotoFlashAeMode = CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH;
        } else {
            sPhotoFlashAeMode = CaptureRequest.CONTROL_AE_MODE_ON;
        }
    }

    private static boolean isTorchSelection(Object value, boolean torchMenu) {
        return "torch".equals(value) || (torchMenu && "on".equals(value));
    }

    private static void syncFlashForPreview(String cameraId, String mode) {
        boolean video = isVideoMode(mode);
        if ("1".equals(cameraId) || (!video && !"common".equals(mode))) {
            sTorchEnabled = false;
            return;
        }
        String key = video ? "pref_camera_videoflashmode_key" : "pref_camera_flashmode_key";
        String selected = getOplusScopedPref(key, "off");
        if (!video) updatePhotoFlashMode(selected);
        sTorchEnabled = isTorchSelection(selected, video);
        Log.i(TAG, "Preview flash " + key + "=" + selected + " torch=" + sTorchEnabled);
    }

    private static final Runnable sEvApplyRunnable = new Runnable() {
        @Override public void run() {
            if (sSwitching || sCapturing || sVideoBusy) return;
            CameraDevice dev = sActiveCamDevice;
            if (dev == null && sOcsDevice != null) dev = (CameraDevice) getField(sOcsDevice, "mCameraDevice");
            CameraCaptureSession sess = sCaptureSession;
            if (sess == null && sOcsDevice != null) sess = (CameraCaptureSession) getField(sOcsDevice, "mSession");
            Surface prev = sPreviewSurface;
            if (prev == null || !prev.isValid()) prev = getLiveSurface();
            if (dev == null || sess == null || prev == null || !prev.isValid()) return;
            try {
                int tmpl = (sRecording && sRecordSurface != null) ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW;
                CaptureRequest.Builder rb = dev.createCaptureRequest(tmpl);
                rb.addTarget(prev);
                if (sRecording && sRecordSurface != null) rb.addTarget(sRecordSurface);
                rb.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                rb.set(CaptureRequest.CONTROL_AF_MODE, sRecording ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                rb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                rb.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                android.hardware.camera2.params.MeteringRectangle[] regs = sActiveRegions;
                if (regs != null && (sLockedDevice == null || sLockedDevice != dev)) {
                    sBgHandler.removeCallbacks(sResetAfRunnable);
                    sBgHandler.postDelayed(sResetAfRunnable, 6000L);
                }
                applyZoom(rb);
                sess.setRepeatingRequest(rb.build(), sProMode ? sProMetering : null, sBgHandler);
                Log.i(TAG, "onExposureChanged applied ev=" + sEvComp + " camId=" + sCurrentCamId);
            } catch (Throwable t) {
                Log.w(TAG, "onExposureChanged apply failed", t);
            }
        }
    };

    public static void onExposureSlider(float progress) {
        try {
            float p = Math.max(0f, Math.min(1f, progress));
            int minEv = -12;
            int maxEv = 12;
            CameraManager cm = getCameraManager();
            if (cm != null) {
                String cid = sCurrentCamId != null ? sCurrentCamId : "0";
                CameraCharacteristics cc = cm.getCameraCharacteristics(cid);
                android.util.Range<Integer> r = cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                if (r != null) {
                    minEv = r.getLower();
                    maxEv = r.getUpper();
                }
            }
            int ev = Math.round(minEv + (maxEv - minEv) * p);
            if (ev != sEvComp) {
                onExposureChanged(ev);
            }
        } catch (Throwable t) {
            Log.w(TAG, "onExposureSlider failed", t);
        }
    }

    public static void onExposureChanged(int ev) {
        sEvComp = ev;
        ensureBg();
        sBgHandler.removeCallbacks(sEvApplyRunnable);
        sBgHandler.post(sEvApplyRunnable);
    }

    private static final Runnable sResetAfRunnable = new Runnable() {
        @Override public void run() {
            if (sLockedDevice != null && sLockedDevice == sActiveCamDevice) return;
            sActiveRegions = null;
            if (sSwitching || sCapturing || sVideoBusy) return;
            CameraDevice dev = sActiveCamDevice;
            if (dev == null && sOcsDevice != null) dev = (CameraDevice) getField(sOcsDevice, "mCameraDevice");
            CameraCaptureSession sess = sCaptureSession;
            if (sess == null && sOcsDevice != null) sess = (CameraCaptureSession) getField(sOcsDevice, "mSession");
            Surface prev = sPreviewSurface;
            if (prev == null || !prev.isValid()) prev = getLiveSurface();
            if (dev != null && sess != null && prev != null && prev.isValid()) {
                try {
                    if (sRecording && sRecordSurface != null) {
                        CaptureRequest.Builder rb = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        rb.addTarget(prev);
                        rb.addTarget(sRecordSurface);
                        rb.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                        rb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                        rb.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                        if (sTorchEnabled) rb.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
                        applyZoom(rb);
                        sess.setRepeatingRequest(rb.build(), null, sBgHandler);
                    } else {
                        startRepeatingPreview(dev, sess, prev);
                    }
                } catch (Throwable ignored) {}
            }
        }
    };

    public static void onPreviewTap(Object mode, android.graphics.Rect previewRect, android.view.MotionEvent ev) {
        if (ev == null) return;
        try {
            android.graphics.Rect rect = previewRect;
            if (rect == null && mode != null) {
                try {
                    Method v9 = mode.getClass().getMethod("V9");
                    Object ui = v9.invoke(mode);
                    if (ui != null) {
                        Method ma = ui.getClass().getMethod("Ma");
                        Object view = ma.invoke(ui);
                        if (view instanceof android.view.View) {
                            rect = new android.graphics.Rect();
                            ((android.view.View) view).getHitRect(rect);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            int rx = Math.round(ev.getRawX());
            int ry = Math.round(ev.getRawY());
            if (rect != null && rect.width() > 0 && rect.height() > 0) {
                if (!rect.contains(rx, ry)) return;
                if (sFocusPresenter != null) {
                    // fp.I1 expects raw screen coordinates and forwards preview-local coords to ug/z1 -> onTapFocus
                    triggerNativeFocusUI(rx, ry, rect.width(), rect.height());
                } else {
                    onTapFocus(rx - rect.left, ry - rect.top, rect.width(), rect.height());
                }
            } else {
                onTapFocus(rx, ry, 1080, 1440);
            }
            if (!isVideoMode(sCameraMode)
                    && "on".equalsIgnoreCase(getOplusScopedPref("pref_camera_tap_shutter_key", "off"))) {
                sMainHandler.post(() -> onShutterClick(mode));
            }
        } catch (Throwable t) {
            Log.w(TAG, "onPreviewTap failed", t);
        }
    }

    public static void onTapFocus(final int x, final int y, final int viewW, final int viewH) {
        if (viewW <= 0 || viewH <= 0) return;
        if (sSwitching || sCapturing || sVideoBusy) return;
        ensureBg();
        sBgHandler.removeCallbacks(sResetAfRunnable);
        sBgHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    CameraDevice dev = sActiveCamDevice;
                    if (dev == null && sOcsDevice != null) {
                        dev = (CameraDevice) getField(sOcsDevice, "mCameraDevice");
                        sActiveCamDevice = dev;
                    }
                    CameraCaptureSession sess = sCaptureSession;
                    if (sess == null && sOcsDevice != null) {
                        sess = (CameraCaptureSession) getField(sOcsDevice, "mSession");
                    }
                    Surface prev = sPreviewSurface;
                    if (prev == null || !prev.isValid()) prev = getLiveSurface();
                    CameraManager cm = getCameraManager();
                    if (dev == null || sess == null || prev == null || !prev.isValid() || cm == null) return;

                    if (sLockedDevice == dev) return;
                    String cid = sCurrentCamId != null ? sCurrentCamId : "0";
                    CameraCharacteristics cc = cm.getCameraCharacteristics(cid);
                    android.graphics.Rect active = cc.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                    if (active == null || active.width() <= 0 || active.height() <= 0) return;

                    float nx = Math.max(0f, Math.min(1f, (float) x / (float) viewW));
                    float ny = Math.max(0f, Math.min(1f, (float) y / (float) viewH));
                    int orient = getSensorOrientation(cid);
                    boolean isFront = "1".equals(cid);
                    if (isFront) nx = 1f - nx;

                    float sx, sy;
                    if (orient == 90) {
                        sx = ny;
                        sy = 1f - nx;
                    } else if (orient == 270) {
                        sx = 1f - ny;
                        sy = nx;
                    } else if (orient == 180) {
                        sx = 1f - nx;
                        sy = 1f - ny;
                    } else {
                        sx = nx;
                        sy = ny;
                    }

                    // Account for digital zoom ratio on active array
                    float z = Math.max(1f, sZoomRatio);
                    float visW = active.width() / z;
                    float visH = active.height() / z;
                    float leftOff = (active.width() - visW) * 0.5f;
                    float topOff = (active.height() - visH) * 0.5f;
                    int cx = Math.round(leftOff + sx * visW);
                    int cy = Math.round(topOff + sy * visH);
                    int halfW = Math.max(80, Math.round(visW * 0.08f));
                    int halfH = Math.max(80, Math.round(visH * 0.08f));

                    int l = Math.max(0, cx - halfW);
                    int t = Math.max(0, cy - halfH);
                    int r = Math.min(active.width(), cx + halfW);
                    int b = Math.min(active.height(), cy + halfH);
                    if (r <= l || b <= t) return;

                    android.hardware.camera2.params.MeteringRectangle[] regions =
                        new android.hardware.camera2.params.MeteringRectangle[] {
                            new android.hardware.camera2.params.MeteringRectangle(l, t, r - l, b - t, 1000)
                        };
                    sActiveRegions = regions;

                    Integer maxAf = cc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                    Integer maxAe = cc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                    boolean canAf = maxAf != null && maxAf > 0;
                    boolean canAe = maxAe != null && maxAe > 0;

                    int tmpl = (sRecording && sRecordSurface != null) ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW;
                    // 0) Cancel any previous AF lock so Qualcomm CamX re-hunts cleanly
                    if (canAf) {
                        CaptureRequest.Builder cancel = dev.createCaptureRequest(tmpl);
                        cancel.addTarget(prev);
                        if (sRecording && sRecordSurface != null) cancel.addTarget(sRecordSurface);
                        cancel.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        cancel.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                        cancel.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                        applyZoom(cancel);
                        sess.capture(cancel.build(), null, sBgHandler);
                    }

                    int fallbackAf = (sRecording && sRecordSurface != null)
                        ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                        : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
                    // 1) Update repeating request with new AF/AE metering regions
                    CaptureRequest.Builder rep = dev.createCaptureRequest(tmpl);
                    rep.addTarget(prev);
                    if (sRecording && sRecordSurface != null) rep.addTarget(sRecordSurface);
                    rep.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                    rep.set(CaptureRequest.CONTROL_AF_MODE, canAf ? CaptureRequest.CONTROL_AF_MODE_AUTO : fallbackAf);
                    rep.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                    rep.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                    rep.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    if (canAf) rep.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
                    if (canAe) rep.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
                    applyZoom(rep);
                    sess.setRepeatingRequest(rep.build(), null, sBgHandler);

                    // 2) Fire one-shot AF + AE trigger
                    CaptureRequest.Builder trig = dev.createCaptureRequest(tmpl);
                    trig.addTarget(prev);
                    if (sRecording && sRecordSurface != null) trig.addTarget(sRecordSurface);
                    trig.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                    trig.set(CaptureRequest.CONTROL_AF_MODE, canAf ? CaptureRequest.CONTROL_AF_MODE_AUTO : fallbackAf);
                    trig.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                    trig.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                    if (canAf) {
                        trig.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
                        trig.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                    }
                    if (canAe) {
                        trig.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
                        trig.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
                    }
                    applyZoom(trig);
                    sess.capture(trig.build(), null, sBgHandler);

                    Log.i(TAG, "onTapFocus camId=" + cid + " canAf=" + canAf + " canAe=" + canAe + " tap=(" + x + "," + y + ")/(" + viewW + "x" + viewH + ") rect=[" + l + "," + t + "," + r + "," + b + "]");
                    sBgHandler.postDelayed(sResetAfRunnable, 4000L);
                } catch (Throwable t) {
                    Log.w(TAG, "onTapFocus failed", t);
                }
            }
        });
    }

    public static boolean isForcedConfigTrue(String key) {
        if (key == null) return false;
        return "com.oplus.camera.support.custom.hasselblad.watermark".equals(key)
            || "com.oplus.use.hasselblad.style.support".equals(key)
            || "com.oplus.professional.use.hasselblad.style.support".equals(key)
            || "com.oplus.camera.support.custom.color.watermark".equals(key)
            || "com.oplus.hasselblad.watermark.edit.enable".equals(key)
            || "com.oplus.global.ev.support".equals(key)
            || "com.oplus.camera.support.cross.window.blur".equals(key)
            || "com.oplus.feature.macro.mode.support".equals(key)
            || "com.oplus.feature.high.pixel.support".equals(key)
            || "com.oplus.feature.video.720p.60fps.support".equals(key)
            || "com.oplus.feature.video.4g.720p.60fps.support".equals(key)
            || "com.oplus.feature.video.1080p.60fps.support".equals(key)
            || "com.oplus.feature.video.4g.1080p.60fps.support".equals(key)
            || "com.oplus.feature.video.4k.support".equals(key)
            || "com.oplus.feature.video.4k.60fps.support".equals(key)
            || "com.oplus.feature.video.front.1080p.60fps.support".equals(key)
            || "com.oplus.feature.video.super.eis.support".equals(key)
            || "com.oplus.feature.video.super.eis.wide.support".equals(key)
            || "com.oplus.feature.video.super.eis.wide.60fps.support".equals(key)
            || "com.oplus.feature.video.eis.support".equals(key)
            || "com.oplus.feature.front.eis.support".equals(key)
            || "com.oplus.interval.shooting".equals(key)
            || "com.oplus.4g.interval.shooting".equals(key)
            || "com.oplus.feature.professional.raw.support".equals(key)
            || "com.oplus.camera.livephoto.support".equals(key)
            || ("com.oplus.feature.video.3hdr.support".equals(key) && supportsMainVideoHdr());
    }

    public static boolean isLivePhotoActive() {
        return sLivePhotoEnabled && "common".equals(sCameraMode) && !sRecording && !sSwitching;
    }

    public static int overrideSupportFunction(String mode, String key) {
        if ("common".equals(mode)) {
            if ("pref_camera_flashmode_key".equals(key)) return isRearCamera() ? 1 : 0;
            if ("pref_camera_global_ev_key".equals(key)) return 1;
        } else if ("commonVideo".equals(mode)) {
            if ("func_hdr".equals(key)) return "0".equals(sCurrentCamId) && supportsMainVideoHdr() ? 1 : 0;
            if ("pref_camera_videoflashmode_key".equals(key)
                    || "pref_camera_torch_mode_key".equals(key)) {
                return isRearCamera() ? 1 : 0;
            }
        }
        return -1;
    }

    public static boolean isRearCamera() {
        return !"1".equals(sCurrentCamId);
    }

    private static SurfaceTexture sLivePreviewTexture;
    private static Surface sLivePreviewSurface;

    public static synchronized void publishPreviewTexture(SurfaceTexture texture) {
        if (texture == sLivePreviewTexture) return;
        sLivePreviewTexture = texture;
        sLivePreviewSurface = null;
        Log.i(TAG, "Preview texture published: " + texture);
        Handler handler = sBgHandler;
        if (handler == null || !("portrait".equals(sCameraMode) || isVideoMode(sCameraMode))) return;
        handler.post(() -> {
            Object device = sOcsDevice;
            Surface previous = sPreviewSurface;
            if (device == null || previous == null || sRecording || sVideoBusy
                    || !("portrait".equals(sCameraMode) || isVideoMode(sCameraMode))) return;
            Surface current;
            synchronized (MarbleCaptureHelper.class) {
                if (texture != sLivePreviewTexture) return;
                current = getLiveSurface();
            }
            if (current != null && current != previous) {
                Log.i(TAG, "Rebinding " + sCameraMode + " preview to " + texture);
                onDeviceReady(device, current);
            }
        });
    }

    public static synchronized Surface getLiveSurface() {
        SurfaceTexture texture = sLivePreviewTexture;
        if (texture == null || texture.isReleased()) return null;
        if (sLivePreviewSurface == null || !sLivePreviewSurface.isValid()) {
            texture.setDefaultBufferSize(1440, 1080);
            sLivePreviewSurface = new Surface(texture);
        }
        return sLivePreviewSurface;
    }

    private static void showNativeRecTimer() {
        sRecStartElapsed = SystemClock.elapsedRealtime();
        sVideoPausedAt = 0;
        sMainHandler.post(new Runnable() {
            @Override public void run() {
                Object ui = sNativeCameraUI;
                if (!sRecording || ui == null) return;
                try {
                    Method v4 = ui.getClass().getMethod("V4", int.class, boolean.class);
                    v4.invoke(ui, 0, false);
                } catch (Throwable t) {
                    Log.w(TAG, "native V4(0,false) failed", t);
                }
                setNativeVideoControls(sVideoControlsEnabled);
                updateNativeRecTimer(0L);
                sMainHandler.removeCallbacks(sNativeTimerTick);
                sMainHandler.postDelayed(sNativeTimerTick, 500L);
            }
        });
    }

    private static void updateNativeRecTimer(long elapsedMs) {
        Object ui = sNativeCameraUI;
        if (ui == null) return;
        try {
            Method w2 = ui.getClass().getMethod("w2", long.class, long.class, boolean.class, boolean.class);
            w2.invoke(ui, elapsedMs, 0L, false, false);
            return;
        } catch (Throwable ignored) {}
        try {
            Object timeUi = getField(ui, "w0");
            if (timeUi != null) {
                Method k = timeUi.getClass().getMethod("k", long.class, long.class, boolean.class, boolean.class);
                k.invoke(timeUi, elapsedMs, 0L, false, false);
            }
        } catch (Throwable t) {
            Log.w(TAG, "native VideoRecordingTimeUI update failed", t);
        }
    }

    private static void hideNativeRecTimer() {
        sMainHandler.post(new Runnable() {
            @Override public void run() {
                sMainHandler.removeCallbacks(sNativeTimerTick);
                setNativeVideoControls(false);
                Object ui = sNativeCameraUI;
                if (ui == null) return;
                try {
                    Method i0 = ui.getClass().getMethod("I0", boolean.class);
                    i0.invoke(ui, true);
                } catch (Throwable ignored) {
                    try {
                        ui.getClass().getMethod("yc").invoke(ui);
                    } catch (Throwable fallbackError) {
                        Log.w(TAG, "Native recording UI cleanup failed", fallbackError);
                    }
                }
                try {
                    Object timeUi = getField(ui, "w0");
                    if (timeUi != null) {
                        Method c = timeUi.getClass().getMethod("c", boolean.class, boolean.class);
                        c.invoke(timeUi, true, false);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "native VideoRecordingTimeUI hide failed", t);
                }
            }
        });
    }

    private static android.view.View nativeVideoButton(int id) {
        Object controller = getField(sNativeCameraUI, "f");
        Object activity = getField(controller, "Q");
        return activity instanceof android.app.Activity
            ? ((android.app.Activity) activity).findViewById(id) : null;
    }

    private static void setNativeVideoControls(boolean visible) {
        if (!visible) {
            sHiddenVideoViews.forEach(android.view.View::setVisibility);
            sHiddenVideoViews.clear();
        }

        Object controller = getField(sNativeCameraUI, "f");
        Object parent = getField(controller, "o0");
        if (!(parent instanceof android.view.ViewGroup)) {
            Log.w(TAG, "Native video buttons unavailable: controller=" + controller + " parent=" + parent);
            return;
        }
        android.view.ViewGroup container = (android.view.ViewGroup) parent;
        for (int id : new int[] {VIDEO_SNAPSHOT_BUTTON, VIDEO_PAUSE_BUTTON}) {
            android.view.View button = container.findViewById(id);
            if (button == null && visible) {
                int layout = id == VIDEO_SNAPSHOT_BUTTON ? 0x7f0c02bf : 0x7f0c02c0;
                try {
                    android.view.LayoutInflater.from(container.getContext()).inflate(layout, container);
                } catch (RuntimeException error) {
                    Log.w(TAG, "Unable to inflate native video button " + id, error);
                    continue;
                }
                button = container.findViewById(id);
            }
            if (button == null) continue;
            button.animate().cancel();
            button.setVisibility(visible ? View.VISIBLE : View.INVISIBLE);
            if (!visible) {
                button.setTranslationX(0f);
                button.setTranslationY(0f);
                button.setScaleX(1f);
                button.setScaleY(1f);
                continue;
            }
            button.setAlpha(1f);
            button.setScaleX(1f);
            button.setScaleY(1f);
            try {
                button.getClass().getMethod("setDrawableScale", float.class).invoke(button, 1f);
                button.getClass().getMethod("setDrawableAlpha", float.class).invoke(button, 1f);
            } catch (ReflectiveOperationException error) {
                Log.w(TAG, "Unable to reset native recording button drawable", error);
            }
            setField(controller, id == VIDEO_SNAPSHOT_BUTTON ? "w0" : "x0", button);
            button.setEnabled(true);
            button.setOnClickListener(view -> onNativeVideoControl(view.getId()));
            Object orientation = getField(getField(getField(controller, "b"), "a"), "k");
            if (orientation instanceof Integer) {
                try {
                    button.getClass().getMethod("g", int.class, boolean.class)
                        .invoke(button, (Integer) orientation, false);
                } catch (ReflectiveOperationException error) {
                    Log.w(TAG, "Unable to orient native video button", error);
                }
            }
            if (id == VIDEO_PAUSE_BUTTON) {
                updateNativePauseButton(button, false);
            }
            android.view.View idleControl = nativeVideoButton(
                id == VIDEO_PAUSE_BUTTON ? CAMERA_SWITCH_BUTTON : GALLERY_THUMBNAIL);
            hideIdleVideoControl(idleControl);
        }
        if (visible) container.post(MarbleCaptureHelper::alignNativeVideoButtons);
    }

    private static void alignNativeVideoButtons() {
        if (!sRecording || !sVideoControlsEnabled) return;
        View capture = nativeVideoButton(VIDEO_SNAPSHOT_BUTTON);
        View pause = nativeVideoButton(VIDEO_PAUSE_BUTTON);
        View shutter = nativeVideoButton(VIDEO_MAIN_SHUTTER);
        View gallery = nativeVideoButton(GALLERY_THUMBNAIL);
        if (capture == null || pause == null || shutter == null || gallery == null) return;
        if (capture.getWidth() == 0 || capture.getHeight() == 0
                || pause.getWidth() == 0 || pause.getHeight() == 0
                || shutter.getWidth() == 0 || gallery.getWidth() == 0) {
            capture.post(MarbleCaptureHelper::alignNativeVideoButtons);
            return;
        }
        float scale = Math.min(1f, Math.min((float) pause.getWidth() / capture.getWidth(),
            (float) pause.getHeight() / capture.getHeight()));
        capture.setScaleX(scale);
        capture.setScaleY(scale);

        int[] shutterPos = new int[2];
        shutter.getLocationInWindow(shutterPos);
        float shutterCenterX = shutterPos[0] + shutter.getWidth() / 2f;
        float shutterCenterY = shutterPos[1] + shutter.getHeight() / 2f;

        int[] galleryPos = new int[2];
        gallery.getLocationInWindow(galleryPos);
        float leftCenterX = galleryPos[0] + gallery.getWidth() / 2f;

        View cameraSwitch = nativeVideoButton(CAMERA_SWITCH_BUTTON);
        float rightCenterX;
        if (cameraSwitch != null && cameraSwitch.getWidth() > 0 && cameraSwitch.getHeight() > 0) {
            int[] switchPos = new int[2];
            cameraSwitch.getLocationInWindow(switchPos);
            rightCenterX = switchPos[0] + cameraSwitch.getWidth() / 2f;
        } else {
            // PRO mode has no camera switch button; mirror the left thumbnail slot across shutter.
            rightCenterX = 2f * shutterCenterX - leftCenterX;
        }

        alignRecordingButtonToCenter(capture, leftCenterX, shutterCenterY);
        alignRecordingButtonToCenter(pause, rightCenterX, shutterCenterY);
    }

    private static void alignRecordingButtonToCenter(View button, float targetCenterX, float targetCenterY) {
        int[] position = new int[2];
        button.getLocationInWindow(position);
        button.setTranslationX(button.getTranslationX() + targetCenterX
            - (position[0] + button.getWidth() * button.getScaleX() / 2f));
        button.setTranslationY(button.getTranslationY() + targetCenterY
            - (position[1] + button.getHeight() * button.getScaleY() / 2f));
    }

    private static void hideIdleVideoControl(View control) {
        if (control == null || control.getVisibility() != View.VISIBLE) return;
        sHiddenVideoViews.putIfAbsent(control, control.getVisibility());
        control.setVisibility(View.INVISIBLE);
    }

    private static void updateNativePauseButton(android.view.View button, boolean paused) {
        if (button == null) return;
        button.setContentDescription(button.getContext().getText(
            paused ? VIDEO_RESUME_LABEL : VIDEO_PAUSE_LABEL));
        try {
            button.getClass().getMethod("setResIdWithAnimation", int.class)
                .invoke(button, paused ? VIDEO_RESUME_ICON : VIDEO_PAUSE_ICON);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Unable to update native pause icon", error);
        }
    }

    private static boolean onNativeVideoControl(int id) {
        if (id != VIDEO_PAUSE_BUTTON && id != VIDEO_SNAPSHOT_BUTTON) return false;
        if (!sRecording || !sVideoControlsEnabled) return false;
        sBgHandler.post(() -> {
            if (!sRecording || sVideoBusy) return;
            try {
                if (id == VIDEO_SNAPSHOT_BUTTON) {
                    sMainHandler.post(MarbleCaptureHelper::saveVideoPreviewFrame);
                } else if (sMediaRecorder != null) {
                    long pausedAt = sVideoPausedAt;
                    if (pausedAt == 0) {
                        sMediaRecorder.pause();
                        sVideoPausedAt = SystemClock.elapsedRealtime();
                    } else {
                        sMediaRecorder.resume();
                        sRecStartElapsed += SystemClock.elapsedRealtime() - pausedAt;
                        sVideoPausedAt = 0;
                    }
                    boolean paused = sVideoPausedAt != 0;
                    sMainHandler.post(() -> updateNativePauseButton(
                        nativeVideoButton(VIDEO_PAUSE_BUTTON), paused));
                    Log.i(TAG, "Video paused=" + paused);
                }
            } catch (Exception error) {
                Log.w(TAG, "Native video control failed", error);
            }
        });
        return true;
    }

    private static void saveVideoPreviewFrame() {
        if (!sRecording || sVideoBusy || sPendingPhotos.get() >= 3) return;
        Object preview = getField(sNativeCameraUI, "g");
        Object root = getField(preview, "l1");
        if (!(root instanceof android.view.SurfaceView)) {
            showToast("Video preview is unavailable");
            return;
        }
        android.view.SurfaceView view = (android.view.SurfaceView) root;
        Surface surface = view.getHolder().getSurface();
        android.graphics.Rect bounds = view.getHolder().getSurfaceFrame();
        if (surface == null || !surface.isValid() || bounds.isEmpty()) {
            showToast("Video preview is unavailable");
            return;
        }

        String cameraId = sCurrentCamId;
        Size recording = sActiveVideoSize;
        if (recording == null) return;
        boolean portrait = bounds.height() > bounds.width();
        double landscapeRatio = (double) recording.getWidth() / recording.getHeight();
        double ratio = portrait ? 1 / landscapeRatio : landscapeRatio;
        int width = Math.min(bounds.width(), (int) Math.round(bounds.height() * ratio));
        int height = Math.min(bounds.height(), (int) Math.round(bounds.width() / ratio));
        android.graphics.Rect crop = new android.graphics.Rect(
            bounds.centerX() - width / 2, bounds.centerY() - height / 2,
            bounds.centerX() - width / 2 + width, bounds.centerY() - height / 2 + height);
        Bitmap frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        PhotoMetadata metadata = new PhotoMetadata(new Date(), cameraId, sZoomRatio, 0, 0, 0, false, false);
        sPendingPhotos.incrementAndGet();
        try {
            // Copy the rendered GL preview so framing and orientation match the viewfinder.
            android.view.PixelCopy.request(view, crop, frame, result -> {
                if (result != android.view.PixelCopy.SUCCESS) {
                    frame.recycle();
                    sPendingPhotos.decrementAndGet();
                    Log.w(TAG, "Video snapshot preview copy failed: " + result);
                    showToast("Could not save video snapshot");
                    return;
                }
                sPhotoWriter.execute(() -> {
                    try {
                        java.io.ByteArrayOutputStream jpeg = new java.io.ByteArrayOutputStream();
                        if (frame.compress(Bitmap.CompressFormat.JPEG, 95, jpeg)) {
                            savePhoto(jpeg.toByteArray(), metadata, false, null, 0);
                            Log.i(TAG, "Video snapshot saved from " + width + "x" + height + " preview");
                        }
                    } finally {
                        frame.recycle();
                        sPendingPhotos.decrementAndGet();
                    }
                });
            }, sBgHandler);
        } catch (IllegalArgumentException error) {
            frame.recycle();
            sPendingPhotos.decrementAndGet();
            Log.w(TAG, "Video snapshot surface closed", error);
        }
    }

    private static void clearOcsSurfaces(Object ocsDevice, Surface keepSurface) {
        if (ocsDevice == null) return;
        try {
            Object ps = getField(ocsDevice, "mPreviewSurfaces");
            if (ps instanceof java.util.Collection) {
                ((java.util.Collection<?>) ps).clear();
            }
            Object pics = getField(ocsDevice, "mPictureSurfaces");
            if (pics instanceof java.util.Collection) {
                ((java.util.Collection<?>) pics).clear();
            }
            setField(ocsDevice, "mConfiguredCallbackSent", Boolean.FALSE);
            setField(ocsDevice, "mPreviewing", Boolean.FALSE);
            Object ss = getField(ocsDevice, "mSessionSurfaces");
            if (ss instanceof java.util.Collection) {
                java.util.Collection<?> col = (java.util.Collection<?>) ss;
                boolean needReset = false;
                if (keepSurface == null) {
                    needReset = true;
                } else if (col.size() != 1 || !col.contains(keepSurface)) {
                    needReset = true;
                }
                if (needReset) {
                    CameraCaptureSession oldSess = (CameraCaptureSession) getField(ocsDevice, "mSession");
                    if (oldSess != null) {
                        try { oldSess.close(); } catch (Throwable ignored) {}
                        setField(ocsDevice, "mSession", null);
                    }
                    col.clear();
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "clearOcsSurfaces error", t);
        }
    }

    private static void armPreviewTransition() {
        sResumeModePreviewUntil = SystemClock.elapsedRealtime() + 5000L;
    }

    private static boolean isVideoMode(String mode) {
        if (mode == null) return false;
        if ("professional".equals(mode) && sProVideoMode) return true;
        String lower = mode.toLowerCase(Locale.US);
        return lower.contains("video") || "movie".equals(lower) || "film".equals(lower);
    }

    private static void postOcsStateCallback(final Object ocsDevice, final String methodName) {
        if (ocsDevice == null) return;
        final Object stateCb = getField(ocsDevice, "mStateCallback");
        if (stateCb == null) return;
        Object hObj = getField(ocsDevice, "mHandler");
        Handler h = (hObj instanceof Handler) ? (Handler) hObj : sMainHandler;
        h.post(() -> {
            try {
                Method callback = stateCb.getClass().getMethod(methodName);
                callback.setAccessible(true);
                callback.invoke(stateCb);
            } catch (Throwable t) {
                Log.w(TAG, "postOcsStateCallback " + methodName + " failed", t);
            }
        });
    }

    private static boolean supportsPhotoRatioMode(String mode) {
        return "common".equals(mode) || "portrait".equals(mode)
            || "night".equals(mode) || "professional".equals(mode);
    }

    private static String readActivePhotoRatio(String mode) {
        String resolvedMode = (mode != null && !mode.isEmpty()) ? mode : "common";
        try {
            Object key = Class.forName("ie.d").getField("b").get(null);
            Object val = Class.forName("qa.q0")
                .getMethod("b", Class.forName("com.oplus.camera.data.DataKey"), String.class, String.class)
                .invoke(null, key, resolvedMode, "invalid");
            if (val instanceof String && !"invalid".equals(val) && !((String) val).isEmpty()) {
                return (String) val;
            }
        } catch (Throwable ignored) {}
        String cached = sPhotoRatioPref;
        return (cached != null && !cached.isEmpty()) ? cached : "standard";
    }

    private static double ratioStringToAspect(String ratio) {
        if ("square".equals(ratio)) return 1.0;
        if ("16_9".equals(ratio)) return 16.0 / 9.0;
        if ("3_2".equals(ratio)) return 1.5;
        if ("full".equals(ratio) || "second_full".equals(ratio)) {
            try {
                Application app = getApp();
                if (app != null) {
                    android.view.WindowManager windows = app.getSystemService(android.view.WindowManager.class);
                    if (windows != null) {
                        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
                        windows.getDefaultDisplay().getRealMetrics(metrics);
                        int shortSide = Math.min(metrics.widthPixels, metrics.heightPixels);
                        if (shortSide > 0) {
                            return (double) Math.max(metrics.widthPixels, metrics.heightPixels) / shortSide;
                        }
                    }
                }
            } catch (Throwable ignored) {}
            return 2400.0 / 1080.0;
        }
        return 0.0;
    }

    private static boolean isBetterPreviewCandidate(Size candidate, Size current) {
        if (current == null) return true;
        int cShort = Math.min(candidate.getWidth(), candidate.getHeight());
        int bShort = Math.min(current.getWidth(), current.getHeight());
        int cDiff = Math.abs(cShort - 1080);
        int bDiff = Math.abs(bShort - 1080);
        if (cDiff != bDiff) return cDiff < bDiff;
        boolean cGe = cShort >= 1080;
        boolean bGe = bShort >= 1080;
        if (cGe != bGe) return cGe;
        long cArea = (long) candidate.getWidth() * candidate.getHeight();
        long bArea = (long) current.getWidth() * current.getHeight();
        return cArea < bArea;
    }

    private static Size pickPreviewSize(String camId, String mode) {
        double targetRatio;
        if ("portrait".equals(mode)) {
            targetRatio = 4.0 / 3.0;
        } else if (isVideoMode(mode) || "slowVideo".equals(mode)) {
            targetRatio = 16.0 / 9.0;
        } else if (supportsPhotoRatioMode(mode)) {
            double ar = ratioStringToAspect(readActivePhotoRatio(mode));
            targetRatio = ar > 0 ? ar : (4.0 / 3.0);
        } else {
            targetRatio = 4.0 / 3.0;
        }
        String cid = (camId != null && !camId.isEmpty()) ? camId : "0";
        try {
            CameraManager cm = getCameraManager();
            if (cm != null) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(cid);
                StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    Size[] sizes = map.getOutputSizes(android.graphics.SurfaceTexture.class);
                    if (sizes != null) {
                        Size bestCap = null;
                        Size bestAny = null;
                        for (Size s : sizes) {
                            int w = s.getWidth();
                            int h = s.getHeight();
                            if (w <= 0 || h <= 0) continue;
                            double r = (double) w / (double) h;
                            if (Math.abs(r - targetRatio) >= 0.04) continue;
                            if (Math.min(w, h) <= 1200 && Math.max(w, h) <= 2400
                                    && isBetterPreviewCandidate(s, bestCap)) {
                                bestCap = s;
                            }
                            if (isBetterPreviewCandidate(s, bestAny)) {
                                bestAny = s;
                            }
                        }
                        Size chosen = bestCap != null ? bestCap : bestAny;
                        if (chosen != null) return chosen;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "pickPreviewSize failed camId=" + cid, t);
        }
        if (Math.abs(targetRatio - 1.0) < 0.04) return new Size(1200, 1200);
        if (Math.abs(targetRatio - (16.0 / 9.0)) < 0.04) return new Size(1920, 1080);
        if (targetRatio > 2.0) return "1".equals(cid) ? new Size(2304, 1036) : new Size(2400, 1080);
        return new Size(1440, 1080);
    }

    private static void applyLiveSurfaceBufferSize(Size target) {
        if (target == null) return;
        synchronized (MarbleCaptureHelper.class) {
            SurfaceTexture texture = sLivePreviewTexture;
            if (texture != null && !texture.isReleased()) {
                texture.setDefaultBufferSize(target.getWidth(), target.getHeight());
                Log.i(TAG, "Applied preview SurfaceTexture buffer size "
                    + target.getWidth() + "x" + target.getHeight() + " to " + texture);
            }
        }
    }

    public static void onDeviceConfigure(Object ocsDevice, String requestedMode) {
        if (ocsDevice == sOcsDevice && (sRecording || sVideoBusy)) return;
        armPreviewTransition();
        Surface live = getLiveSurface();
        Object targets = getField(ocsDevice, "mPreviewSurfaces");
        String cid = sCurrentCamId != null ? sCurrentCamId : "0";
        Size desiredPreview = pickPreviewSize(cid, sCameraMode);
        Size configuredSize = sWarmSessionPending ? sPendingWarmPreviewSize : sActivePreviewSize;
        if (ocsDevice == sOcsDevice && java.util.Objects.equals(sPreviewMode, sCameraMode)
                && desiredPreview.equals(configuredSize)
                && live != null && live == sPreviewSurface && live.isValid()
                && (sWarmSessionPending || sCaptureSession != null
                    || (java.util.Objects.equals(requestedMode, getField(ocsDevice, "mModeName"))
                        && targets instanceof java.util.Collection
                        && ((java.util.Collection<?>) targets).contains(live)))) {
            // Keep warm dual preview+jpeg MIVI session (or in-flight setup) alive across OCS configure().
            return;
        }
        if (ocsDevice != sOcsDevice) {
            sOpenToken.incrementAndGet();
            sCapturing = false;
            sSwitching = false;
            sSnapWhenWarmReady = false;
            sPendingReadySurface = null;
            sPreviewSurface = null;
            if (sBgHandler != null) {
                sBgHandler.removeCallbacks(sRefreshPhotoPreview);
                sBgHandler.removeCallbacks(sRefreshVideoPreview);
            }
        }
        sOcsDevice = ocsDevice;
        sCaptureSession = null;
        sLastCamDevice = null;
        sActivePreviewSize = null;
        sMiviSessionOp = 0;
        sWarmPreviewToken = null;
        sPendingWarmPreviewSize = null;
        sWarmSessionPending = false;
        clearOcsSurfaces(ocsDevice, null);
        Log.i(TAG, "onDeviceConfigure cleared stale surfaces ocs=" + ocsDevice);
    }

    public static boolean onDirectPreviewFrame() {
        String mode = sCameraMode;
        long now = SystemClock.elapsedRealtime();
        if (isVideoMode(mode)) {
            sLastVideoPreviewFrame = now;
            return true;
        }
        return "night".equals(mode) || "portrait".equals(mode) || ("common".equals(mode) && sPhotoPreviewFromNight)
            || "highPixel".equals(mode) || "macro".equals(mode) || now < sResumeModePreviewUntil;
    }

    public static boolean skipPreviewAnimation() {
        return skipPreviewAnimation(sCameraMode);
    }

    public static boolean skipPreviewAnimation(String mode) {
        return "commonVideo".equals(mode) || "night".equals(mode) || "portrait".equals(mode)
            || ("common".equals(mode) && ("night".equals(sCameraMode) || "portrait".equals(sCameraMode)
                || sPhotoPreviewFromNight));
    }

    private static void finishDirectPreviewTransition(CameraCaptureSession session) {
        sMainHandler.post(() -> {
            if (session != sCaptureSession || sSwitching) return;
            String mode = sCameraMode;
            if (!isVideoMode(mode) && !"night".equals(mode) && !"portrait".equals(mode)
                    && !("common".equals(mode) && (sPhotoPreviewFromNight || "0".equals(sCurrentCamId)))) return;
            Object animator = sBlurAnimator;
            if (animator == null) return;
            try {
                Object ui = animator.getClass().getMethod("S").invoke(animator);
                Object preview = getField(ui, "g");
                if (preview != null) {
                    preview.getClass().getMethod("Qg").invoke(preview);
                    preview.getClass().getMethod("Th").invoke(preview);
                }
            } catch (ReflectiveOperationException error) {
                Log.w(TAG, "Could not clear the native preview blur", error);
            }
        });
    }

    private static void notifyVideoPreviewReady(CameraCaptureSession session, Object device) {
        if (session != sCaptureSession || device != sOcsDevice || !isVideoMode(sCameraMode)
                || sRecording || sVideoBusy || sSwitching) return;
        if (!Boolean.TRUE.equals(getField(device, "mFirstFrame"))) {
            setField(device, "mFirstFrame", true);
            postOcsStateCallback(device, "onReady");
        }
        dismissBlur();
        finishDirectPreviewTransition(session);
    }

    private static void recoverClosedVideoPreview(CameraCaptureSession session, Object device,
                                                  Surface preview) {
        if (session != sCaptureSession) return;
        sCaptureSession = null;
        sLastCamDevice = null;
        sActivePreviewSize = null;
        if (!isVideoMode(sCameraMode) || sRecording || sVideoBusy || sSwitching) return;
        sBgHandler.postDelayed(() -> {
            if (sCaptureSession == null && !sWarmSessionPending && !sVideoBusy && !sRecording
                    && isVideoMode(sCameraMode) && device == sOcsDevice && preview == sPreviewSurface
                    && preview.isValid() && getField(device, "mCameraDevice") == sActiveCamDevice) {
                armPreviewTransition();
                onDeviceReady(device, preview);
            }
        }, 250L);
    }

    public static boolean onDeviceReady(final Object ocsDevice, final Surface previewSurface) {
        if (ocsDevice != sOcsDevice) {
            sOpenToken.incrementAndGet();
            sCapturing = false;
            sSwitching = false;
            sSnapWhenWarmReady = false;
            sPendingReadySurface = null;
            sPreviewSurface = null;
            if (sBgHandler != null) {
                sBgHandler.removeCallbacks(sRefreshPhotoPreview);
                sBgHandler.removeCallbacks(sRefreshVideoPreview);
            }
        }
        sOcsDevice = ocsDevice;
        String prevMode = sPreviewMode;
        boolean sameSurface = (previewSurface != null && previewSurface == sPreviewSurface && previewSurface.isValid());
        sPreviewMode = sCameraMode;
        sPreviewSurface = previewSurface;
        if (!sameSurface || !java.util.Objects.equals(prevMode, sPreviewMode)) {
            sLastVideoPreviewFrame = 0L;
        }
        if (!sameSurface && previewSurface != null && previewSurface.isValid()) {
            armPreviewTransition();
        }

        if (sRecording || sVideoBusy) {
            return true;
        }
        if (sSwitching) {
            if (previewSurface != null && previewSurface.isValid()) {
                sPendingReadySurface = previewSurface;
            }
            return true;
        }

        final CameraDevice previewDevice = (CameraDevice) getField(ocsDevice, "mCameraDevice");
        if (previewDevice != null && previewSurface != null && previewSurface.isValid()) {
            final String previewId = previewDevice.getId();
            boolean modeChanged = (prevMode != null && !prevMode.equals(sCameraMode));
            if (modeChanged) {
                sZoomRatio = 1.0f;
            }
            boolean macroMode = "macro".equals(sCameraMode);
            boolean rearPortrait = "portrait".equals(sCameraMode) && !"1".equals(previewId);
            boolean fullResolution = "highPixel".equals(sCameraMode);
            if ((macroMode && !"3".equals(previewId)) || (!macroMode && "3".equals(previewId))
                    || (rearPortrait && !"4".equals(previewId)) || (!rearPortrait && "4".equals(previewId))
                    || (modeChanged && "2".equals(previewId))
                    || (fullResolution && !"0".equals(previewId))
                    || (sJpegReader != null && sFullResolutionReader != fullResolution)) {
                sZoomRatio = 1.0f;
                openCameraId(macroMode ? "3" : (rearPortrait ? "4" : "0"), null, previewSurface);
                return true;
            }

            final String requestedMode = sCameraMode;
            int desiredMiviOp = targetMiviOperation(previewId, requestedMode);
            boolean desiredRaw = shouldUseProRaw(previewId);
            final Size desiredPreview = pickPreviewSize(previewId, requestedMode);
            Size configuredSize = sWarmSessionPending ? sPendingWarmPreviewSize : sActivePreviewSize;
            if (sameSurface && previewDevice == sActiveCamDevice
                    && java.util.Objects.equals(prevMode, requestedMode)
                    && desiredPreview.equals(configuredSize)
                    && sSessionHasRaw == desiredRaw
                    && (sWarmSessionPending
                        || (sCaptureSession != null && sLastCamDevice == previewDevice
                            && previewSurface == sSessionPreviewSurface
                            && sMiviSessionOp == desiredMiviOp))) {
                if (!sWarmSessionPending && sCaptureSession != null) {
                    if (!Boolean.TRUE.equals(getField(ocsDevice, "mConfiguredCallbackSent"))) {
                        setField(ocsDevice, "mConfiguredCallbackSent", Boolean.TRUE);
                        postOcsStateCallback(ocsDevice, "onSessionConfigured");
                    }
                    postOcsStateCallback(ocsDevice, "onActive");
                    setField(ocsDevice, "mFirstFrame", Boolean.TRUE);
                    postOcsStateCallback(ocsDevice, "onReady");
                    dismissBlur();
                    finishDirectPreviewTransition(sCaptureSession);
                }
                return true;
            }

            ensureBg();
            boolean deviceChanged = (previewDevice != sActiveCamDevice);
            sActiveCamDevice = previewDevice;
            sCurrentCamId = previewId;
            if (deviceChanged) {
                sActiveRegions = null;
                sLockedDevice = null;
                sEvComp = 0;
                if ("0".equals(previewId)) {
                    sZoomRatio = 1.0f;
                    sLastRearCamId = "0";
                }
            }
            sCaptureSession = null;
            sLastCamDevice = null;
            sActivePreviewSize = null;
            sMiviSessionOp = 0;
            final Object previewToken = new Object();
            sWarmPreviewToken = previewToken;
            sPendingWarmPreviewSize = desiredPreview;
            sWarmSessionPending = true;
            clearOcsSurfaces(ocsDevice, null);
            if ("night".equals(requestedMode) || "portrait".equals(requestedMode)
                    || "portrait".equals(prevMode) || sPhotoPreviewFromNight) {
                setField(ocsDevice, "mFirstFrame", Boolean.FALSE);
            }

            Log.i(TAG, "onDeviceReady: starting warm still/MIVI session ocs=" + ocsDevice
                + " camId=" + previewId + " mode=" + sCameraMode + " op=0x" + Integer.toHexString(desiredMiviOp)
                + " preview=" + desiredPreview);

            sBgHandler.post(() -> {
                if (!java.util.Objects.equals(requestedMode, sCameraMode)
                        || sWarmPreviewToken != previewToken) return;
                if (previewDevice != sActiveCamDevice || previewSurface != sPreviewSurface
                        || sRecording || sVideoBusy || sSwitching) {
                    sWarmSessionPending = false;
                    return;
                }
                try {
                    applyLiveSurfaceBufferSize(desiredPreview);
                    ensureJpegReader(previewId);
                    createStillSession(previewDevice, previewSurface, sJpegReader.getSurface(),
                        new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession session) {
                                if (!java.util.Objects.equals(requestedMode, sCameraMode)
                                        || sWarmPreviewToken != previewToken) {
                                    session.close();
                                    return;
                                }
                                sWarmSessionPending = false;
                                if (previewDevice != sActiveCamDevice || previewSurface != sPreviewSurface
                                    || sRecording || sVideoBusy || sSwitching) {
                                    try { session.close(); } catch (Throwable ignored) {}
                                    return;
                                }
                                sLastCamDevice = previewDevice;
                                sSessionPreviewSurface = previewSurface;
                                sCaptureSession = session;
                                sActivePreviewSize = desiredPreview;
                                if (ocsDevice != null) {
                                    setField(ocsDevice, "mSession", session);
                                    if (!Boolean.TRUE.equals(getField(ocsDevice, "mConfiguredCallbackSent"))) {
                                        setField(ocsDevice, "mConfiguredCallbackSent", Boolean.TRUE);
                                        postOcsStateCallback(ocsDevice, "onSessionConfigured");
                                    }
                                    postOcsStateCallback(ocsDevice, "onActive");
                                }
                                Log.i(TAG, "Warm still/MIVI session active camId=" + previewId
                                    + " miviOp=0x" + Integer.toHexString(sMiviSessionOp));
                                ensureOrientationListener();
                                if (sSnapWhenWarmReady && sCapturing) {
                                    sSnapWhenWarmReady = false;
                                    captureAfterPreviewSettles(previewDevice, session, previewSurface,
                                        getJpegOrientation(previewId));
                                    dismissBlur();
                                    return;
                                }
                                startRepeatingPreview(previewDevice, session, previewSurface,
                                    new CameraCaptureSession.CaptureCallback() {
                                        private boolean notifiedReady;
                                        @Override public void onCaptureCompleted(
                                                CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
                                            if (sProMode) sProMetering.onCaptureCompleted(s, r, res);
                                            if (!notifiedReady && s == sCaptureSession
                                                    && java.util.Objects.equals(requestedMode, sCameraMode)) {
                                                notifiedReady = true;
                                                if (ocsDevice != null
                                                        && !Boolean.TRUE.equals(getField(ocsDevice, "mFirstFrame"))) {
                                                    setField(ocsDevice, "mFirstFrame", Boolean.TRUE);
                                                    postOcsStateCallback(ocsDevice, "onReady");
                                                }
                                                dismissBlur();
                                                if (isVideoMode(requestedMode) || "night".equals(requestedMode)
                                                        || "portrait".equals(requestedMode)
                                                        || "portrait".equals(prevMode)
                                                        || sPhotoPreviewFromNight) finishDirectPreviewTransition(s);
                                            }
                                        }
                                    });
                                if (isVideoMode(sCameraMode)) {
                                    sBgHandler.postDelayed(() -> notifyVideoPreviewReady(session, ocsDevice), 400L);
                                }
                            }

                            @Override public void onClosed(CameraCaptureSession session) {
                                recoverClosedVideoPreview(session, ocsDevice, previewSurface);
                            }

                            @Override public void onConfigureFailed(CameraCaptureSession session) {
                                if (!java.util.Objects.equals(requestedMode, sCameraMode)
                                        || sWarmPreviewToken != previewToken) return;
                                sWarmSessionPending = false;
                                boolean pendingSnap = sSnapWhenWarmReady;
                                sSnapWhenWarmReady = false;
                                sCapturing = false;
                                if (pendingSnap) notifyIntervalShotFinished(false);
                                Log.e(TAG, "Warm still/MIVI session configure failed camId=" + previewId);
                            }
                        });
                } catch (Throwable t) {
                    if (!java.util.Objects.equals(requestedMode, sCameraMode)
                            || sWarmPreviewToken != previewToken) return;
                    sWarmSessionPending = false;
                    boolean pendingSnap = sSnapWhenWarmReady;
                    sSnapWhenWarmReady = false;
                    sCapturing = false;
                    if (pendingSnap) notifyIntervalShotFinished(false);
                    Log.e(TAG, "Warm still/MIVI session exception camId=" + previewId, t);
                }
            });
            return true;
        }

        sCaptureSession = null;
        sLastCamDevice = null;
        sActivePreviewSize = null;
        sMiviSessionOp = 0;
        clearOcsSurfaces(ocsDevice, previewSurface);
        CameraDevice dev = (CameraDevice) getField(ocsDevice, "mCameraDevice");
        if (dev != null && dev != sActiveCamDevice) {
            sActiveCamDevice = dev;
            String cid = (String) getField(ocsDevice, "mCameraId");
            if (cid != null && !cid.isEmpty()) {
                sCurrentCamId = cid;
                if ("0".equals(cid)) {
                    sZoomRatio = 1.0f;
                    sLastRearCamId = "0";
                }
            }
        }
        if (dev == null && isVideoMode(sCameraMode)) {
            ensureBg();
            sBgHandler.postDelayed(() -> {
                if (ocsDevice == sOcsDevice && previewSurface == sPreviewSurface
                        && isVideoMode(sCameraMode) && !sRecording && !sVideoBusy
                        && getField(ocsDevice, "mCameraDevice") instanceof CameraDevice) {
                    onDeviceReady(ocsDevice, previewSurface);
                }
            }, 300L);
        }
        Log.i(TAG, "onDeviceReady ocs=" + ocsDevice + " camId=" + sCurrentCamId + " surf=" + previewSurface);
        dismissBlur();
        return false;
    }

    private static final Runnable sZoomApplyRunnable = new Runnable() {
        @Override public void run() {
            if (sSwitching || sCapturing || sVideoBusy) return;
            CameraDevice dev = sActiveCamDevice;
            if (dev == null && sOcsDevice != null) {
                dev = (CameraDevice) getField(sOcsDevice, "mCameraDevice");
                sActiveCamDevice = dev;
            }
            CameraCaptureSession sess = sCaptureSession;
            if (sess == null && sOcsDevice != null) {
                sess = (CameraCaptureSession) getField(sOcsDevice, "mSession");
            }
            Surface prev = sPreviewSurface;
            if (prev == null || !prev.isValid()) prev = getLiveSurface();
            if (dev != null && sess != null && prev != null && prev.isValid()) {
                try {
                    if (sRecording && sRecordSurface != null) {
                        CaptureRequest.Builder rb = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        rb.addTarget(prev);
                        rb.addTarget(sRecordSurface);
                        rb.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                        rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                        rb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                        rb.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                        if (sTorchEnabled) rb.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
                        applyZoom(rb);
                        sess.setRepeatingRequest(rb.build(), null, sBgHandler);
                    } else {
                        startRepeatingPreview(dev, sess, prev);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "zoom apply failed", t);
                }
            }
        }
    };

    private static void ensureBg() {
        if (sBgThread == null) {
            sBgThread = new HandlerThread("MarbleCaptureBg");
            sBgThread.start();
            sBgHandler = new Handler(sBgThread.getLooper());
        }
        if (sSound == null) {
            try {
                sSound = new MediaActionSound();
                sSound.load(MediaActionSound.SHUTTER_CLICK);
                sSound.load(MediaActionSound.START_VIDEO_RECORDING);
                sSound.load(MediaActionSound.STOP_VIDEO_RECORDING);
            } catch (Throwable ignored) {}
        }
    }

    static Object getField(Object target, String name) {
        if (target == null) return null;
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void setField(Object target, String name, Object value) {
        if (target == null) return;
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    static Application getApp() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            return (Application) m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static CameraManager getCameraManager() {
        Application app = getApp();
        if (app != null) {
            return (CameraManager) app.getSystemService(Context.CAMERA_SERVICE);
        }
        Object ctx = getField(sOcsDevice, "mContext");
        if (ctx instanceof Context) {
            return (CameraManager) ((Context) ctx).getSystemService(Context.CAMERA_SERVICE);
        }
        return null;
    }

    private static Size pickBestJpegSize(String camId) {
        try {
            CameraManager cm = getCameraManager();
            if (cm != null) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(camId);
                StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    List<Size> all = new ArrayList<Size>();
                    Size[] normal = map.getOutputSizes(ImageFormat.JPEG);
                    if (normal != null) all.addAll(Arrays.asList(normal));
                    Size[] high = map.getHighResolutionOutputSizes(ImageFormat.JPEG);
                    if (high != null) all.addAll(Arrays.asList(high));

                    Size best43 = null;
                    long best43Area = 0;
                    Size bestAny = null;
                    long bestAnyArea = 0;
                    for (Size s : all) {
                        long area = (long) s.getWidth() * s.getHeight();
                        if (area > bestAnyArea) {
                            bestAny = s;
                            bestAnyArea = area;
                        }
                        float ratio = (float) s.getWidth() / (float) s.getHeight();
                        if (Math.abs(ratio - (4.0f / 3.0f)) < 0.05f && area > best43Area) {
                            best43 = s;
                            best43Area = area;
                        }
                    }
                    Size chosen = best43 != null ? best43 : bestAny;
                    if (chosen != null) {
                        Log.i(TAG, "pickBestJpegSize camId=" + camId + " -> " + chosen.getWidth() + "x" + chosen.getHeight());
                        return chosen;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "pickBestJpegSize failed for camId=" + camId, t);
        }
        if ("1".equals(camId)) return new Size(2304, 1728);
        if ("2".equals(camId)) return new Size(3280, 2464);
        if ("3".equals(camId)) return new Size(1600, 1200);
        return new Size(4624, 3472);
    }

    private static String getOplusScopedPref(String keyName, String defVal) {
        try {
            Class<?> dmCls = Class.forName("com.oplus.camera.data.DataManager");
            Class<?> dkCls = Class.forName("com.oplus.camera.data.DataKey");
            Object dm = dmCls.getMethod("getInstance").invoke(null);
            Class<?> eCls = Class.forName("androidx.preference.e");
            Method b = dmCls.getMethod("b", dkCls, Object.class);
            if (dm != null) {
                try {
                    // Use the same registered DataKey as the native menu.
                    Class<?> registry = Class.forName("ib.a");
                    Object menuKey = registry.getMethod("b", String.class).invoke(null, keyName);
                    if (menuKey != null) {
                        Object selected = b.invoke(dm, menuKey, null);
                        if (selected != null) return String.valueOf(selected);
                    }
                } catch (ReflectiveOperationException ignored) {}
                try {
                    Method z0 = eCls.getDeclaredMethod("z0", Class.class, String.class);
                    z0.setAccessible(true);
                    Object zKey = z0.invoke(null, String.class, keyName);
                    if (zKey != null) {
                        Object res = b.invoke(dm, zKey, null);
                        if (res != null) return String.valueOf(res);
                    }
                } catch (Throwable ignored) {}
                try {
                    Method sMethod = eCls.getDeclaredMethod("S", Class.class, String.class);
                    sMethod.setAccessible(true);
                    Object sKey = sMethod.invoke(null, String.class, keyName);
                    if (sKey != null) {
                        Object res = b.invoke(dm, sKey, null);
                        if (res != null) return String.valueOf(res);
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return defVal;
    }

    private static void syncVideoPrefsIfUnset() {
        if (sVideoSizePref == null) {
            sVideoSizePref = getOplusScopedPref("pref_video_size_key", "video_size_1080p");
        }
        if (sVideoFpsPref == 0) {
            String fps = getOplusScopedPref("pref_video_fps_key", "30");
            sVideoFpsPref = "60".equals(fps.trim()) ? 60 : 30;
        }
        if (sVideoSuperEis == null) {
            String eis = getOplusScopedPref("pref_video_super_eis_key", "off");
            sVideoSuperEis = "on".equalsIgnoreCase(eis);
        }
        if (sVideoHdr == null) {
            String hdr = getOplusScopedPref("key_video_hdr", "off");
            sVideoHdr = "on".equalsIgnoreCase(hdr);
        }
        if (sVideoHevc == null) {
            String codec = getOplusScopedPref("pref_video_codec_key", "H264");
            sVideoHevc = "H265".equalsIgnoreCase(codec) || "HEVC".equalsIgnoreCase(codec);
        }
    }

    private static Size pickVideoSize(String camId) {
        syncVideoPrefsIfUnset();
        if ("3".equals(camId)) return new Size(1280, 720);
        boolean superEis = Boolean.TRUE.equals(sVideoSuperEis) && !"1".equals(camId)
            && !(sProVideoMode && "professional".equals(sCameraMode));
        String pref = sVideoSizePref != null ? sVideoSizePref : "video_size_1080p";
        int wantW = 1920, wantH = 1080;
        if (!superEis) {
            if (pref.contains("4k")) {
                wantW = 3840;
                wantH = 2160;
            } else if (pref.contains("720")) {
                wantW = 1280;
                wantH = 720;
            }
        }
        try {
            CameraManager cm = getCameraManager();
            if (cm != null) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(camId);
                StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    Size[] sizes = map.getOutputSizes(MediaRecorder.class);
                    if (sizes != null) {
                        for (Size s : sizes) {
                            if (s.getWidth() == wantW && s.getHeight() == wantH) return s;
                        }
                        for (Size s : sizes) {
                            if (s.getWidth() == 1920 && s.getHeight() == 1080) return s;
                        }
                        for (Size s : sizes) {
                            if (s.getWidth() == 1280 && s.getHeight() == 720) return s;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return new Size(1920, 1080);
    }

    private static boolean supportsMainVideoHdr() {
        Boolean cached = sMainVideoHdrSupported;
        if (cached != null) return cached;
        CameraManager manager = getCameraManager();
        if (manager == null) return false;
        try {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics("0");
            for (CameraCharacteristics.Key<?> key : characteristics.getKeys()) {
                if (!"com.xiaomi.camera.supportedfeatures.videoHdrSupported".equals(key.getName())) continue;
                Object value = characteristics.get(key);
                boolean supported = value instanceof Number && ((Number) value).intValue() != 0;
                sMainVideoHdrSupported = supported;
                return supported;
            }
            sMainVideoHdrSupported = false;
        } catch (Exception error) {
            Log.w(TAG, "Could not read the main camera's video HDR capability", error);
        }
        return false;
    }

    private static int resolveVideoFps(String camId, Size vSize, boolean hdrEnabled) {
        syncVideoPrefsIfUnset();
        int desired = (sVideoFpsPref == 60) ? 60 : 30;
        if (desired < 60) return 30;
        if ("3".equals(camId)) return 30;
        if (hdrEnabled && "0".equals(camId)) return 30;
        if ("2".equals(camId)) {
            // Ultrawide CustomHFRFpsTable supports 60fps at 720p, 30fps at 1080p
            return (vSize.getWidth() <= 1280) ? 60 : 30;
        }
        if ("1".equals(camId)) {
            return (vSize.getWidth() <= 1920) ? 60 : 30;
        }
        // Main OV64B (camId=0) supports 60fps at 720p, 1080p, and 4K via Qualcomm CustomHFRFpsTable
        return 60;
    }

    private static boolean isVideoEisSupported(String camId, Size vSize, int fps) {
        if ("3".equals(camId)) return false;
        // marble static metadata: xiaomi.capabilities.videoStabilization.60fpsSupported (4K60) == 0,
        // while 1080p60fpsSupported == 1 and 720p/1080p/4K @ 30fps == 1.
        if (vSize.getWidth() >= 3840 && fps >= 60) return false;
        if ("1".equals(camId) && fps >= 60) return false;
        return true;
    }

    private static int resolveVideoMiviOp(String camId, Size vSize, int fps, boolean superEis, boolean hdrEnabled) {
        if ("3".equals(camId)) return 0;
        if (!isVideoEisSupported(camId, vSize, fps)) return 0;
        if (hdrEnabled && "0".equals(camId) && fps <= 30) {
            return MIVI_OP_VIDEO_HDR;
        }
        if (superEis && ("0".equals(camId) || "2".equals(camId))) {
            return MIVI_OP_ANTI_SHAKE;
        }
        if ("0".equals(camId) || "1".equals(camId) || "2".equals(camId)) {
            return MIVI_OP_VIDEO_NORMAL;
        }
        return 0;
    }

    private static int computeVideoBitrate(Size vSize, int fps, boolean hevc) {
        boolean is4k = vSize.getWidth() >= 3840;
        boolean is1080 = vSize.getWidth() >= 1920;
        boolean is60 = fps >= 60;
        if (is4k) {
            return is60 ? (hevc ? 45000000 : 62000000) : (hevc ? 22000000 : 32000000);
        }
        if (is1080) {
            return is60 ? (hevc ? 20000000 : 30000000) : (hevc ? 10000000 : 15000000);
        }
        return is60 ? (hevc ? 9000000 : 12000000) : (hevc ? 6000000 : 8000000);
    }

    private static void applyVideoRecordParams(CaptureRequest.Builder b, String cid, CameraCharacteristics cc) {
        int fps = sActiveVideoFps > 0 ? sActiveVideoFps : 30;
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new android.util.Range<>(fps, fps));

        int[] stabModes = cc != null ? cc.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) : null;
        boolean hwEisAvail = stabModes != null && Arrays.stream(stabModes)
            .anyMatch(m -> m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
        if (hwEisAvail) {
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                sActiveVideoEis ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }

        applyOpticalStabilization(b, cc);

        int op = sMiviSessionOp;
        if (op != 0) {
            boolean depurple = "0".equals(cid) || "2".equals(cid);
            setVendorByte(b, "com.xiaomi.algo.depurpleEnable", (byte) (depurple ? 1 : 0));
            if (op == MIVI_OP_VIDEO_HDR || sActiveVideoHdr) {
                setVendorInt(b, "com.xiaomi.algo.hdrVideoMode", 1);
                setVendorInt(b, "org.codeaurora.qcamera3.sessionParameters.HDRVideoMode", 1);
            }
        }
    }

    private static volatile int sDeviceOrientation = 0;
    private static volatile boolean sOrientationReceived = false;
    private static android.view.OrientationEventListener sOrientationListener;

    private static void ensureOrientationListener() {
        if (sOrientationListener != null) return;
        final android.app.Application app = getApp();
        if (app == null) return;
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            if (sOrientationListener != null) return;
            try {
                android.view.OrientationEventListener l = new android.view.OrientationEventListener(app) {
                    @Override public void onOrientationChanged(int degrees) {
                        if (degrees == android.view.OrientationEventListener.ORIENTATION_UNKNOWN) return;
                        int current = sDeviceOrientation;
                        int dist = Math.abs(degrees - current);
                        dist = Math.min(dist, 360 - dist);
                        if (!sOrientationReceived || dist >= 55) {
                            sDeviceOrientation = ((degrees + 45) / 90 * 90) % 360;
                            sOrientationReceived = true;
                        }
                    }
                };
                if (l.canDetectOrientation()) {
                    l.enable();
                    sOrientationListener = l;
                }
            } catch (Throwable t) {
                Log.w(TAG, "OrientationEventListener unavailable", t);
            }
        });
    }

    private static int getDeviceOrientationDegrees() {
        ensureOrientationListener();
        if (sOrientationReceived) return sDeviceOrientation;
        try {
            android.app.Application app = getApp();
            if (app != null) {
                android.view.WindowManager wm = (android.view.WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
                if (wm != null && wm.getDefaultDisplay() != null) {
                    int rot = wm.getDefaultDisplay().getRotation();
                    if (rot == android.view.Surface.ROTATION_90) return 270;
                    if (rot == android.view.Surface.ROTATION_180) return 180;
                    if (rot == android.view.Surface.ROTATION_270) return 90;
                }
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static int getJpegOrientation(String camId) {
        int sensor = getSensorOrientation(camId);
        int devRot = getDeviceOrientationDegrees();
        boolean front = "1".equals(camId);
        if (!front) {
            try {
                CameraManager cm = getCameraManager();
                if (cm != null) {
                    Integer facing = cm.getCameraCharacteristics(camId).get(CameraCharacteristics.LENS_FACING);
                    front = (facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT);
                }
            } catch (Throwable ignored) {}
        }
        return front ? (sensor - devRot + 360) % 360 : (sensor + devRot) % 360;
    }

    private static int getSensorOrientation(String camId) {
        try {
            CameraManager cm = getCameraManager();
            if (cm != null) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(camId);
                Integer o = cc.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if (o != null) return o;
            }
        } catch (Throwable ignored) {}
        return "1".equals(camId) ? 270 : 90;
    }

    private static void applyZoom(CaptureRequest.Builder b) {
        applyZoom(b, false);
    }

    private static void applyZoom(CaptureRequest.Builder b, boolean still) {
        try {
            float z = sZoomRatio;
            if (z < 1.0f) z = 1.0f;
            if (z > 10.0f) z = 10.0f;
            String cid = sCurrentCamId != null ? sCurrentCamId : "0";
            CameraManager cm = getCameraManager();
            boolean useRatio = true;
            if (cm != null) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(cid);
                android.util.Range<Float> range = cc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                if (range != null) {
                    float clamped = Math.max(range.getLower(), Math.min(z, range.getUpper()));
                    b.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped);
                } else {
                    useRatio = false;
                }
                if (!useRatio) {
                    android.graphics.Rect active = cc.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                    if (active != null && active.width() > 0 && active.height() > 0) {
                        int cw = Math.round(active.width() / z);
                        int ch = Math.round(active.height() / z);
                        int cx = (active.width() - cw) / 2;
                        int cy = (active.height() - ch) / 2;
                        b.set(CaptureRequest.SCALER_CROP_REGION, new android.graphics.Rect(cx, cy, cx + cw, cy + ch));
                    }
                }
                if (Boolean.TRUE.equals(cc.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                    b.set(CaptureRequest.FLASH_MODE, sTorchEnabled
                        ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
                }
                CameraDevice lockedDevice = sLockedDevice;
                boolean isLocked = lockedDevice != null && lockedDevice == sActiveCamDevice
                    && cid.equals(lockedDevice.getId());
                if (isLocked && Boolean.TRUE.equals(cc.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE))) {
                    b.set(CaptureRequest.CONTROL_AE_LOCK, true);
                }
                android.hardware.camera2.params.MeteringRectangle[] activeRegs = sActiveRegions;
                if (isLocked || activeRegs != null) {
                    int[] afModes = cc.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                    if (afModes != null && Arrays.stream(afModes)
                            .anyMatch(mode -> mode == CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
                        Integer maxAf = cc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                        if (activeRegs != null && maxAf != null && maxAf > 0) {
                            b.set(CaptureRequest.CONTROL_AF_REGIONS, activeRegs);
                        }
                    }
                    Integer maxAe = cc.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                    if (activeRegs != null && maxAe != null && maxAe > 0) {
                        b.set(CaptureRequest.CONTROL_AE_REGIONS, activeRegs);
                    }
                }
                android.util.Range<Integer> aeRange = cc.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                if (aeRange != null) {
                    int ev = Math.max(aeRange.getLower(), Math.min(sEvComp, aeRange.getUpper()));
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, ev);
                }
                applyProParameters(b, cc, still);
                if ((sRecording || sVideoSessionActive) && !still && !"slowVideo".equals(sCameraMode)) {
                    applyVideoRecordParams(b, cid, cc);
                } else if (!sRecording && !still && sMiviSessionOp != 0) {
                    // Camera2 can reapply session keys from the first repeating request.
                    // Keep Xiaomi's MIVI session parameters for Night and Portrait sessions.
                    if (sMiviSessionOp == MIVI_OP_SUPER_NIGHT || sMiviSessionOp == MIVI_OP_BOKEH
                            || "portrait".equals(sCameraMode)) {
                        applyMiviSessionParameters(b, sMiviSessionOp);
                    }
                    applyXiaomiMiviRequest(b, cid, false, 0, false);
                }
            } else {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
            }
        } catch (Throwable ignored) {}
    }

    private static int targetMiviOperation(String camId, String mode) {
        if (sProMode || sFullResolutionReader || "highPixel".equals(mode) || "professional".equals(mode)) {
            return 0;
        }
        if (!"0".equals(camId) && !"1".equals(camId) && !"2".equals(camId) && !"4".equals(camId)) {
            return 0;
        }
        if ("night".equals(mode)) {
            return MIVI_OP_SUPER_NIGHT;
        }
        if ("portrait".equals(mode) && ("1".equals(camId) || "4".equals(camId))) {
            return MIVI_OP_BOKEH;
        }
        if ("common".equals(mode) || "portrait".equals(mode)) {
            return MIVI_OP_NORMAL;
        }
        return 0;
    }

    private static boolean setVendorInt(CaptureRequest.Builder b, String name, int val) {
        try {
            b.set(new CaptureRequest.Key<int[]>(name, int[].class), new int[] {val});
            return true;
        } catch (Throwable ignored) {}
        try {
            b.set(new CaptureRequest.Key<Integer>(name, Integer.class), Integer.valueOf(val));
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean setVendorByte(CaptureRequest.Builder b, String name, byte val) {
        try {
            b.set(new CaptureRequest.Key<Byte>(name, Byte.class), Byte.valueOf(val));
            return true;
        } catch (Throwable ignored) {}
        try {
            b.set(new CaptureRequest.Key<byte[]>(name, byte[].class), new byte[] {val});
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean setVendorBytes(CaptureRequest.Builder b, String name, byte[] val) {
        try {
            b.set(new CaptureRequest.Key<byte[]>(name, byte[].class), val);
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static void applyMiviSessionParameters(CaptureRequest.Builder b, int op) {
        boolean opBound = setVendorInt(b, "com.xiaomi.sessionparams.operation", op);
        boolean clientBound = setVendorBytes(b, "com.xiaomi.sessionparams.clientName",
            "com.oplus.camera\0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        setVendorByte(b, "com.xiaomi.sessionparams.cameraxConnection", (byte) 0);
        boolean disableMfhdr = (op == MIVI_OP_SUPER_NIGHT || op == MIVI_OP_BOKEH || "portrait".equals(sCameraMode));
        setVendorInt(b, "org.codeaurora.qcamera3.sessionParameters.EnableMFHDR",
            disableMfhdr ? 0 : 1);
        if (!opBound || !clientBound) {
            Log.w(TAG, "Could not bind Xiaomi MIVI session keys: op=" + opBound + " client=" + clientBound);
        }
    }

    private static void applyXiaomiMiviRequest(CaptureRequest.Builder b, String camId, boolean still,
                                               int orientation, boolean flashFiring) {
        int op = sMiviSessionOp;
        if (op == 0) return;
        boolean night = (op == MIVI_OP_SUPER_NIGHT) && !flashFiring;
        boolean portrait = "portrait".equals(sCameraMode);
        boolean bokeh = (op == MIVI_OP_BOKEH) || portrait;
        boolean rearMiBokeh = portrait && "0".equals(camId);
        // On rear camId=0, only assert xiaomi.bokeh.enabled on still requests so CHI keeps its normal preview graph.
        setVendorByte(b, "xiaomi.bokeh.enabled", (byte) (bokeh && (!rearMiBokeh || still) ? 1 : 0));
        if (bokeh) {
            setVendorBytes(b, "com.xiaomi.algo.bokeh.fNumberApplied", REAR_BOKEH_APERTURE);
            setVendorBytes(b, "xiaomi.bokeh.fNumberApplied", REAR_BOKEH_APERTURE);
        }
        boolean depurple = "0".equals(camId) || "2".equals(camId);
        setVendorByte(b, "com.xiaomi.algo.mfnrEnable", (byte) (night || portrait || flashFiring ? 0 : 1));
        setVendorByte(b, "com.xiaomi.algo.hdrMode", (byte) (night || portrait || flashFiring ? 0 : 1));
        boolean nightBound = setVendorByte(b, "com.xiaomi.algo.nightModeEnable", (byte) (night ? 1 : 0));
        setVendorByte(b, "com.xiaomi.algo.depurpleEnable", (byte) (depurple ? 1 : 0));
        setVendorByte(b, "com.xiaomi.algo.mibokehEnable", (byte) (bokeh ? 1 : 0));
        if (still) {
            setVendorInt(b, "com.xiaomi.algo.deviceOrientation", orientation);
            if (op == MIVI_OP_SUPER_NIGHT) Log.i(TAG, "SuperNight still request night=" + night + " tagBound=" + nightBound);
        }
    }

    private static void ensureJpegReader(String camId) {
        final boolean fullResolution = "0".equals(camId) && "highPixel".equals(sCameraMode);
        final boolean night = "night".equals(sCameraMode);
        final boolean portrait = "portrait".equals(sCameraMode);
        // A new JPEG surface forces Camera2 to apply the changed Xiaomi session parameters.
        if (sJpegReader != null && camId.equals(sJpegReaderCamId)
                && sFullResolutionReader == fullResolution && sNightJpegReader == night
                && sPortraitJpegReader == portrait) {
            return;
        }
        if (sJpegReader != null) {
            try { sJpegReader.close(); } catch (Throwable ignored) {}
            sJpegReader = null;
        }
        Size sz = fullResolution ? new Size(9248, 6944) : pickBestJpegSize(camId);
        sJpegReader = ImageReader.newInstance(sz.getWidth(), sz.getHeight(), ImageFormat.JPEG, 2);
        sJpegReaderCamId = camId;
        sFullResolutionReader = fullResolution;
        sNightJpegReader = night;
        sPortraitJpegReader = portrait;
        sJpegReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override public void onImageAvailable(ImageReader reader) {
                Image img = null;
                try {
                    img = reader.acquireLatestImage();
                    if (img != null) {
                        ByteBuffer buf = img.getPlanes()[0].getBuffer();
                        byte[] data = new byte[buf.remaining()];
                        buf.get(data);
                        PhotoMetadata metadata = new PhotoMetadata(new Date(), camId, sZoomRatio,
                            sLastIso, sLastExposureNs, sLastAperture, "common".equals(sCameraMode), sMiviSessionOp != 0);
                        String filter = metadata.photoMode ? sCaptureFilter : null;
                        double aspectRatio = fullResolution ? 0 : sCaptureAspectRatio;
                        sPendingPhotos.incrementAndGet();
                        sPhotoWriter.execute(() -> {
                            try {
                                savePhoto(data, metadata, fullResolution, filter, aspectRatio);
                            } finally {
                                sPendingPhotos.decrementAndGet();
                            }
                        });
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "onImageAvailable error", t);
                } finally {
                    if (img != null) img.close();
                    NightCaptureProgress nightCapture = sNightCapture;
                    if (nightCapture != null && nightCapture.reader == reader) {
                        nightCapture.run();
                    } else if (nightCapture == null) {
                        sCapturing = false;
                    }
                    notifyIntervalShotFinished(img != null);
                }
            }
        }, sBgHandler);
    }

    private static void showToast(final String msg) {
        final Application app = getApp();
        if (app == null) return;
        sMainHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    Toast.makeText(app, msg, Toast.LENGTH_SHORT).show();
                } catch (Throwable ignored) {}
            }
        });
    }

    private static Object getDataKeyFromV9D(String fieldName) {
        try {
            Class<?> dCls = Class.forName("v9.d");
            Field f = dCls.getDeclaredField(fieldName);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String getOplusPrefByField(String v9dField, String keyName, String defVal) {
        try {
            Class<?> dmCls = Class.forName("com.oplus.camera.data.DataManager");
            Class<?> dkCls = Class.forName("com.oplus.camera.data.DataKey");
            Object dm = dmCls.getMethod("getInstance").invoke(null);
            Object dataKey = v9dField != null ? getDataKeyFromV9D(v9dField) : null;
            if (dataKey == null && keyName != null) {
                Class<?> eCls = Class.forName("androidx.preference.e");
                Method sMethod = eCls.getDeclaredMethod("S", Class.class, String.class);
                sMethod.setAccessible(true);
                dataKey = sMethod.invoke(null, String.class, keyName);
            }
            if (dm != null && dataKey != null) {
                Method b = dmCls.getMethod("b", dkCls, Object.class);
                Object res = b.invoke(dm, dataKey, defVal);
                if (res != null) return String.valueOf(res);
            }
        } catch (Throwable t) {
            Log.w(TAG, "getOplusPrefByField failed field=" + v9dField + " key=" + keyName, t);
        }
        return defVal;
    }

    private static Bitmap applyWatermarkIfEnabled(Bitmap src, PhotoMetadata metadata) {
        String wmGeneral = getOplusPrefByField("f2", "pref_watermark_function_key", "off");
        String wmMakeup = getOplusPrefByField("j2", "pref_watermark_makeup_function_key", "off");
        String wmHassel = getOplusPrefByField("k2", "pref_hasselblad_watermark_function_key", "off");
        String wmCapture = getOplusPrefByField(null, "pref_watermark_capture_switch_key", "off");
        boolean hasselblad = "on".equalsIgnoreCase(wmHassel);
        boolean enabled = "on".equalsIgnoreCase(wmGeneral)
            || "on".equalsIgnoreCase(wmMakeup)
            || hasselblad
            || "on".equalsIgnoreCase(wmCapture);
        String author = getOplusPrefByField("g2", "pref_watermark_author_key", "");
        String position = getOplusPrefByField("d2", "pref_watermark_position_key", "bottom_left");
        String sizePref = getOplusPrefByField("i2", "pref_watermark_size_key", "medium");
        Log.i(TAG, "watermark check: general=" + wmGeneral + " makeup=" + wmMakeup + " hassel=" + wmHassel
            + " capture=" + wmCapture + " author=" + author + " pos=" + position + " size=" + sizePref + " -> enabled=" + enabled);
        if (!enabled) return src;

        try {
            int w = src.getWidth();
            int h = src.getHeight();
            int shortEdge = Math.min(w, h);

            String showTime = getOplusPrefByField("m2", "pref_watermark_date_and_time", "on");
            String showDevice = getOplusPrefByField(null, "pref_watermark_phone", "on");
            String borderColor = getOplusPrefByField(null, "pref_watermark_border_color_key", "white");
            boolean frameStyle = "on".equalsIgnoreCase(wmMakeup) || "on".equalsIgnoreCase(wmHassel);
            boolean darkFrame = "black".equalsIgnoreCase(borderColor);

            float sizeScale = "large".equalsIgnoreCase(sizePref) ? 1.25f : ("small".equalsIgnoreCase(sizePref) ? 0.80f : 1.0f);

            String cid = metadata.cameraId;
            int focalMm = "2".equals(cid) ? 16 : ("3".equals(cid) ? 20 : ("1".equals(cid) ? 26 : Math.round(24f * Math.max(1f, metadata.zoom))));
            float ap = metadata.aperture > 0f ? metadata.aperture : ("2".equals(cid) ? 2.2f : 1.8f);
            StringBuilder specs = new StringBuilder();
            specs.append(focalMm).append("mm  f/").append(String.format(Locale.US, "%.1f", ap));
            if (metadata.exposure > 0L) {
                double sec = metadata.exposure / 1e9;
                if (sec < 0.5) {
                    specs.append("  1/").append(Math.max(1, Math.round(1.0 / sec))).append("s");
                } else {
                    specs.append("  ").append(String.format(Locale.US, "%.1fs", sec));
                }
            }
            if (metadata.iso > 0) {
                specs.append("  ISO").append(metadata.iso);
            }
            String timeStr = new SimpleDateFormat("yyyy.MM.dd HH:mm", Locale.US).format(metadata.timestamp);
            String customAuthor = author != null ? author.trim() : "";
            String titleStr = "on".equalsIgnoreCase(showDevice) ? "Shot on OnePlus" : (customAuthor.isEmpty() ? "Shot on OnePlus" : customAuthor);

            android.graphics.Bitmap out;
            if (frameStyle) {
                int barH = Math.max(120, Math.round(shortEdge * 0.115f));
                out = android.graphics.Bitmap.createBitmap(w, h + barH, android.graphics.Bitmap.Config.ARGB_8888);
                android.graphics.Canvas c = new android.graphics.Canvas(out);
                c.drawColor(darkFrame ? 0xFF111111 : 0xFFFFFFFF);
                c.drawBitmap(src, 0, 0, null);

                int padX = Math.round(shortEdge * 0.042f);
                int primaryColor = darkFrame ? 0xFFF5F5F5 : 0xFF141414;
                int secondaryColor = darkFrame ? 0xFFAAAAAA : 0xFF666666;

                android.graphics.Paint pTitle = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pTitle.setColor(primaryColor);
                pTitle.setTextSize(barH * 0.27f);
                pTitle.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD));

                android.graphics.Paint pSub = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pSub.setColor(secondaryColor);
                pSub.setTextSize(barH * 0.175f);
                pSub.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL));

                android.graphics.Paint pAccent = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pAccent.setColor(0xFFFF5000);

                float barTop = h;
                float cy = barTop + barH * 0.5f;
                float barW = Math.max(4f, barH * 0.032f);
                c.drawRect(padX, barTop + barH * 0.28f, padX + barW, barTop + barH * 0.72f, pAccent);
                float textX = padX + barW + barH * 0.14f;
                String subStr = hasselblad
                    ? (customAuthor.isEmpty() ? "Hasselblad" : "Hasselblad · " + customAuthor)
                    : customAuthor;
                c.drawText(titleStr, textX, cy - barH * 0.04f, pTitle);
                c.drawText(subStr, textX, cy + barH * 0.22f, pSub);

                android.graphics.Paint pSpec = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pSpec.setColor(primaryColor);
                pSpec.setTextSize(barH * 0.20f);
                pSpec.setTextAlign(android.graphics.Paint.Align.RIGHT);
                pSpec.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD));

                android.graphics.Paint pTime = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pTime.setColor(secondaryColor);
                pTime.setTextSize(barH * 0.165f);
                pTime.setTextAlign(android.graphics.Paint.Align.RIGHT);

                c.drawText(specs.toString(), w - padX, cy - barH * 0.04f, pSpec);
                c.drawText(timeStr, w - padX, cy + barH * 0.21f, pTime);
            } else {
                out = src.copy(android.graphics.Bitmap.Config.ARGB_8888, true);
                android.graphics.Canvas c = new android.graphics.Canvas(out);
                int pad = Math.round(shortEdge * 0.042f);
                android.graphics.Paint pMain = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pMain.setColor(0xFFFFFFFF);
                pMain.setTextSize(shortEdge * 0.034f * sizeScale);
                pMain.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD));
                pMain.setShadowLayer(8f, 0f, 3f, 0xCC000000);

                android.graphics.Paint pSmall = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pSmall.setColor(0xF0FFFFFF);
                pSmall.setTextSize(shortEdge * 0.024f * sizeScale);
                pSmall.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.NORMAL));
                pSmall.setShadowLayer(6f, 0f, 2f, 0xCC000000);

                String pos = position != null ? position.toLowerCase(Locale.US) : "bottom_left";
                float x = pad;
                float yBase = h - pad;
                if (pos.contains("right")) {
                    pMain.setTextAlign(android.graphics.Paint.Align.RIGHT);
                    pSmall.setTextAlign(android.graphics.Paint.Align.RIGHT);
                    x = w - pad;
                } else if (pos.contains("center")) {
                    pMain.setTextAlign(android.graphics.Paint.Align.CENTER);
                    pSmall.setTextAlign(android.graphics.Paint.Align.CENTER);
                    x = w * 0.5f;
                }
                if (pos.equals("center")) {
                    yBase = h * 0.5f + pSmall.getTextSize();
                } else if (pos.contains("top")) {
                    yBase = pad + pMain.getTextSize() + pSmall.getTextSize() * 1.5f;
                }

                StringBuilder line2 = new StringBuilder();
                if (!customAuthor.isEmpty()) {
                    line2.append(customAuthor);
                }
                if ("on".equalsIgnoreCase(showTime)) {
                    if (line2.length() > 0) line2.append("   ");
                    line2.append(timeStr);
                }
                if (line2.length() == 0) {
                    line2.append(specs.toString());
                }
                c.drawText(titleStr, x, yBase - pSmall.getTextSize() * 1.45f, pMain);
                c.drawText(line2.toString(), x, yBase, pSmall);
            }

            return out;
        } catch (Exception e) {
            Log.w(TAG, "Watermark render failed", e);
            return src;
        }
    }

    private static boolean isWatermarkEnabled() {
        String wmGeneral = getOplusPrefByField("f2", "pref_watermark_function_key", "off");
        String wmMakeup = getOplusPrefByField("j2", "pref_watermark_makeup_function_key", "off");
        String wmHassel = getOplusPrefByField("k2", "pref_hasselblad_watermark_function_key", "off");
        String wmCapture = getOplusPrefByField(null, "pref_watermark_capture_switch_key", "off");
        return "on".equalsIgnoreCase(wmGeneral)
            || "on".equalsIgnoreCase(wmMakeup)
            || "on".equalsIgnoreCase(wmHassel)
            || "on".equalsIgnoreCase(wmCapture);
    }

    private static Bitmap decodePhoto(byte[] jpeg, PhotoMetadata metadata) throws java.io.IOException {
        ExifInterface exif = new ExifInterface(new java.io.ByteArrayInputStream(jpeg));
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inMutable = true;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
        if (bitmap == null) throw new java.io.IOException("Camera JPEG could not be decoded");
        int orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_FLIP_HORIZONTAL: matrix.setScale(-1, 1); break;
            case ExifInterface.ORIENTATION_ROTATE_180: matrix.setRotate(180); break;
            case ExifInterface.ORIENTATION_FLIP_VERTICAL: matrix.setScale(1, -1); break;
            case ExifInterface.ORIENTATION_TRANSPOSE: matrix.setScale(-1, 1); matrix.postRotate(270); break;
            case ExifInterface.ORIENTATION_ROTATE_90: matrix.setRotate(90); break;
            case ExifInterface.ORIENTATION_TRANSVERSE: matrix.setScale(-1, 1); matrix.postRotate(90); break;
            case ExifInterface.ORIENTATION_ROTATE_270: matrix.setRotate(270); break;
            default: return bitmap;
        }
        Bitmap oriented = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (oriented != bitmap) bitmap.recycle();
        return oriented;
    }

    private static final class PhotoMetadata {
        final Date timestamp;
        final String cameraId;
        final float zoom;
        final int iso;
        final long exposure;
        final float aperture;
        final boolean photoMode;
        final boolean miviProcessed;

        PhotoMetadata(Date timestamp, String cameraId, float zoom, int iso, long exposure, float aperture, boolean photoMode, boolean miviProcessed) {
            this.timestamp = timestamp;
            this.cameraId = cameraId;
            this.zoom = zoom;
            this.iso = iso;
            this.exposure = exposure;
            this.aperture = aperture;
            this.photoMode = photoMode;
            this.miviProcessed = miviProcessed;
        }
    }

    private static void copyExifToUri(ContentResolver cr, Uri uri, byte[] sourceJpeg, boolean resetOrientation) {
        try {
            ExifInterface source = new ExifInterface(new java.io.ByteArrayInputStream(sourceJpeg));
            try (ParcelFileDescriptor fd = cr.openFileDescriptor(uri, "rw")) {
                if (fd == null) return;
                ExifInterface output = new ExifInterface(fd.getFileDescriptor());
                for (String tag : new String[] {ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL,
                        ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
                        ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_SUBSEC_TIME,
                        ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
                        ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_ISO_SPEED_RATINGS,
                        ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH}) {
                    String value = source.getAttribute(tag);
                    if (value != null) output.setAttribute(tag, value);
                }
                if (resetOrientation) {
                    output.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_NORMAL));
                } else {
                    String orient = source.getAttribute(ExifInterface.TAG_ORIENTATION);
                    if (orient != null) output.setAttribute(ExifInterface.TAG_ORIENTATION, orient);
                }
                android.location.Location loc = getLocationTagIfEnabled();
                if (loc != null) {
                    writeGpsExif(output, loc);
                }
                output.saveAttributes();
            }
        } catch (Throwable t) {
            Log.w(TAG, "copyExifToUri failed", t);
        }
    }

    private static String toExifDms(double coord) {
        double abs = Math.abs(coord);
        int deg = (int) abs;
        abs = (abs - deg) * 60.0;
        int min = (int) abs;
        int sec1000 = (int) Math.round((abs - min) * 60000.0);
        return deg + "/1," + min + "/1," + sec1000 + "/1000";
    }

    private static void writeGpsExif(ExifInterface exif, android.location.Location loc) {
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE, toExifDms(loc.getLatitude()));
        exif.setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, loc.getLatitude() >= 0 ? "N" : "S");
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE, toExifDms(loc.getLongitude()));
        exif.setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, loc.getLongitude() >= 0 ? "E" : "W");
        if (loc.hasAltitude()) {
            double alt = loc.getAltitude();
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, Math.round(Math.abs(alt) * 100.0) + "/100");
            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, alt >= 0 ? "0" : "1");
        }
    }

    private static void applyPhotoLut(Bitmap bitmap, byte[] lut) {
        int width = bitmap.getWidth();
        int[] row = new int[width];
        for (int y = 0; y < bitmap.getHeight(); y++) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1);
            for (int x = 0; x < width; x++) {
                int pixel = row[x];
                int r = ((pixel >>> 16) & 255) * 31;
                int g = ((pixel >>> 8) & 255) * 31;
                int b = (pixel & 255) * 31;
                int ri = Math.min(r / 255, 30);
                int gi = Math.min(g / 255, 30);
                int bi = Math.min(b / 255, 30);
                int rf = r - ri * 255;
                int gf = g - gi * 255;
                int bf = b - bi * 255;
                int offset = (ri + gi * 32 + bi * 1024) * 4;
                int color = 0xff000000;
                for (int channel = 0; channel < 3; channel++) {
                    int at = offset + channel;
                    int rg0 = mixLut(mixLut(lut[at] & 255, lut[at + 4] & 255, rf),
                        mixLut(lut[at + 128] & 255, lut[at + 132] & 255, rf), gf);
                    int rg1 = mixLut(mixLut(lut[at + 4096] & 255, lut[at + 4100] & 255, rf),
                        mixLut(lut[at + 4224] & 255, lut[at + 4228] & 255, rf), gf);
                    color |= mixLut(rg0, rg1, bf) << (16 - channel * 8);
                }
                row[x] = color;
            }
            bitmap.setPixels(row, 0, width, 0, y, width, 1);
        }
    }

    private static int mixLut(int low, int high, int fraction) {
        return (low * (255 - fraction) + high * fraction + 127) / 255;
    }

    private static void savePhoto(byte[] jpeg, PhotoMetadata metadata, boolean fullResolution, String filter, double aspectRatio) {
        Application app = getApp();
        if (app == null) return;
        String mimeType = "image/jpeg";
        String name = "IMG_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
            .format(metadata.timestamp) + ".jpg";
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        cv.put(MediaStore.Images.Media.MIME_TYPE, mimeType);
        cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera");
        cv.put(MediaStore.Images.Media.IS_PENDING, 1);

        ContentResolver cr = app.getContentResolver();
        Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) {
            Log.e(TAG, "savePhoto: MediaStore insert returned null");
            return;
        }
        Bitmap original = null;
        Bitmap rendered = null;
        try {
            Size dimensions;
            byte[] lut = fullResolution ? null : MarblePhotoFilters.cube(filter);
            if (fullResolution) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
                if (bounds.outWidth * (long) bounds.outHeight != 9248L * 6944) {
                    throw new java.io.IOException("Unexpected HI-RES frame size "
                        + bounds.outWidth + "x" + bounds.outHeight);
                }
                dimensions = new Size(bounds.outWidth, bounds.outHeight);
                if (!writeHighResolutionWatermark(cr, uri, jpeg)) {
                    try (OutputStream os = cr.openOutputStream(uri, "wt")) {
                        if (os == null) throw new java.io.IOException("JPEG output unavailable");
                        os.write(jpeg);
                    }
                }
            } else if (aspectRatio == 0 && lut == null && !isWatermarkEnabled()) {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
                dimensions = new Size(bounds.outWidth, bounds.outHeight);
                try (OutputStream os = cr.openOutputStream(uri, "wt")) {
                    if (os == null) throw new java.io.IOException("JPEG output unavailable");
                    os.write(jpeg);
                }
                Log.i(TAG, "Saved native hardware JPEG directly (zero software re-encode) mivi="
                    + metadata.miviProcessed + " bytes=" + jpeg.length);
            } else {
                original = decodePhoto(jpeg, metadata);
                if (aspectRatio > 0) {
                    int width = original.getWidth();
                    int height = original.getHeight();
                    double ratio = width >= height ? aspectRatio : 1 / aspectRatio;
                    int cropWidth = Math.min(width, (int) Math.round(height * ratio));
                    int cropHeight = Math.min(height, (int) Math.round(width / ratio));
                    cropWidth = Math.max(2, cropWidth & ~1);
                    cropHeight = Math.max(2, cropHeight & ~1);
                    Bitmap cropped = Bitmap.createBitmap(original, (width - cropWidth) / 2,
                        (height - cropHeight) / 2, cropWidth, cropHeight);
                    if (cropped != original) original.recycle();
                    original = cropped;
                }
                if (lut != null) {
                    if (!original.isMutable()) {
                        Bitmap mutable = original.copy(Bitmap.Config.ARGB_8888, true);
                        if (mutable == null) throw new java.io.IOException("Filter bitmap unavailable");
                        original.recycle();
                        original = mutable;
                    }
                    applyPhotoLut(original, lut);
                    Log.i(TAG, "Applied PHOTO LUT " + filter);
                }
                rendered = applyWatermarkIfEnabled(original, metadata);
                try (OutputStream os = cr.openOutputStream(uri, "wt")) {
                    if (os == null || !rendered.compress(Bitmap.CompressFormat.JPEG, 100, os)) {
                        throw new java.io.IOException("Processed JPEG output unavailable");
                    }
                }
                copyExifToUri(cr, uri, jpeg, true);
                dimensions = new Size(rendered.getWidth(), rendered.getHeight());
            }
            if (isLivePhotoActive() && !fullResolution) {
                MarbleLivePhoto.appendMotionPhotoToUri(app, cr, uri);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            Log.i(TAG, "Saved " + name + " " + dimensions + " uri=" + uri);
            refreshThumbnail(uri, mimeType);
        } catch (Exception e) {
            Log.e(TAG, "Photo save failed", e);
            cr.delete(uri, null, null);
        } finally {
            if (rendered != null && rendered != original) rendered.recycle();
            if (original != null) original.recycle();
        }
    }

    private static boolean writeHighResolutionWatermark(ContentResolver resolver, Uri uri, byte[] jpeg) {
        String setting = getOplusPrefByField("k2", "pref_hasselblad_watermark_function_key", "off");
        if (!"on".equalsIgnoreCase(setting)) return false;

        Bitmap bitmap = null;
        try {
            ExifInterface source = new ExifInterface(new java.io.ByteArrayInputStream(jpeg));
            int orientation = source.getAttributeInt(ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inMutable = true;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
            if (bitmap == null) return false;
            android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            int shortEdge = Math.min(width, height);
            if (orientation == ExifInterface.ORIENTATION_ROTATE_90) {
                canvas.translate(0, height);
                canvas.rotate(-90);
                height = width;
            } else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) {
                canvas.translate(width, 0);
                canvas.rotate(90);
                height = width;
            } else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) {
                canvas.translate(width, height);
                canvas.rotate(180);
            }
            android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            paint.setColor(0xffffffff);
            paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            paint.setTextSize(shortEdge * 0.033f);
            paint.setShadowLayer(shortEdge * 0.002f, 0, 4, 0xe0000000);
            canvas.drawText("Hasselblad", shortEdge * 0.045f,
                height - shortEdge * 0.045f, paint);

            try (OutputStream out = resolver.openOutputStream(uri, "wt")) {
                if (out == null || !bitmap.compress(Bitmap.CompressFormat.JPEG, 100, out)) return false;
            }
            copyExifToUri(resolver, uri, jpeg, false);
            Log.i(TAG, "Applied 24-bit ARGB_8888 Hasselblad watermark (q100) to HI-RES JPEG");
            return true;
        } catch (Exception | OutOfMemoryError error) {
            Log.w(TAG, "HI-RES watermark could not be applied", error);
            return false;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private static void startRepeatingPreview(CameraDevice dev, CameraCaptureSession session, Surface prevSurf) {
        startRepeatingPreview(dev, session, prevSurf, null);
    }

    public static void addAboutTelegramPreference(Object screenObj, Object openSourcePrefObj) {
        if (screenObj == null || openSourcePrefObj == null) return;
        try {
            ClassLoader cl = screenObj.getClass().getClassLoader();
            Class<?> prefClass = Class.forName("androidx.preference.Preference", false, cl);
            Object existing = screenObj.getClass().getMethod("j0", CharSequence.class)
                .invoke(screenObj, "pref_twinity_updates");
            if (existing != null) return;
            final Context ctx = (Context) getField(openSourcePrefObj, "a");
            if (ctx == null) return;
            Object pref;
            try {
                pref = openSourcePrefObj.getClass().getConstructor(Context.class).newInstance(ctx);
            } catch (NoSuchMethodException e) {
                pref = openSourcePrefObj.getClass()
                    .getConstructor(Context.class, android.util.AttributeSet.class)
                    .newInstance(ctx, null);
            }
            prefClass.getMethod("Y", String.class).invoke(pref, "pref_twinity_updates");
            prefClass.getMethod("c0", CharSequence.class).invoke(pref, "Twinity Updates");
            prefClass.getMethod("a0", CharSequence.class).invoke(pref, "https://t.me/trinonityupdates");
            setField(pref, "g", Integer.valueOf(10000));
            Class<?> listenerIface = Class.forName(
                "androidx.preference.Preference$d", false, cl);
            Object listener = java.lang.reflect.Proxy.newProxyInstance(
                cl,
                new Class<?>[] { listenerIface },
                (proxy, method, args) -> {
                    if ("r".equals(method.getName())) {
                        try {
                            android.content.Intent intent = new android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                Uri.parse("https://t.me/trinonityupdates"));
                            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                            ctx.startActivity(intent);
                        } catch (Throwable t) {
                            Log.w(TAG, "Failed to open Twinity Updates URL", t);
                        }
                        return Boolean.TRUE;
                    }
                    return null;
                });
            setField(pref, "f", listener);
            screenObj.getClass().getMethod("i0", prefClass).invoke(screenObj, pref);
        } catch (Throwable t) {
            Log.w(TAG, "addAboutTelegramPreference failed", t);
        }
    }

    public static void applyAboutBranding(android.widget.TextView tv, String versionText) {
        if (tv == null) return;
        String text = versionText == null ? "" : versionText;
        if (!text.contains("Ported by Twinity")) {
            text = text.isEmpty() ? "Ported by Twinity" : text + "\nPorted by Twinity";
        }
        tv.setSingleLine(false);
        tv.setMaxLines(4);
        tv.setText(text);
    }

    private static void applyOpticalStabilization(CaptureRequest.Builder b, CameraCharacteristics cc) {
        if (b == null || cc == null) return;
        int[] oisModes = cc.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        boolean hwOisAvail = oisModes != null && Arrays.stream(oisModes)
            .anyMatch(m -> m == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        if (hwOisAvail) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        }
        int[] oisDataModes = cc.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES);
        if (oisDataModes != null && Arrays.stream(oisDataModes)
                .anyMatch(m -> m == CaptureRequest.STATISTICS_OIS_DATA_MODE_ON)) {
            b.set(CaptureRequest.STATISTICS_OIS_DATA_MODE,
                CaptureRequest.STATISTICS_OIS_DATA_MODE_ON);
        }
    }

    private static volatile Object sHistogramManager;
    private static volatile long sLastHistogramAt;

    public static void setHistogramManager(Object mgr) {
        sHistogramManager = mgr;
    }

    static boolean needsHistogramFrame() {
        if (!sProMode || sSwitching) return false;
        Object mgr = sHistogramManager;
        if (mgr == null) return false;
        long now = SystemClock.uptimeMillis();
        if (now - sLastHistogramAt < 180L) return false;
        try {
            boolean active = (Boolean.TRUE.equals(getField(mgr, "j"))
                    || Boolean.TRUE.equals(getField(mgr, "k")))
                && !Boolean.TRUE.equals(getField(mgr, "B"))
                && (getField(mgr, "p") != null || getField(mgr, "q") != null);
            if (!active) return false;
            sLastHistogramAt = now;
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void onHistogramBitmap(android.graphics.Bitmap bmp) {
        Object mgr = sHistogramManager;
        if (mgr == null || bmp == null) return;
        dispatchHistogramBitmap(mgr, bmp);
    }

    private static void dispatchHistogramBitmap(Object mgr, android.graphics.Bitmap bmp) {
        try {
            Object handler = getField(mgr, "u");
            if (!(handler instanceof Handler)) {
                HandlerThread ht = new HandlerThread("HistogramProcessor", 10);
                ht.start();
                Handler h = new Handler(ht.getLooper());
                setField(mgr, "t", ht);
                setField(mgr, "u", h);
                handler = h;
            }
            if (getField(mgr, "v") == null) {
                try {
                    java.lang.reflect.Constructor<?> yc = Class.forName("com.oplus.camera.util.YuvUtil").getDeclaredConstructor();
                    yc.setAccessible(true);
                    setField(mgr, "v", yc.newInstance());
                } catch (Throwable ignored) {}
            }
            Class<?> d0Cls = Class.forName("tf.d0");
            Runnable r = (Runnable) d0Cls.getConstructor(mgr.getClass(), android.graphics.Bitmap.class, boolean.class)
                .newInstance(mgr, bmp, Boolean.FALSE);
            ((Handler) handler).removeCallbacksAndMessages(null);
            ((Handler) handler).post(r);
        } catch (Throwable t) {
            Log.w(TAG, "dispatchHistogramBitmap failed", t);
        }
    }

    public static int getFilterThumbnailRotation(int displayRot) {
        ensureOrientationListener();
        int deg = sOrientationReceived ? ((sDeviceOrientation + 45) / 90 * 90) % 360 : (displayRot * 90) % 360;
        return (4 - (deg / 90)) & 3;
    }

    private static android.location.Location getLocationTagIfEnabled() {
        try {
            String pref = getOplusScopedPref("pref_camera_recordlocation_key", "off");
            if (!"on".equalsIgnoreCase(pref) && !"true".equalsIgnoreCase(pref)) return null;
            Application app = getApp();
            if (app == null) return null;
            if (app.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    && app.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                return null;
            }
            android.location.LocationManager lm = (android.location.LocationManager) app.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            android.location.Location best = null;
            for (String p : new String[] {
                    android.location.LocationManager.GPS_PROVIDER,
                    android.location.LocationManager.NETWORK_PROVIDER,
                    android.location.LocationManager.PASSIVE_PROVIDER}) {
                try {
                    android.location.Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) {
                        best = l;
                    }
                } catch (Throwable ignored) {}
            }
            return best;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void startRepeatingPreview(CameraDevice dev, CameraCaptureSession session, Surface prevSurf,
                                              CameraCaptureSession.CaptureCallback callback) {
        try {
            syncFlashForPreview(dev.getId(), sCameraMode);
            CaptureRequest.Builder pb = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            pb.addTarget(prevSurf);
            pb.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            pb.set(CaptureRequest.CONTROL_AF_MODE, isVideoMode(sCameraMode)
                ? CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            pb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            pb.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            CameraManager manager = getCameraManager();
            if (manager != null) {
                CameraCharacteristics cc = manager.getCameraCharacteristics(dev.getId());
                applyOpticalStabilization(pb, cc);
                if (isVideoMode(sCameraMode)) {
                    int[] stabModes = cc.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
                    boolean hwEisAvail = stabModes != null && Arrays.stream(stabModes)
                        .anyMatch(m -> m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                    if (hwEisAvail) {
                        boolean wantEis = Boolean.TRUE.equals(sVideoSuperEis) && !"1".equals(dev.getId());
                        pb.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                            wantEis ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                    : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                    }
                }
            }
            applyZoom(pb);
            session.setRepeatingRequest(pb.build(), callback != null ? callback : (sProMode ? sProMetering : null), sBgHandler);
            Log.i(TAG, "repeating preview started camId=" + sCurrentCamId + " zoom=" + sZoomRatio);
        } catch (Throwable t) {
            Log.e(TAG, "startRepeatingPreview failed", t);
        }
    }

    private static void captureAfterPreviewSettles(CameraDevice device, CameraCaptureSession session,
                                                   Surface preview, int orientation) {
        // Both the result callback and the deadline run on sBgHandler.
        class PendingCapture implements Runnable {
            private boolean fired;

            @Override public void run() {
                if (fired) return;
                fired = true;
                sBgHandler.removeCallbacks(this);
                if (session == sCaptureSession && device == sActiveCamDevice && sCapturing) {
                    beginStillCapture(device, session, orientation);
                } else {
                    sCapturing = false;
                }
            }
        }
        PendingCapture capture = new PendingCapture();
        startRepeatingPreview(device, session, preview, new CameraCaptureSession.CaptureCallback() {
            private int frames;

            @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                                     TotalCaptureResult result) {
                if (sProMode) sProMetering.onCaptureCompleted(session, request, result);
                int minFrames = sMiviSessionOp != 0 ? 6 : 3;
                if (capture.fired || ++frames < minFrames) return;
                Integer af = result.get(TotalCaptureResult.CONTROL_AF_STATE);
                Integer ae = result.get(TotalCaptureResult.CONTROL_AE_STATE);
                boolean focusReady = af == null || af == TotalCaptureResult.CONTROL_AF_STATE_INACTIVE
                    || af == TotalCaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED
                    || af == TotalCaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED;
                boolean exposureReady = ae == null || ae == TotalCaptureResult.CONTROL_AE_STATE_CONVERGED
                    || ae == TotalCaptureResult.CONTROL_AE_STATE_LOCKED
                    || ae == TotalCaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED;
                if (focusReady && exposureReady) capture.run();
            }
        });
        sBgHandler.postDelayed(capture, 900L);
    }

    private static void syncProRawPref() {
        String rawPref = null;
        try {
            Class<?> dmCls = Class.forName("com.oplus.camera.data.DataManager");
            Object dm = dmCls.getMethod("getInstance").invoke(null);
            Class<?> dkCls = Class.forName("com.oplus.camera.data.DataKey");
            Method getM = dmCls.getMethod("b", dkCls, Object.class);
            Class<?> eCls = Class.forName("v9.e");
            Object keyY = eCls.getField("y").get(null);
            Object valY = keyY != null ? getM.invoke(dm, keyY, "off") : null;
            if (valY != null) rawPref = String.valueOf(valY);
            if (rawPref == null || "off".equalsIgnoreCase(rawPref)) {
                Object keyZ = eCls.getField("z").get(null);
                Object valZ = keyZ != null ? getM.invoke(dm, keyZ, "off") : null;
                if (valZ != null && !"off".equalsIgnoreCase(String.valueOf(valZ))) {
                    rawPref = String.valueOf(valZ);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncProRawPref via v9.e failed", t);
        }
        if (rawPref == null) {
            rawPref = getOplusScopedPref("pref_raw_control_key", "off");
        }
        sProRawEnabled = rawPref != null
            && !"off".equalsIgnoreCase(rawPref)
            && !"0".equals(rawPref)
            && !"false".equalsIgnoreCase(rawPref)
            && !"jpg".equalsIgnoreCase(rawPref)
            && !rawPref.isEmpty();
        Log.i(TAG, "syncProRawPref rawPref=" + rawPref + " -> enabled=" + sProRawEnabled);
    }

    private static boolean shouldUseProRaw(String camId) {
        if (!"professional".equals(sCameraMode)) return false;
        syncProRawPref();
        if (!sProRawEnabled) return false;
        return pickBestRawSize(camId) != null;
    }

    private static Size pickBestRawSize(String camId) {
        try {
            CameraManager cm = getCameraManager();
            if (cm == null || camId == null) return null;
            CameraCharacteristics cc = cm.getCameraCharacteristics(camId);
            int[] caps = cc.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
            boolean hasRawCap = false;
            if (caps != null) {
                for (int cap : caps) {
                    if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) {
                        hasRawCap = true;
                        break;
                    }
                }
            }
            if (!hasRawCap) return null;
            StreamConfigurationMap map = cc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) return null;
            Size[] sizes = map.getOutputSizes(ImageFormat.RAW_SENSOR);
            if (sizes == null || sizes.length == 0) return null;
            Size best = null;
            long bestArea = 0;
            for (Size sz : sizes) {
                long area = (long) sz.getWidth() * sz.getHeight();
                if (area > bestArea) {
                    bestArea = area;
                    best = sz;
                }
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    private static ImageReader ensureRawReader(String camId) {
        Size best = pickBestRawSize(camId);
        if (best == null) return null;
        if (sRawReader != null && camId.equals(sRawReaderCamId)
                && sRawReader.getWidth() == best.getWidth()
                && sRawReader.getHeight() == best.getHeight()) {
            return sRawReader;
        }
        if (sRawReader != null) {
            try { sRawReader.close(); } catch (Throwable ignored) {}
            sRawReader = null;
            sRawReaderCamId = null;
        }
        ImageReader reader = ImageReader.newInstance(best.getWidth(), best.getHeight(), ImageFormat.RAW_SENSOR, 2);
        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override public void onImageAvailable(ImageReader r) {
                Image img = null;
                try {
                    img = r.acquireLatestImage();
                } catch (Throwable t) {
                    Log.w(TAG, "acquireLatestImage(RAW) failed", t);
                    return;
                }
                if (img == null) return;
                synchronized (sRawLock) {
                    if (!sRawCapturePending) {
                        try { img.close(); } catch (Throwable ignored) {}
                        return;
                    }
                    if (sPendingRawImage != null) {
                        try { sPendingRawImage.close(); } catch (Throwable ignored) {}
                    }
                    sPendingRawImage = img;
                    maybeSavePendingRawLocked();
                }
            }
        }, sBgHandler);
        sRawReader = reader;
        sRawReaderCamId = camId;
        Log.i(TAG, "Created RAW_SENSOR reader camId=" + camId + " size=" + best.getWidth() + "x" + best.getHeight());
        return reader;
    }

    private static void onRawCaptureResult(String camId, TotalCaptureResult result, int orientation) {
        if (result == null) return;
        CameraCharacteristics cc = null;
        try {
            CameraManager cm = getCameraManager();
            if (cm != null && camId != null) cc = cm.getCameraCharacteristics(camId);
        } catch (Throwable ignored) {}
        if (cc == null) return;
        synchronized (sRawLock) {
            if (!sRawCapturePending) return;
            sPendingRawResult = result;
            sPendingRawChars = cc;
            sPendingRawOrientation = orientation;
            maybeSavePendingRawLocked();
        }
    }

    private static int degreesToExifOrientation(int degrees) {
        switch (((degrees % 360) + 360) % 360) {
            case 90: return android.media.ExifInterface.ORIENTATION_ROTATE_90;
            case 180: return android.media.ExifInterface.ORIENTATION_ROTATE_180;
            case 270: return android.media.ExifInterface.ORIENTATION_ROTATE_270;
            default: return android.media.ExifInterface.ORIENTATION_NORMAL;
        }
    }

    private static void maybeSavePendingRawLocked() {
        if (sPendingRawImage == null || sPendingRawResult == null || sPendingRawChars == null) return;
        final Image rawImg = sPendingRawImage;
        final TotalCaptureResult rawRes = sPendingRawResult;
        final CameraCharacteristics rawChars = sPendingRawChars;
        final int rawOrient = sPendingRawOrientation;
        sPendingRawImage = null;
        sPendingRawResult = null;
        sPendingRawChars = null;
        sRawCapturePending = false;

        new Thread(new Runnable() {
            @Override public void run() {
                android.hardware.camera2.DngCreator dng = null;
                try {
                    Context ctx = getApp();
                    if (ctx == null) return;
                    String ts = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
                    String name = "IMG_" + ts + ".dng";
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                    cv.put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng");
                    cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera");
                    cv.put(MediaStore.Images.Media.IS_PENDING, 1);
                    Uri uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) return;
                    dng = new android.hardware.camera2.DngCreator(rawChars, rawRes);
                    dng.setOrientation(degreesToExifOrientation(rawOrient));
                    android.location.Location loc = getLocationTagIfEnabled();
                    if (loc != null) dng.setLocation(loc);
                    try (OutputStream os = ctx.getContentResolver().openOutputStream(uri)) {
                        if (os != null) {
                            dng.writeImage(os, rawImg);
                        }
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Images.Media.IS_PENDING, 0);
                    ctx.getContentResolver().update(uri, done, null, null);
                    Log.i(TAG, "Saved Pro RAW DNG: " + name + " " + rawImg.getWidth() + "x" + rawImg.getHeight() + " uri=" + uri);
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to save Pro RAW DNG", t);
                } finally {
                    if (dng != null) {
                        try { dng.close(); } catch (Throwable ignored) {}
                    }
                    try { rawImg.close(); } catch (Throwable ignored) {}
                }
            }
        }, "MarbleDngSave").start();
    }

    private static void createStillSession(CameraDevice device, Surface preview, Surface jpeg,
                                           CameraCaptureSession.StateCallback callback)
            throws android.hardware.camera2.CameraAccessException {
        sSessionHasRaw = false;
        if (!configureNativeMfnr(device, preview, jpeg, callback)) {
            sMiviSessionOp = 0;
            boolean wantVideoEis = isVideoMode(sCameraMode)
                && Boolean.TRUE.equals(sVideoSuperEis) && !"1".equals(device.getId());
            sVideoPreviewEis = wantVideoEis;
            if (wantVideoEis) {
                try {
                    CaptureRequest.Builder params = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                    params.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                    CameraManager cm = getCameraManager();
                    if (cm != null) {
                        applyOpticalStabilization(params, cm.getCameraCharacteristics(device.getId()));
                    }
                    setVendorByte(params, "org.quic.camera.eisrealtime.EISOISMode", (byte) 1);
                    android.hardware.camera2.params.SessionConfiguration cfg =
                        new android.hardware.camera2.params.SessionConfiguration(
                            android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                            Arrays.asList(
                                new android.hardware.camera2.params.OutputConfiguration(preview),
                                new android.hardware.camera2.params.OutputConfiguration(jpeg)),
                            command -> sBgHandler.post(command),
                            callback);
                    cfg.setSessionParameters(params.build());
                    Log.i(TAG, "Configuring video preview session with EIS ON camId=" + device.getId());
                    device.createCaptureSession(cfg);
                    return;
                } catch (Throwable t) {
                    Log.w(TAG, "Video preview EIS SessionConfiguration failed, falling back", t);
                }
            }
            if (shouldUseProRaw(device.getId())) {
                ImageReader rawReader = ensureRawReader(device.getId());
                if (rawReader != null) {
                    sSessionHasRaw = true;
                    Log.i(TAG, "Configuring Pro RAW+JPEG session camId=" + device.getId());
                    device.createCaptureSession(
                        Arrays.asList(preview, jpeg, rawReader.getSurface()), callback, sBgHandler);
                    return;
                }
            }
            device.createCaptureSession(Arrays.asList(preview, jpeg), callback, sBgHandler);
        }
    }

    private static boolean configureNativeMfnr(CameraDevice device, Surface preview, Surface jpeg,
                                               CameraCaptureSession.StateCallback callback) {
        final String camId = device.getId();
        final int miviOp = targetMiviOperation(camId, sCameraMode);
        if (miviOp == 0) return false;
        try {
            CameraManager manager = getCameraManager();
            if (manager == null) return false;
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(camId);
            CaptureRequest.Builder parameters = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);

            applyMiviSessionParameters(parameters, miviOp);

            // Bind QTI session-level MFNR when exported.
            CaptureRequest.Key<int[]> enableMfnr = findMfnrKey(characteristics.getAvailableSessionKeys());
            if (enableMfnr != null) {
                boolean disableMfnr = (miviOp == MIVI_OP_SUPER_NIGHT || miviOp == MIVI_OP_BOKEH || "portrait".equals(sCameraMode));
                parameters.set(enableMfnr, new int[] {disableMfnr ? 0 : 1});
            }

            sMiviSessionOp = miviOp;
            applyXiaomiMiviRequest(parameters, camId, false, 0, false);

            Log.i(TAG, "Configuring marble Xiaomi MIVI session camId=" + camId
                + " op=0x" + Integer.toHexString(miviOp));

            android.hardware.camera2.params.SessionConfiguration configuration =
                new android.hardware.camera2.params.SessionConfiguration(
                    android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                    Arrays.asList(new android.hardware.camera2.params.OutputConfiguration(preview),
                                  new android.hardware.camera2.params.OutputConfiguration(jpeg)),
                    command -> sBgHandler.post(command),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession session) {
                            sMiviSessionOp = miviOp;
                            Log.i(TAG, "Marble Xiaomi MIVI session configured camId=" + camId
                                + " op=0x" + Integer.toHexString(miviOp));
                            callback.onConfigured(session);
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession session) {
                            sMiviSessionOp = 0;
                            Log.w(TAG, "Marble Xiaomi MIVI session rejected, retrying with default parameters");
                            try {
                                device.createCaptureSession(Arrays.asList(preview, jpeg), callback, sBgHandler);
                            } catch (Exception e) {
                                Log.w(TAG, "Default still session retry failed", e);
                                callback.onConfigureFailed(session);
                            }
                        }
                    });
            configuration.setSessionParameters(parameters.build());
            device.createCaptureSession(configuration);
            return true;
        } catch (Exception e) {
            sMiviSessionOp = 0;
            Log.w(TAG, "Marble Xiaomi MIVI session unavailable, using default still session", e);
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static CaptureRequest.Key<int[]> findMfnrKey(List<CaptureRequest.Key<?>> keys) {
        if (keys != null) {
            for (CaptureRequest.Key<?> key : keys) {
                if ("org.codeaurora.qcamera3.sessionParameters.enableMFNR".equals(key.getName())) {
                    return (CaptureRequest.Key<int[]>) key;
                }
            }
        }
        return null;
    }

    private static boolean requestStillMfnr(CaptureRequest.Builder request, String cameraId) {
        try {
            CameraManager manager = getCameraManager();
            if (manager == null) return false;
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraId);
            CaptureRequest.Key<int[]> key = findMfnrKey(characteristics.getAvailableCaptureRequestKeys());
            if (key == null) return false;
            request.set(key, new int[] {1});
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Native MFNR request unavailable", e);
            return false;
        }
    }

    private static void applyStillProcessing(CaptureRequest.Builder request, String cameraId) {
        CameraManager manager = getCameraManager();
        if (manager == null) return;
        try {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraId);
            int[] noiseModes = characteristics.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES);
            if (noiseModes != null && Arrays.stream(noiseModes)
                    .anyMatch(mode -> mode == CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)) {
                request.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
            }
            int[] edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
            if (edgeModes != null && Arrays.stream(edgeModes)
                    .anyMatch(mode -> mode == CaptureRequest.EDGE_MODE_HIGH_QUALITY)) {
                request.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY);
            }
            applyOpticalStabilization(request, characteristics);
            android.location.Location loc = getLocationTagIfEnabled();
            if (loc != null) {
                request.set(CaptureRequest.JPEG_GPS_LOCATION, loc);
            }
        } catch (Exception e) {
            Log.w(TAG, "Still processing settings unavailable for camera " + cameraId, e);
        }
    }

    private static void applyNightScene(CaptureRequest.Builder request, String cameraId) {
        try {
            CameraManager manager = getCameraManager();
            if (manager == null) return;
            int[] modes = manager.getCameraCharacteristics(cameraId)
                .get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES);
            if (modes != null && Arrays.stream(modes)
                    .anyMatch(mode -> mode == CaptureRequest.CONTROL_SCENE_MODE_NIGHT)) {
                request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE);
                request.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_NIGHT);
                Log.i(TAG, "Night scene requested camId=" + cameraId);
            }
        } catch (Exception error) {
            Log.w(TAG, "Night scene unavailable", error);
        }
    }

    private static CaptureRequest.Builder createStillRequest(CameraDevice dev, Surface jpeg, int orientation)
            throws android.hardware.camera2.CameraAccessException {
        try {
            return (CaptureRequest.Builder) Class.forName("com.oplus.ocs.camera.OcsStillRequest")
                .getMethod("create", CameraDevice.class, Surface.class, int.class)
                .invoke(null, dev, jpeg, orientation);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof android.hardware.camera2.CameraAccessException) {
                throw (android.hardware.camera2.CameraAccessException) cause;
            }
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new IllegalStateException("OCS still request failed", cause);
        } catch (ClassNotFoundException e) {
            // Earlier OCS modules still use the same local Camera2 request.
        } catch (ReflectiveOperationException | LinkageError e) {
            Log.w(TAG, "OCS still request unavailable; using local request", e);
        }
        CaptureRequest.Builder b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        b.addTarget(jpeg);
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        b.set(CaptureRequest.JPEG_ORIENTATION, orientation);
        b.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
        return b;
    }

    private static void beginStillCapture(CameraDevice device, CameraCaptureSession session, int orientation) {
        final Surface preview = sPreviewSurface;
        final int flashAeMode = sPhotoFlashAeMode;
        if (flashAeMode != CaptureRequest.CONTROL_AE_MODE_ON
                && "common".equals(sCameraMode) && !sTorchEnabled
                && preview != null && preview.isValid()) {
            try {
                CameraManager manager = getCameraManager();
                CameraCharacteristics characteristics = manager == null ? null
                    : manager.getCameraCharacteristics(device.getId());
                int[] modes = characteristics == null ? null
                    : characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
                if (characteristics != null
                        && Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))
                        && modes != null && Arrays.stream(modes)
                            .anyMatch(mode -> mode == flashAeMode)) {
                    meterStillFlash(device, session, preview, orientation, flashAeMode);
                    return;
                }
            } catch (Exception e) {
                Log.w(TAG, "Flash metering unavailable; capturing without flash", e);
                if (session == sCaptureSession) startRepeatingPreview(device, session, preview);
            }
        }
        fireStillCapture(device, session, orientation, null, CaptureRequest.CONTROL_AE_MODE_ON);
    }

    private static void meterStillFlash(CameraDevice device, CameraCaptureSession session,
                                         Surface preview, int orientation, int flashAeMode)
            throws android.hardware.camera2.CameraAccessException {
        CaptureRequest.Builder metering = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
        metering.addTarget(preview);
        metering.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        metering.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        applyZoom(metering);
        metering.set(CaptureRequest.CONTROL_AE_LOCK, false);
        metering.set(CaptureRequest.CONTROL_AE_MODE, flashAeMode);
        metering.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
        CaptureRequest trigger = metering.build();
        metering.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);

        class FlashShot extends CameraCaptureSession.CaptureCallback implements Runnable {
            private long triggerFrame = Long.MAX_VALUE;
            private boolean sawPrecapture;
            private boolean finished;

            @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                                     TotalCaptureResult result) {
                if (finished) return;
                if (request == trigger) triggerFrame = result.getFrameNumber();
                if (result.getFrameNumber() < triggerFrame) return;
                Integer state = result.get(TotalCaptureResult.CONTROL_AE_STATE);
                if (state == null) return;
                if (state == TotalCaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                    sawPrecapture = true;
                    return;
                }
                if ((sawPrecapture || result.getFrameNumber() >= triggerFrame + 3)
                        && (state == TotalCaptureResult.CONTROL_AE_STATE_CONVERGED
                            || state == TotalCaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED)) run();
            }

            @Override public void run() {
                if (finished) return;
                finished = true;
                sBgHandler.removeCallbacks(this);
                if (session == sCaptureSession && sCapturing) {
                    fireStillCapture(device, session, orientation, preview, flashAeMode);
                }
            }
        }
        FlashShot shot = new FlashShot();
        session.setRepeatingRequest(metering.build(), shot, sBgHandler);
        session.capture(trigger, shot, sBgHandler);
        sBgHandler.postDelayed(shot, 1300L);
        Log.i(TAG, "PHOTO flash precapture started camId=" + device.getId() + " ae=" + flashAeMode);
    }

    private static final class NightCaptureProgress implements Runnable {
        private static final int SHUTTER_PROGRESS = 4;
        final ImageReader reader;
        private Object controls;
        private Object idleButton;

        NightCaptureProgress(ImageReader reader, Object mode) {
            this.reader = reader;
            sNightCapture = this;
            sBgHandler.postDelayed(this, 15000L);
            sMainHandler.post(() -> show(mode));
        }

        private void show(Object mode) {
            if (sNightCapture != this || !"night".equals(sCameraMode)) return;
            Object ui = getField(mode, "N0");
            if (ui == null) return;
            try {
                controls = ui.getClass().getMethod("a4").invoke(ui);
                if (controls == null) return;
                Class<?> type = Class.forName("ya.m1");
                idleButton = controls.getClass().getMethod("Ac").invoke(controls);
                if (idleButton == null) return;
                Object progress = type.getConstructor().newInstance();
                setField(progress, "a", SHUTTER_PROGRESS);
                setField(progress, "e", "button_color_ring_theme");
                setField(progress, "j", true);
                // The OPlus ring animates over an estimate. JPEG delivery ends the busy state.
                controls.getClass().getMethod("uc", int.class).invoke(controls, 5000);
                controls.getClass().getMethod("m6", type).invoke(controls, progress);
            } catch (ReflectiveOperationException e) {
                Log.w(TAG, "Could not show native Night shutter progress", e);
            }
        }

        @Override public void run() {
            if (sNightCapture != this) return;
            sNightCapture = null;
            sCapturing = false;
            sBgHandler.removeCallbacks(this);
            sMainHandler.post(() -> {
                if (idleButton == null) return;
                try {
                    Object currentType = controls.getClass().getMethod("Ic").invoke(controls);
                    if (Integer.valueOf(SHUTTER_PROGRESS).equals(currentType)) {
                        controls.getClass().getMethod("m6", idleButton.getClass()).invoke(controls, idleButton);
                    }
                } catch (ReflectiveOperationException e) {
                    Log.w(TAG, "Could not reset native Night shutter progress", e);
                }
            });
        }
    }

    private static void fireStillCapture(CameraDevice dev, CameraCaptureSession session, int orientation,
                                         Surface flashPreview, int flashAeMode) {
        try {
            if (sSound != null) {
                try { sSound.play(MediaActionSound.SHUTTER_CLICK); } catch (Throwable ignored) {}
            }
            CaptureRequest.Builder b = createStillRequest(dev, sJpegReader.getSurface(), orientation);
            final boolean captureRaw = sSessionHasRaw && sRawReader != null
                && "professional".equals(sCameraMode) && sProRawEnabled;
            if (captureRaw) {
                synchronized (sRawLock) {
                    if (sPendingRawImage != null) {
                        try { sPendingRawImage.close(); } catch (Throwable ignored) {}
                        sPendingRawImage = null;
                    }
                    sPendingRawResult = null;
                    sPendingRawChars = null;
                    sRawCapturePending = true;
                }
                b.addTarget(sRawReader.getSurface());
            }
            applyStillProcessing(b, dev.getId());
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 100);
            applyZoom(b, true);
            boolean nightMode = "night".equals(sCameraMode);
            if (nightMode && sMiviSessionOp != MIVI_OP_SUPER_NIGHT) applyNightScene(b, dev.getId());
            if (flashPreview != null) {
                b.set(CaptureRequest.CONTROL_AE_MODE, flashAeMode);
                b.set(CaptureRequest.CONTROL_AE_LOCK, false);
            }
            boolean flashFiring = flashPreview != null || sTorchEnabled;
            if (nightMode && !flashFiring) b.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
            if (sMiviSessionOp != 0) {
                if (sMiviSessionOp == MIVI_OP_SUPER_NIGHT || sMiviSessionOp == MIVI_OP_BOKEH
                        || "portrait".equals(sCameraMode)) {
                    applyMiviSessionParameters(b, sMiviSessionOp);
                }
                applyXiaomiMiviRequest(b, dev.getId(), true, orientation, flashFiring);
            }
            final boolean mfnrRequested = ("common".equals(sCameraMode)
                    || (nightMode && sMiviSessionOp != MIVI_OP_SUPER_NIGHT))
                && ("0".equals(dev.getId()) || "1".equals(dev.getId())) && !flashFiring && requestStillMfnr(b, dev.getId());
            final int activeMiviOp = sMiviSessionOp;
            final NightCaptureProgress nightCapture = nightMode
                ? new NightCaptureProgress(sJpegReader, sLastShutterMode) : null;
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request,
                                                      android.hardware.camera2.CaptureFailure failure) {
                    if (captureRaw) {
                        synchronized (sRawLock) { sRawCapturePending = false; }
                    }
                    if (nightCapture != null) nightCapture.run();
                    else sCapturing = false;
                    notifyIntervalShotFinished(false);
                    Log.w(TAG, "Still capture failed: " + failure.getReason());
                    if (flashPreview != null && session == sCaptureSession) {
                        startRepeatingPreview(dev, session, flashPreview);
                    }
                }

                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
                    if (captureRaw) {
                        onRawCaptureResult(dev.getId(), res, orientation);
                    }
                    try {
                        if (res != null) {
                            Integer iso = res.get(TotalCaptureResult.SENSOR_SENSITIVITY);
                            if (iso != null) sLastIso = iso;
                            Long exp = res.get(TotalCaptureResult.SENSOR_EXPOSURE_TIME);
                            if (exp != null) sLastExposureNs = exp;
                            Float ap = res.get(TotalCaptureResult.LENS_APERTURE);
                            if (ap != null) sLastAperture = ap;
                        }
                    } catch (Throwable ignored) {}
                    String oisDebug = "";
                    try {
                        android.hardware.camera2.params.OisSample[] samples =
                            res.get(TotalCaptureResult.STATISTICS_OIS_SAMPLES);
                        Integer hallX = res.get(new CaptureResult.Key<>("xiaomi.OIS.debug.readHallX", Integer.class));
                        Integer hallY = res.get(new CaptureResult.Key<>("xiaomi.OIS.debug.readHallY", Integer.class));
                        Integer gyroX = res.get(new CaptureResult.Key<>("xiaomi.OIS.debug.gyroDataX", Integer.class));
                        Integer gyroY = res.get(new CaptureResult.Key<>("xiaomi.OIS.debug.gyroDataY", Integer.class));
                        Integer oisSup = res.get(new CaptureResult.Key<>("com.xiaomi.EISSensorMeta.isOisSupported", Integer.class));
                        String lastSample = (samples != null && samples.length > 0)
                            ? String.format(java.util.Locale.US, "(%.2f,%.2f)", samples[samples.length - 1].getXshift(), samples[samples.length - 1].getYshift())
                            : "none";
                        oisDebug = " oisSup=" + oisSup + " hall=(" + hallX + "," + hallY + ") gyro=(" + gyroX + "," + gyroY + ") samples=" + (samples != null ? samples.length : 0) + ":" + lastSample;
                    } catch (Throwable ignored) {}
                    Log.i(TAG, "still capture completed camId=" + sCurrentCamId + " iso=" + sLastIso + " exp=" + sLastExposureNs
                        + " nr=" + res.get(TotalCaptureResult.NOISE_REDUCTION_MODE)
                        + " edge=" + res.get(TotalCaptureResult.EDGE_MODE)
                        + " af=" + res.get(TotalCaptureResult.CONTROL_AF_STATE)
                        + " ois=" + res.get(TotalCaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
                        + oisDebug
                        + " flash=" + res.get(TotalCaptureResult.FLASH_STATE)
                        + " mfnrRequested=" + mfnrRequested
                        + " miviOp=0x" + Integer.toHexString(activeMiviOp));
                    if (flashPreview != null && session == sCaptureSession) {
                        startRepeatingPreview(dev, session, flashPreview);
                    }
                    if (nightCapture == null) sCapturing = false;
                }

                @Override public void onCaptureBufferLost(CameraCaptureSession session, CaptureRequest request,
                                                          Surface target, long frameNumber) {
                    if (nightCapture != null) nightCapture.run();
                }
            }, sBgHandler);
        } catch (IllegalStateException ise) {
            if (sNightCapture != null) sNightCapture.run();
            Log.w(TAG, "fireStillCapture session closed, recreating", ise);
            sCaptureSession = null;
            sLastCamDevice = null;
            sCapturing = false;
            snap(sCaptureFilter, sCaptureAspectRatio);
        } catch (Throwable t) {
            Log.e(TAG, "fireStillCapture failed", t);
            if (sNightCapture != null) sNightCapture.run();
            sCapturing = false;
            notifyIntervalShotFinished(false);
            if (flashPreview != null && session == sCaptureSession) {
                startRepeatingPreview(dev, session, flashPreview);
            }
        }
    }

    /**
     * Called directly from OPlus Camera's native ZoomUIManager.p(FFZZZZ)V!
     * Maps < 0.95x to Ultrawide (id=2) and >= 0.95x to Main (id=0) with smooth zoom.
     */
    public static synchronized void onNativeZoomChanged(float zoom) {
        if ("macro".equals(sCameraMode) || "highPixel".equals(sCameraMode)) return;
        if (sSwitching || sCapturing || sVideoBusy) return;

        if ("1".equals(sCurrentCamId)) {
            if (!sRecording) return;
            float frontZoom = Math.max(1.0f, Math.min(zoom, 2.0f));
            if (Math.abs(frontZoom - sZoomRatio) < 0.005f) return;
            sZoomRatio = frontZoom;
            ensureBg();
            sBgHandler.removeCallbacks(sZoomApplyRunnable);
            sBgHandler.post(sZoomApplyRunnable);
            return;
        }

        if (sRecording) {
            // Smooth continuous zoom on the active recording lens without interrupting MediaRecorder
            float recZoom;
            if ("2".equals(sCurrentCamId)) {
                recZoom = Math.max(1.0f, Math.min(zoom / 0.6f, 4.0f));
            } else {
                recZoom = Math.max(1.0f, Math.min(zoom, 10.0f));
            }
            if (Math.abs(recZoom - sZoomRatio) < 0.005f) return;
            sZoomRatio = recZoom;
            ensureBg();
            sBgHandler.removeCallbacks(sZoomApplyRunnable);
            sBgHandler.post(sZoomApplyRunnable);
            return;
        }

        Log.i(TAG, "onNativeZoomChanged zoom=" + zoom + " curCam=" + sCurrentCamId);
        String targetCam = (zoom < 0.95f) ? "2" : "0";
        float targetZoom = (zoom < 0.95f) ? 1.0f : Math.max(1.0f, Math.min(zoom, 10.0f));

        if (targetCam.equals(sCurrentCamId)) {
            if (Math.abs(targetZoom - sZoomRatio) < 0.02f) return;
            sZoomRatio = targetZoom;
            ensureBg();
            sBgHandler.removeCallbacks(sZoomApplyRunnable);
            sBgHandler.post(sZoomApplyRunnable);
            return;
        }

        sLastRearCamId = targetCam;
        sZoomRatio = targetZoom;
        openCameraId(targetCam, null);
    }

    private static void openCameraId(final String nextId, final String toastMsg) {
        openCameraId(nextId, toastMsg, null);
    }

    private static void openCameraId(final String nextId, final String toastMsg, final Surface explicitSurface) {
        ensureBg();
        Surface surf = (explicitSurface != null && explicitSurface.isValid()) ? explicitSurface : sPreviewSurface;
        if (surf == null || !surf.isValid()) {
            surf = getLiveSurface();
            if (surf != null && surf.isValid()) {
                sPreviewSurface = surf;
            }
        } else {
            sPreviewSurface = surf;
        }
        final Surface prevSurf = surf;
        if (prevSurf == null || !prevSurf.isValid()) {
            Log.e(TAG, "openCameraId: preview surface not ready surf=" + prevSurf);
            return;
        }
        final CameraManager cm = getCameraManager();
        if (cm == null) {
            Log.e(TAG, "openCameraId: CameraManager is null");
            return;
        }
        sSwitching = true;
        final long myToken = sOpenToken.incrementAndGet();
        final Object myOcs = sOcsDevice;

        sBgHandler.post(new Runnable() {
            @Override public void run() {
                if (myToken != sOpenToken.get() || sOcsDevice != myOcs || !prevSurf.isValid()) {
                    Log.i(TAG, "openCameraId: skipping stale open camId=" + nextId);
                    if (myToken == sOpenToken.get()) sSwitching = false;
                    return;
                }
                try {
                    if (sCaptureSession != null) {
                        try { sCaptureSession.close(); } catch (Throwable ignored) {}
                        sCaptureSession = null;
                    }
                    sActivePreviewSize = null;
                    sMiviSessionOp = 0;
                    sLastCamDevice = null;
                    sWarmPreviewToken = null;
                    sPendingWarmPreviewSize = null;
                    sWarmSessionPending = false;
                    sSnapWhenWarmReady = false;

                    Object ocs = sOcsDevice;
                    CameraDevice ocsDev = (CameraDevice) getField(ocs, "mCameraDevice");
                    if (sActiveCamDevice != null) {
                        try { sActiveCamDevice.close(); } catch (Throwable ignored) {}
                    }
                    if (ocsDev != null && ocsDev != sActiveCamDevice) {
                        try { ocsDev.close(); } catch (Throwable ignored) {}
                    }
                    sActiveCamDevice = null;

                    if (sJpegReader != null) {
                        try { sJpegReader.close(); } catch (Throwable ignored) {}
                        sJpegReader = null;
                        sJpegReaderCamId = null;
                    }

                    Log.i(TAG, "openCameraId: opening camId=" + nextId);
                    cm.openCamera(nextId, new CameraDevice.StateCallback() {
                        @Override public void onOpened(final CameraDevice dev) {
                            if (myToken != sOpenToken.get() || sOcsDevice != myOcs || !prevSurf.isValid()) {
                                Log.i(TAG, "openCameraId: closing stale opened camId=" + nextId);
                                try { dev.close(); } catch (Throwable ignored) {}
                                if (myToken == sOpenToken.get()) sSwitching = false;
                                return;
                            }
                            Log.i(TAG, "openCameraId: opened camId=" + nextId + " dev=" + dev);
                            sActiveCamDevice = dev;
                            sCurrentCamId = nextId;
                            if (sOcsDevice != null) {
                                setField(sOcsDevice, "mCameraDevice", dev);
                            }
                            // On resume the UI can replace its SurfaceTexture while Camera2 opens.
                            Surface latest = ("portrait".equals(sCameraMode) || isVideoMode(sCameraMode))
                                ? getLiveSurface() : null;
                            final Surface sessionPreview = latest != null ? latest : prevSurf;
                            sPreviewSurface = sessionPreview;
                            ensureJpegReader(nextId);
                            try {
                                final Size desiredPreview = pickPreviewSize(nextId, sCameraMode);
                                applyLiveSurfaceBufferSize(desiredPreview);
                                createStillSession(dev, sessionPreview, sJpegReader.getSurface(),
                                    new CameraCaptureSession.StateCallback() {
                                        @Override public void onConfigured(CameraCaptureSession session) {
                                            if (myToken != sOpenToken.get() || sOcsDevice != myOcs) {
                                                Log.i(TAG, "openCameraId: closing stale session camId=" + nextId);
                                                try { session.close(); } catch (Throwable ignored) {}
                                                try { dev.close(); } catch (Throwable ignored) {}
                                                if (myToken == sOpenToken.get()) sSwitching = false;
                                                return;
                                            }
                                            Log.i(TAG, "openCameraId: session configured camId=" + nextId);
                                            sLastCamDevice = dev;
                                            sSessionPreviewSurface = sessionPreview;
                                            sCaptureSession = session;
                                            sActivePreviewSize = desiredPreview;
                                            if (sOcsDevice != null) {
                                                setField(sOcsDevice, "mSession", session);
                                                if (!Boolean.TRUE.equals(getField(sOcsDevice, "mConfiguredCallbackSent"))) {
                                                    setField(sOcsDevice, "mConfiguredCallbackSent", Boolean.TRUE);
                                                    postOcsStateCallback(sOcsDevice, "onSessionConfigured");
                                                }
                                                postOcsStateCallback(sOcsDevice, "onActive");
                                                setField(sOcsDevice, "mFirstFrame", Boolean.FALSE);
                                            }
                                            final Object ocsForReady = sOcsDevice;
                                            startRepeatingPreview(dev, session, sessionPreview,
                                                new CameraCaptureSession.CaptureCallback() {
                                                    private boolean notifiedReady;
                                                    @Override public void onCaptureCompleted(
                                                            CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
                                                        if (sProMode) sProMetering.onCaptureCompleted(s, r, res);
                                                        if (!notifiedReady && s == sCaptureSession) {
                                                            notifiedReady = true;
                                                            if (ocsForReady != null
                                                                    && !Boolean.TRUE.equals(getField(ocsForReady, "mFirstFrame"))) {
                                                                setField(ocsForReady, "mFirstFrame", Boolean.TRUE);
                                                                postOcsStateCallback(ocsForReady, "onReady");
                                                            }
                                                            dismissBlur();
                                                            finishDirectPreviewTransition(s);
                                                        }
                                                    }
                                                });
                                            sSwitching = false;
                                            dismissBlur();
                                            if (toastMsg != null) showToast(toastMsg);
                                            Surface pending = sPendingReadySurface;
                                            sPendingReadySurface = null;
                                            if (pending != null && pending != sessionPreview && pending.isValid() && sOcsDevice != null) {
                                                sMainHandler.post(() -> onDeviceReady(sOcsDevice, pending));
                                            }
                                        }
                                        @Override public void onConfigureFailed(CameraCaptureSession session) {
                                            Log.e(TAG, "openCameraId: session configure failed camId=" + nextId);
                                            sSwitching = false;
                                            Surface pending = sPendingReadySurface;
                                            sPendingReadySurface = null;
                                            if (pending != null && pending.isValid() && sOcsDevice != null) {
                                                sMainHandler.post(() -> onDeviceReady(sOcsDevice, pending));
                                            }
                                        }
                                    });
                            } catch (Throwable t) {
                                Log.e(TAG, "openCameraId: createCaptureSession failed", t);
                                sSwitching = false;
                            }
                        }
                        @Override public void onDisconnected(CameraDevice dev) {
                            Log.w(TAG, "openCameraId: disconnected camId=" + nextId);
                            try { dev.close(); } catch (Throwable ignored) {}
                            if (sActiveCamDevice == dev) sActiveCamDevice = null;
                            sSwitching = false;
                            sPendingReadySurface = null;
                        }
                        @Override public void onError(CameraDevice dev, int error) {
                            Log.e(TAG, "openCameraId: error=" + error + " camId=" + nextId);
                            try { dev.close(); } catch (Throwable ignored) {}
                            if (sActiveCamDevice == dev) sActiveCamDevice = null;
                            sSwitching = false;
                            sPendingReadySurface = null;
                        }
                    }, sBgHandler);
                } catch (Throwable t) {
                    Log.e(TAG, "openCameraId failed", t);
                    sSwitching = false;
                    sPendingReadySurface = null;
                }
            }
        });
    }

    private static int findDisplayedVideoFps(View view) {
        if (!view.isShown()) return 0;
        if (view.getId() == 0x7f0907ed && view instanceof android.widget.TextView) {
            String text = ((android.widget.TextView) view).getText().toString().replaceAll("\\s+", "");
            if (text.matches("(?:720[pP]?|1080[pP]?|4[kK])[^0-9]+60(?:fps)?")) return 60;
            if (text.matches("(?:720[pP]?|1080[pP]?|4[kK])[^0-9]+30(?:fps)?")) return 30;
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                int fps = findDisplayedVideoFps(group.getChildAt(i));
                if (fps != 0) return fps;
            }
        }
        return 0;
    }

    private static void readNativeVideoFps(Object mode) {
        Object activity = getField(mode, "O0");
        if (!(activity instanceof Activity)) {
            activity = getField(getField(sNativeCameraUI, "f"), "Q");
        }
        if (activity instanceof Activity) {
            int displayed = findDisplayedVideoFps(((Activity) activity).getWindow().getDecorView());
            if (displayed != 0) {
                sVideoFpsPref = displayed;
                Log.i(TAG, "Native Video control selected " + displayed + " fps");
                return;
            }
        }
        try {
            // FPSPresenter reads this mode-scoped DataKey through sd.b.j.
            Class<?> settings = Class.forName("sd.b");
            Object value = settings.getMethod("j", String.class).invoke(null, sCameraMode);
            if (value instanceof Integer) {
                int fps = (Integer) value;
                if (fps == 30 || fps == 60) {
                    sVideoFpsPref = fps;
                    Log.i(TAG, "Native mode-scoped Video FPS: " + fps);
                }
            }
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Unable to read native Video FPS", error);
        }
    }

    public static synchronized void toggleVideo(Object cameraUi) {
        if (cameraUi != null) {
            Object ui = getField(cameraUi, "N0");
            sNativeCameraUI = ui != null ? ui : cameraUi;
        }
        Log.i(TAG, "toggleVideo called! recording=" + sRecording + " busy=" + sVideoBusy + " camId=" + sCurrentCamId + " ui=" + sNativeCameraUI);
        if (sVideoBusy || sSwitching || sCapturing) {
            Log.w(TAG, "toggleVideo: busy");
            return;
        }
        ensureBg();
        if (sRecording) {
            stopVideoRecording();
        } else {
            if ("commonVideo".equals(sCameraMode) && cameraUi != null) {
                readNativeVideoFps(cameraUi);
                try {
                    Object size = cameraUi.getClass().getMethod("X6").invoke(cameraUi);
                    if (size instanceof String) sVideoSizePref = (String) size;
                } catch (ReflectiveOperationException error) {
                    Log.w(TAG, "Unable to read native Video resolution", error);
                }
            }
            startVideoRecording();
        }
    }

    private static MediaRecorder prepareMediaRecorder(ParcelFileDescriptor pfd, Size vSize, int fps,
                                                      boolean hevc, int orientation,
                                                      boolean timeLapse, boolean slowMotion) throws Exception {
        MediaRecorder mr = new MediaRecorder();
        if (!timeLapse && !slowMotion) mr.setAudioSource(MediaRecorder.AudioSource.MIC);
        mr.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        mr.setOutputFile(pfd.getFileDescriptor());
        int encodeFps = (timeLapse || slowMotion) ? 30 : fps;
        mr.setVideoEncodingBitRate(computeVideoBitrate(vSize, encodeFps, hevc));
        mr.setVideoFrameRate(encodeFps);
        mr.setVideoSize(vSize.getWidth(), vSize.getHeight());
        mr.setVideoEncoder(hevc && !slowMotion
            ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
        if (timeLapse) {
            mr.setCaptureRate(3.0);
        } else if (slowMotion) {
            mr.setCaptureRate(120.0);
        } else {
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            mr.setAudioChannels(2);
            mr.setAudioEncodingBitRate(192000);
            mr.setAudioSamplingRate(48000);
        }
        mr.setOrientationHint(orientation);
        mr.prepare();
        return mr;
    }

    private static void configureVideoSessionAttempt(final CameraDevice dev, final Surface prevSurf,
                                                     final Surface recSurf, final String camId,
                                                     final Size vSize, final int fps, final int miviOp,
                                                     final CameraCaptureSession.StateCallback finalCallback,
                                                     final Runnable onNeed30FpsFallback) {
        try {
            sMiviSessionOp = miviOp;
            sActiveVideoFps = fps;
            sActiveVideoSize = vSize;
            sActiveVideoEis = Boolean.TRUE.equals(sVideoSuperEis) && isVideoEisSupported(camId, vSize, fps);
            sActiveVideoHdr = (miviOp == MIVI_OP_VIDEO_HDR);
            sVideoSessionActive = true;

            CaptureRequest.Builder params = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            params.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            params.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
            params.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            params.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
            params.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new android.util.Range<>(fps, fps));
            CameraManager cm = getCameraManager();
            CameraCharacteristics cc = cm != null ? cm.getCameraCharacteristics(camId) : null;
            if (cc != null) {
                int[] stabModes = cc.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES);
                boolean hwEisAvail = stabModes != null && Arrays.stream(stabModes)
                    .anyMatch(m -> m == CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON);
                if (hwEisAvail) {
                    params.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        sActiveVideoEis ? CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                                        : CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                }
                applyOpticalStabilization(params, cc);
            }
            setVendorByte(params, "org.quic.camera.eisrealtime.EISOISMode", (byte) (sActiveVideoEis ? 1 : 0));

            if (miviOp != 0) {
                setVendorInt(params, "com.xiaomi.sessionparams.operation", miviOp);
                setVendorBytes(params, "com.xiaomi.sessionparams.clientName",
                    "com.oplus.camera\0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                setVendorByte(params, "com.xiaomi.sessionparams.cameraxConnection", (byte) 0);
                if (miviOp == MIVI_OP_VIDEO_HDR) {
                    setVendorInt(params, "com.xiaomi.sessionparams.EnableVideoHDR", 1);
                    setVendorInt(params, "org.codeaurora.qcamera3.sessionParameters.HDRVideoMode", 1);
                    setVendorInt(params, "org.codeaurora.qcamera3.sessionParameters.EnableSHDR", 1);
                    setVendorInt(params, "com.xiaomi.algo.hdrVideoMode", 1);
                }
            }
            applyZoom(params, false);

            Log.i(TAG, "Configuring marble video session camId=" + camId + " size=" + vSize
                + " fps=" + fps + " miviOp=0x" + Integer.toHexString(miviOp)
                + " eis=" + sActiveVideoEis + " hdr=" + sActiveVideoHdr);

            android.hardware.camera2.params.SessionConfiguration sessionCfg =
                new android.hardware.camera2.params.SessionConfiguration(
                    android.hardware.camera2.params.SessionConfiguration.SESSION_REGULAR,
                    Arrays.asList(
                        new android.hardware.camera2.params.OutputConfiguration(prevSurf),
                        new android.hardware.camera2.params.OutputConfiguration(recSurf)),
                    command -> sBgHandler.post(command),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession session) {
                            sMiviSessionOp = miviOp;
                            Log.i(TAG, "Marble video session configured camId=" + camId
                                + " size=" + vSize + " fps=" + fps
                                + " miviOp=0x" + Integer.toHexString(miviOp)
                                + " eis=" + sActiveVideoEis + " hdr=" + sActiveVideoHdr);
                            finalCallback.onConfigured(session);
                        }

                        @Override public void onClosed(CameraCaptureSession session) {
                            finalCallback.onClosed(session);
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession session) {
                            Log.w(TAG, "Marble video session rejected camId=" + camId
                                + " size=" + vSize + " fps=" + fps
                                + " miviOp=0x" + Integer.toHexString(miviOp));
                            if (miviOp == MIVI_OP_VIDEO_HDR || miviOp == MIVI_OP_ANTI_SHAKE) {
                                configureVideoSessionAttempt(dev, prevSurf, recSurf, camId,
                                    vSize, fps, MIVI_OP_VIDEO_NORMAL, finalCallback, onNeed30FpsFallback);
                            } else if (miviOp != 0) {
                                configureVideoSessionAttempt(dev, prevSurf, recSurf, camId,
                                    vSize, fps, 0, finalCallback, onNeed30FpsFallback);
                            } else if (fps >= 60 && onNeed30FpsFallback != null) {
                                onNeed30FpsFallback.run();
                            } else {
                                finalCallback.onConfigureFailed(session);
                            }
                        }
                    });
            sessionCfg.setSessionParameters(params.build());
            dev.createCaptureSession(sessionCfg);
        } catch (Throwable t) {
            Log.w(TAG, "configureVideoSessionAttempt failed miviOp=0x" + Integer.toHexString(miviOp), t);
            if (miviOp != 0) {
                configureVideoSessionAttempt(dev, prevSurf, recSurf, camId,
                    vSize, fps, 0, finalCallback, onNeed30FpsFallback);
            } else {
                try {
                    dev.createCaptureSession(Arrays.asList(prevSurf, recSurf), finalCallback, sBgHandler);
                } catch (Throwable inner) {
                    Log.e(TAG, "Legacy video createCaptureSession fallback failed", inner);
                    cleanupFailedVideo();
                    sVideoBusy = false;
                }
            }
        }
    }

    private static void startVideoRecording() {
        Surface surf = sPreviewSurface;
        if (surf == null || !surf.isValid()) {
            surf = getLiveSurface();
            if (surf != null && surf.isValid()) {
                sPreviewSurface = surf;
            }
        }
        final Surface prevSurf = surf;
        if (prevSurf == null || !prevSurf.isValid()) {
            Log.e(TAG, "startVideoRecording: preview surface not ready");
            return;
        }
        CameraDevice dev = sActiveCamDevice;
        if (dev == null && sOcsDevice != null) {
            dev = (CameraDevice) getField(sOcsDevice, "mCameraDevice");
            sActiveCamDevice = dev;
        }
        if (dev == null) {
            Log.e(TAG, "startVideoRecording: CameraDevice is null");
            return;
        }
        final Application app = getApp();
        if (app == null) {
            Log.e(TAG, "startVideoRecording: Application is null");
            return;
        }
        syncVideoPrefsIfUnset();
        final CameraDevice finalDev = dev;
        final String camId = sCurrentCamId != null ? sCurrentCamId : "0";
        final int orientation = getJpegOrientation(camId);
        final boolean slowMotion = "slowVideo".equals(sCameraMode);
        final boolean timeLapse = "fastVideo".equals(sCameraMode);
        final boolean normalVideo = !slowMotion && !timeLapse;
        final boolean superEis = normalVideo && Boolean.TRUE.equals(sVideoSuperEis) && !"1".equals(camId);
        final boolean hdrEnabled = normalVideo && !superEis && Boolean.TRUE.equals(sVideoHdr)
            && "0".equals(camId) && supportsMainVideoHdr();
        final boolean hevc = Boolean.TRUE.equals(sVideoHevc);
        final Size vSize = slowMotion ? new Size(1920, 1080) : pickVideoSize(camId);
        final int targetFps = normalVideo ? resolveVideoFps(camId, vSize, hdrEnabled) : 30;
        final int desiredMiviOp = normalVideo
            ? resolveVideoMiviOp(camId, vSize, targetFps, superEis, hdrEnabled) : 0;
        final android.util.Range<Integer> highSpeedFps = new android.util.Range<>(120, 120);
        sVideoBusy = true;

        sBgHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    if (slowMotion) {
                        StreamConfigurationMap map = getCameraManager().getCameraCharacteristics(finalDev.getId())
                            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                        if (map == null || !Arrays.asList(map.getHighSpeedVideoSizes()).contains(vSize)
                                || !Arrays.asList(map.getHighSpeedVideoFpsRangesFor(vSize)).contains(highSpeedFps)) {
                            showToast("Slo-mo is unavailable on this lens");
                            sVideoBusy = false;
                            return;
                        }
                    }
                    String name = "VID_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
                    cv.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
                    cv.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Camera");
                    cv.put(MediaStore.Video.Media.IS_PENDING, 1);

                    final ContentResolver cr = app.getContentResolver();
                    final Uri uri = cr.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv);
                    if (uri == null) {
                        Log.e(TAG, "startVideoRecording: MediaStore insert failed");
                        sVideoBusy = false;
                        return;
                    }
                    final ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "rw");
                    if (pfd == null) {
                        Log.e(TAG, "startVideoRecording: openFileDescriptor failed");
                        try { cr.delete(uri, null, null); } catch (Throwable ignored) {}
                        sVideoBusy = false;
                        return;
                    }

                    MediaRecorder mr = prepareMediaRecorder(pfd, vSize, targetFps, hevc, orientation, timeLapse, slowMotion);
                    final Surface recSurf = mr.getSurface();
                    sMediaRecorder = mr;
                    sRecordSurface = recSurf;
                    sVideoPfd = pfd;
                    sVideoUri = uri;
                    sVideoName = name;
                    sActiveVideoFps = targetFps;
                    sActiveVideoSize = vSize;

                    if (sCaptureSession != null) {
                        try { sCaptureSession.close(); } catch (Throwable ignored) {}
                        sCaptureSession = null;
                    }
                    sActivePreviewSize = null;
                    sMiviSessionOp = 0;

                    final CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession session) {
                                Surface activeRecSurf = sRecordSurface != null ? sRecordSurface : recSurf;
                                Log.i(TAG, "video session configured camId=" + camId + " size=" + vSize
                                    + " fps=" + sActiveVideoFps + " miviOp=0x" + Integer.toHexString(sMiviSessionOp));
                                sLastCamDevice = finalDev;
                                sCaptureSession = session;
                                if (sOcsDevice != null) {
                                    setField(sOcsDevice, "mSession", session);
                                }
                                try {
                                    CaptureRequest.Builder rb = finalDev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                                    rb.addTarget(prevSurf);
                                    rb.addTarget(activeRecSurf);
                                    rb.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                                    rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                                    rb.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                                    rb.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
                                    applyZoom(rb);
                                    if (slowMotion) {
                                        rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, highSpeedFps);
                                        android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession highSpeed =
                                            (android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession) session;
                                        highSpeed.setRepeatingBurst(highSpeed.createHighSpeedRequestList(rb.build()),
                                            null, sBgHandler);
                                    } else {
                                        session.setRepeatingRequest(rb.build(),
                                            new CameraCaptureSession.CaptureCallback() {
                                                private boolean reported;
                                                @Override public void onCaptureCompleted(CameraCaptureSession s,
                                                        CaptureRequest request, TotalCaptureResult result) {
                                                    if (reported) return;
                                                    reported = true;
                                                    Log.i(TAG, "Video HAL result fps="
                                                        + result.get(CaptureResult.CONTROL_AE_TARGET_FPS_RANGE)
                                                        + " stabilization="
                                                        + result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE));
                                                }
                                            }, sBgHandler);
                                    }
                                    if (sSound != null) {
                                        try { sSound.play(MediaActionSound.START_VIDEO_RECORDING); } catch (Throwable ignored) {}
                                    }
                                    sMediaRecorder.start();
                                    sRecording = true;
                                    sVideoBusy = false;
                                    sVideoControlsEnabled = !timeLapse && !slowMotion;
                                    showNativeRecTimer();
                                    sMainHandler.post(MarbleCaptureHelper::refreshProVideoOverlay);
                                    if (normalVideo && sVideoFpsPref == 60 && sActiveVideoFps < 60) {
                                        showToast("60 fps unavailable for this setting. Recording at 30 fps.");
                                    }
                                    Log.i(TAG, "Video recording STARTED: " + sVideoName
                                        + " size=" + vSize + " fps=" + sActiveVideoFps
                                        + " miviOp=0x" + Integer.toHexString(sMiviSessionOp)
                                        + " eis=" + sActiveVideoEis + " hdr=" + sActiveVideoHdr
                                        + " hevc=" + hevc + " timeLapse=" + timeLapse + " slowMotion=" + slowMotion);
                                } catch (Throwable t) {
                                    Log.e(TAG, "startVideoRecording: start failed", t);
                                    cleanupFailedVideo();
                                    sVideoBusy = false;
                                }
                            }
                            @Override public void onClosed(CameraCaptureSession session) {
                                if (session == sCaptureSession && sRecording && !sVideoBusy) {
                                    Log.i(TAG, "Recording session closed by camera lifecycle");
                                    sCaptureSession = null;
                                    stopVideoRecording();
                                }
                            }

                            @Override public void onConfigureFailed(CameraCaptureSession session) {
                                Log.e(TAG, "video session configure failed camId=" + camId);
                                showToast("Camera could not start this video setting");
                                cleanupFailedVideo();
                                sVideoBusy = false;
                            }
                        };
                    if (slowMotion) {
                        sVideoSessionActive = false;
                        finalDev.createConstrainedHighSpeedCaptureSession(
                            Arrays.asList(prevSurf, recSurf), callback, sBgHandler);
                    } else {
                        Runnable fallback30 = () -> {
                            Log.w(TAG, "60fps video session rejected by HAL for " + vSize + ", retrying cleanly at 30fps");
                            try {
                                if (sMediaRecorder != null) {
                                    try { sMediaRecorder.reset(); sMediaRecorder.release(); } catch (Throwable ignored) {}
                                }
                                try { sVideoPfd.close(); } catch (Throwable ignored) {}
                                ParcelFileDescriptor pfd30 = cr.openFileDescriptor(uri, "rwt");
                                if (pfd30 == null) throw new IllegalStateException("Failed to reopen video PFD for 30fps");
                                sVideoPfd = pfd30;
                                MediaRecorder mr30 = prepareMediaRecorder(pfd30, vSize, 30, hevc, orientation, false, false);
                                Surface rec30 = mr30.getSurface();
                                sMediaRecorder = mr30;
                                sRecordSurface = rec30;
                                int op30 = resolveVideoMiviOp(camId, vSize, 30, superEis, hdrEnabled);
                                configureVideoSessionAttempt(finalDev, prevSurf, rec30, camId, vSize, 30, op30, callback, null);
                            } catch (Throwable err) {
                                Log.e(TAG, "30fps video fallback failed", err);
                                cleanupFailedVideo();
                                sVideoBusy = false;
                            }
                        };
                        configureVideoSessionAttempt(finalDev, prevSurf, recSurf, camId,
                            vSize, targetFps, desiredMiviOp, callback, fallback30);
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "startVideoRecording exception", t);
                    cleanupFailedVideo();
                    sVideoBusy = false;
                }
            }
        });
    }

    private static void cleanupFailedVideo() {
        hideNativeRecTimer();
        try { if (sMediaRecorder != null) { sMediaRecorder.reset(); sMediaRecorder.release(); } } catch (Throwable ignored) {}
        sMediaRecorder = null;
        sRecordSurface = null;
        try { if (sVideoPfd != null) sVideoPfd.close(); } catch (Throwable ignored) {}
        sVideoPfd = null;
        if (sVideoUri != null) {
            try {
                Application app = getApp();
                if (app != null) app.getContentResolver().delete(sVideoUri, null, null);
            } catch (Throwable ignored) {}
            sVideoUri = null;
        }
        sRecording = false;
        sVideoSessionActive = false;
        sMiviSessionOp = 0;
        sVideoBusy = false;
        sMainHandler.post(MarbleCaptureHelper::refreshProVideoOverlay);
        requestVideoPreviewRefresh();
    }

    private static void stopVideoRecording() {
        sVideoBusy = true;
        hideNativeRecTimer();
        final CameraDevice dev = sActiveCamDevice;
        final String camId = sCurrentCamId != null ? sCurrentCamId : "0";

        sBgHandler.post(new Runnable() {
            @Override public void run() {
                String savedName = sVideoName;
                Uri savedUri = sVideoUri;
                try {
                    if (sSound != null) {
                        try { sSound.play(MediaActionSound.STOP_VIDEO_RECORDING); } catch (Throwable ignored) {}
                    }
                    if (sCaptureSession != null) {
                        try { sCaptureSession.stopRepeating(); } catch (Throwable ignored) {}
                        try { sCaptureSession.abortCaptures(); } catch (Throwable ignored) {}
                        try { sCaptureSession.close(); } catch (Throwable ignored) {}
                        sCaptureSession = null;
                    }
                    if (sMediaRecorder != null) {
                        try { sMediaRecorder.stop(); } catch (Throwable t) { Log.e(TAG, "MediaRecorder.stop error", t); }
                        try { sMediaRecorder.reset(); } catch (Throwable ignored) {}
                        try { sMediaRecorder.release(); } catch (Throwable ignored) {}
                        sMediaRecorder = null;
                    }
                    sRecordSurface = null;
                    if (sVideoPfd != null) {
                        try { sVideoPfd.close(); } catch (Throwable ignored) {}
                        sVideoPfd = null;
                    }
                    if (savedUri != null) {
                        Application app = getApp();
                        if (app != null) {
                            ContentValues done = new ContentValues();
                            done.put(MediaStore.Video.Media.IS_PENDING, 0);
                            app.getContentResolver().update(savedUri, done, null, null);
                        }
                        Log.i(TAG, "Saved Video: " + savedName + " uri=" + savedUri);
                        refreshThumbnail(savedUri, "video/mp4");
                    }
                } finally {
                    sVideoUri = null;
                    sVideoName = null;
                    sRecording = false;
                    sVideoSessionActive = false;
                    sMiviSessionOp = 0;
                    sMainHandler.post(MarbleCaptureHelper::refreshProVideoOverlay);
                }

                armPreviewTransition();
                Surface latest = getLiveSurface();
                final Surface prevSurf = latest != null ? latest : sPreviewSurface;
                Object ocs = sOcsDevice;
                if (ocs != null && getField(ocs, "mCameraDevice") != dev) {
                    sVideoBusy = false;
                    if (prevSurf != null && prevSurf.isValid()) onDeviceReady(ocs, prevSurf);
                    return;
                }
                if (dev != null && prevSurf != null && prevSurf.isValid()) {
                    sPreviewSurface = prevSurf;
                    try {
                        final Size desiredPreview = pickPreviewSize(camId, sCameraMode);
                        applyLiveSurfaceBufferSize(desiredPreview);
                        ensureJpegReader(camId);
                        createStillSession(dev, prevSurf, sJpegReader.getSurface(),
                            new CameraCaptureSession.StateCallback() {
                                @Override public void onConfigured(CameraCaptureSession session) {
                                    sLastCamDevice = dev;
                                    sCaptureSession = session;
                                    sSessionPreviewSurface = prevSurf;
                                    sActivePreviewSize = desiredPreview;
                                    if (sOcsDevice != null) {
                                        setField(sOcsDevice, "mSession", session);
                                    }
                                    startRepeatingPreview(dev, session, prevSurf,
                                        new CameraCaptureSession.CaptureCallback() {
                                            private boolean notified;
                                            @Override public void onCaptureCompleted(CameraCaptureSession active,
                                                    CaptureRequest request, TotalCaptureResult result) {
                                                if (notified || active != sCaptureSession) return;
                                                notified = true;
                                                postOcsStateCallback(sOcsDevice, "onReady");
                                                dismissBlur();
                                                finishDirectPreviewTransition(active);
                                            }
                                        });
                                    sVideoBusy = false;
                                }
                                @Override public void onClosed(CameraCaptureSession session) {
                                    recoverClosedVideoPreview(session, sOcsDevice, prevSurf);
                                }

                                @Override public void onConfigureFailed(CameraCaptureSession session) {
                                    Log.e(TAG, "restore preview after video failed");
                                    sVideoBusy = false;
                                }
                            });
                    } catch (Throwable t) {
                        Log.e(TAG, "restore preview after video exception", t);
                        sVideoBusy = false;
                    }
                } else {
                    sVideoBusy = false;
                }
            }
        });
    }

    public static synchronized void toggleCamera() {
        Log.i(TAG, "toggleCamera called! current=" + sCurrentCamId + " switching=" + sSwitching);
        if (sSwitching || sCapturing || sRecording || sVideoBusy) {
            Log.w(TAG, "toggleCamera: busy switching=" + sSwitching + " capturing=" + sCapturing + " rec=" + sRecording);
            return;
        }
        if ("1".equals(sCurrentCamId)) {
            String target;
            if ("portrait".equals(sCameraMode)) {
                target = "4";
            } else if ("macro".equals(sCameraMode)) {
                target = "3";
            } else {
                target = (sLastRearCamId != null && !"4".equals(sLastRearCamId) && !"3".equals(sLastRearCamId))
                        ? sLastRearCamId : "0";
            }
            openCameraId(target, null);
        } else {
            if (!"3".equals(sCurrentCamId) && !"4".equals(sCurrentCamId)) {
                sLastRearCamId = sCurrentCamId;
            }
            sZoomRatio = 1.0f;
            openCameraId("1", null);
        }
    }

    private static volatile String sCaptureFilter;
    private static volatile double sCaptureAspectRatio;

    private static double selectedPhotoAspectRatio(Object mode) {
        if (!supportsPhotoRatioMode(sCameraMode)) return 0;
        String ratio = null;
        if (mode != null) {
            try {
                Object value = mode.getClass().getMethod("X9").invoke(mode);
                if (value instanceof String && !((String) value).isEmpty()) {
                    ratio = (String) value;
                }
            } catch (ReflectiveOperationException error) {
                Log.w(TAG, "Could not read native photo aspect ratio", error);
            }
        }
        if (ratio == null || ratio.isEmpty()) {
            ratio = readActivePhotoRatio(sCameraMode);
        }
        Log.i(TAG, "Photo aspect ratio " + ratio);
        return ratioStringToAspect(ratio);
    }

    private static Object getActiveIntervalFeature(Object mode) {
        if (mode == null) return null;
        try {
            Object activity = getField(mode, "O0");
            if (!(activity instanceof Activity)) return null;
            Object fm = Class.forName("pb.w0").getMethod("y", Activity.class).invoke(null, activity);
            if (fm == null) return null;
            Object presenter = fm.getClass().getMethod("V").invoke(fm);
            if (presenter == null) return null;
            if (!Boolean.TRUE.equals(presenter.getClass().getMethod("O2").invoke(presenter))) {
                return null;
            }
            return getField(presenter, "n");
        } catch (Throwable t) {
            Log.w(TAG, "getActiveIntervalFeature failed", t);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static void notifyIntervalShotStarted(final Object mode) {
        if (getActiveIntervalFeature(mode) == null) {
            sIntervalShotInFlight = false;
            return;
        }
        final long reqId = sIntervalReqSeq.incrementAndGet();
        sIntervalActiveReqId = reqId;
        sIntervalShotInFlight = true;
        sMainHandler.post(() -> {
            Object interval = getActiveIntervalFeature(mode);
            if (interval == null) return;
            try {
                Object reqList = getField(interval, "i");
                if (reqList instanceof java.util.ArrayList) {
                    ((java.util.ArrayList<Long>) reqList).add(Long.valueOf(reqId));
                }
                Object proxy = getField(interval, "b");
                if (proxy != null) {
                    proxy.getClass().getMethod("e").invoke(proxy);
                }
            } catch (Throwable t) {
                Log.w(TAG, "notifyIntervalShotStarted failed", t);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static void notifyIntervalShotFinished(final boolean success) {
        final long reqId;
        final Object mode;
        synchronized (MarbleCaptureHelper.class) {
            if (!sIntervalShotInFlight) return;
            reqId = sIntervalActiveReqId;
            mode = sLastShutterMode;
            sIntervalShotInFlight = false;
        }
        sMainHandler.post(() -> {
            Object interval = getActiveIntervalFeature(mode);
            if (interval == null) return;
            try {
                if (success) {
                    Object doneList = getField(interval, "j");
                    if (doneList instanceof java.util.ArrayList) {
                        ((java.util.ArrayList<Long>) doneList).add(Long.valueOf(reqId));
                    }
                    interval.getClass().getMethod("b").invoke(interval);
                } else {
                    interval.getClass().getMethod("y").invoke(interval);
                }
            } catch (Throwable t) {
                Log.w(TAG, "notifyIntervalShotFinished failed success=" + success, t);
            }
        });
    }

    public static boolean localPhotoFilters() {
        return "common".equals(sCameraMode) && MarblePhotoFilters.available();
    }

    public static boolean shouldEnablePhotoFilter(String key) {
        return ("pref_filter_menu".equals(key) || "pref_filter_process_key".equals(key))
            && localPhotoFilters();
    }

    public static java.util.List<String> withPhotoFilterMenu(java.util.List<String> keys) {
        String key = "pref_filter_menu";
        if (keys == null || keys.contains(key) || !shouldEnablePhotoFilter(key)) return keys;
        java.util.List<String> options = new java.util.ArrayList<>(keys);
        int settings = options.indexOf("pref_setting_key");
        options.add(settings >= 0 ? settings : options.size(), key);
        return options;
    }

    public static boolean usesCamera2FilterFrames() {
        return sActivePreviewSize != null && localPhotoFilters();
    }

    public static Size photoFilterPreviewSize(Size nativeSize) {
        if (nativeSize != null || !shouldEnablePhotoFilter("pref_filter_menu")) return nativeSize;
        return sActivePreviewSize;
    }

    public static boolean openPhotoFilterMenu(String key, View view) {
        if (!"pref_filter_menu".equals(key) || !shouldEnablePhotoFilter(key)) return false;
        android.content.Context context = view.getContext();
        while (context instanceof android.content.ContextWrapper && !(context instanceof Activity)) {
            context = ((android.content.ContextWrapper) context).getBaseContext();
        }
        if (!(context instanceof Activity)) return false;
        Activity activity = (Activity) context;
        try {
            Object manager = Class.forName("pb.w0").getMethod("y", Activity.class).invoke(null, activity);
            Object presenter = manager == null ? null : manager.getClass().getMethod("r").invoke(manager);
            if (presenter == null) {
                Log.w(TAG, "Native PHOTO filter presenter is unavailable");
                return false;
            }
            Method show = presenter.getClass().getMethod("O3", boolean.class);
            Method prepareThumbnails = presenter.getClass().getMethod("G1");
            int submenuId = activity.getResources().getIdentifier("submenu", "id", activity.getPackageName());
            View submenu = activity.findViewById(submenuId);
            if (submenu != null) submenu.performClick();
            sMainHandler.postDelayed(() -> {
                if (!activity.hasWindowFocus() || !"common".equals(sCameraMode)) return;
                try {
                    show.invoke(presenter, false);
                    // The panel's GL producer is created asynchronously after it opens.
                    sMainHandler.postDelayed(() -> {
                        if (!activity.hasWindowFocus() || !"common".equals(sCameraMode)) return;
                        try {
                            Object managerUi = getField(presenter, "c");
                            Object panel = getField(managerUi, "c");
                            Object strip = getField(panel, "i1");
                            if (strip instanceof View && ((View) strip).isShown()) {
                                MarblePhotoFilters.bindStrip((View) strip, panel, activity);
                                prepareThumbnails.invoke(presenter);
                            }
                        } catch (ReflectiveOperationException error) {
                            Log.w(TAG, "Could not refresh native PHOTO filter thumbnails", error);
                        }
                    }, 450);
                } catch (ReflectiveOperationException error) {
                    Log.w(TAG, "Could not open native PHOTO filter panel", error);
                }
            }, 300);
            return true;
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not resolve native PHOTO filter presenter", error);
            return false;
        }
    }

    private static Runnable pendingPhotoSequence;
    private static android.widget.TextView countdownLabel;

    private static void clearCountdown() {
        if (countdownLabel != null && countdownLabel.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) countdownLabel.getParent()).removeView(countdownLabel);
        }
        countdownLabel = null;
    }

    private static void showCountdown(Activity activity, Object mode, long seconds) {
        try {
            if (countdownLabel == null) {
                Object ui = mode.getClass().getMethod("l9").invoke(mode);
                Object screen = ui.getClass().getMethod("e").invoke(ui);
                android.view.ViewGroup parent = (android.view.ViewGroup) screen.getClass()
                    .getMethod("X0", Activity.class).invoke(screen, activity);
                android.widget.RelativeLayout.LayoutParams params = (android.widget.RelativeLayout.LayoutParams)
                    screen.getClass().getMethod("q1").invoke(screen);
                android.widget.TextView label = (android.widget.TextView)
                    Class.forName("com.oplus.camera.common.view.RotableTextView")
                        .getConstructor(android.content.Context.class).newInstance(activity);
                Class<?> dims = Class.forName("com.oplus.camera.feature.basic.R$dimen");
                int size = activity.getResources().getDimensionPixelSize(
                    dims.getField("time_snapshot_indicator_textview_size").getInt(null));
                params.width = params.height = size;
                label.setId(Class.forName("com.oplus.camera.feature.basic.R$id")
                    .getField("timer_snap_shot_textview").getInt(null));
                label.setGravity(android.view.Gravity.CENTER);
                label.setTextColor(android.graphics.Color.WHITE);
                label.setShadowLayer(4, 0, 1, android.graphics.Color.BLACK);
                label.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, activity.getResources()
                    .getDimension(dims.getField("time_snapshot_indicator_text_size_big").getInt(null)));
                parent.addView(label, params);
                countdownLabel = label;
            }
            countdownLabel.setText(String.valueOf(seconds));
        } catch (Exception error) {
            Log.w(TAG, "Could not display photo countdown", error);
        }
    }

    private static Object nativePhotoSetting(String owner, String name, Object fallback) {
        try {
            Object key = Class.forName(owner).getField(name).get(null);
            Class<?> manager = Class.forName("com.oplus.camera.data.DataManager");
            return manager.getMethod("b", Class.forName("com.oplus.camera.data.DataKey"), Object.class)
                .invoke(manager.getMethod("getInstance").invoke(null), key, fallback);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Could not read " + owner + "." + name, error);
            return fallback;
        }
    }

    private static boolean supportsPhotoSequenceMode(String mode) {
        return "common".equals(mode) || "professional".equals(mode)
            || "night".equals(mode) || "portrait".equals(mode)
            || "highPixel".equals(mode) || "macro".equals(mode);
    }

    private static boolean startPhotoSequence(Object mode) {
        if (pendingPhotoSequence != null) {
            sMainHandler.removeCallbacks(pendingPhotoSequence);
            clearCountdown();
            pendingPhotoSequence = null;
            return true;
        }
        final String seqMode = sCameraMode;
        if (!supportsPhotoSequenceMode(seqMode)) return false;
        String timer = String.valueOf(nativePhotoSetting("v9.e", "Y", "0"));
        int delay = "3".equals(timer) ? 3 : "10".equals(timer) ? 10 : 0;
        boolean interval = Boolean.TRUE.equals(nativePhotoSetting("re.b", "a", false))
            || "on".equals(nativePhotoSetting("re.b", "g", "off"));
        if (delay == 0 && !interval) return false;
        int count = interval ? (Integer) nativePhotoSetting("re.b", "c", 5) : 1;
        int seconds = interval ? (Integer) nativePhotoSetting("re.b", "d", 3) : 0;
        Object activity = getField(mode, "O0");
        sLastShutterMode = null;
        final CameraDevice device = sActiveCamDevice;
        Log.i(TAG, "Photo sequence mode=" + seqMode + " delay=" + delay + " count=" + count + " spacing=" + seconds);
        pendingPhotoSequence = new Runnable() {
            int left = Math.max(1, count);
            long deadline = SystemClock.uptimeMillis() + delay * 1000L;
            @Override public void run() {
                synchronized (MarbleCaptureHelper.class) {
                    if (pendingPhotoSequence != this) return;
                    if (!seqMode.equals(sCameraMode) || device != sActiveCamDevice
                            || !(activity instanceof Activity) || !((Activity) activity).hasWindowFocus()) {
                        clearCountdown();
                        pendingPhotoSequence = null;
                        return;
                    }
                    long remaining = deadline - SystemClock.uptimeMillis();
                    if (remaining > 0) {
                        long digit = (remaining + 999) / 1000;
                        showCountdown((Activity) activity, mode, digit);
                        sMainHandler.postAtTime(this, deadline - (digit - 1) * 1000L);
                        return;
                    }
                    clearCountdown();
                    if (sCapturing || sSwitching || sPendingPhotos.get() >= 3) {
                        sMainHandler.postDelayed(this, 150);
                        return;
                    }
                    snap(MarblePhotoFilters.selection(), selectedPhotoAspectRatio(mode));
                    if (--left > 0) {
                        deadline = SystemClock.uptimeMillis() + Math.max(1, seconds) * 1000L;
                        sMainHandler.post(this);
                    }
                    else pendingPhotoSequence = null;
                }
            }
        };
        sMainHandler.post(pendingPhotoSequence);
        return true;
    }

    public static synchronized void onShutterClick(Object mode) {
        String modeName = null;
        if (mode != null) {
            try {
                Method m = mode.getClass().getMethod("getCurrentModeName");
                Object res = m.invoke(mode);
                if (res instanceof String) modeName = (String) res;
            } catch (Throwable ignored) {}
            if (modeName == null) {
                Object m = getField(mode, "m");
                if (m instanceof String) modeName = (String) m;
            }
        }
        String clsName = mode != null ? mode.getClass().getName() : "";
        boolean isVideo = (modeName != null && modeName.toLowerCase().contains("video"))
            || clsName.toLowerCase().contains("video")
            || clsName.equals("com.oplus.camera.module.a")
            || clsName.equals("gn.w0")
            || (sProVideoMode && "professional".equals(sCameraMode));
        Log.i(TAG, "onShutterClick mode=" + mode + " modeName=" + modeName + " isVideo=" + isVideo);
        if (isVideo) {
            toggleVideo(mode);
            sMainHandler.postDelayed(MarbleCaptureHelper::refreshProVideoOverlay, 150L);
        } else {
            if (startPhotoSequence(mode)) return;
            sLastShutterMode = mode;
            snap(MarblePhotoFilters.selection(), selectedPhotoAspectRatio(mode));
        }
    }

    private static android.widget.LinearLayout sProVideoBar;
    private static android.widget.TextView sProVideoBtn;
    private static android.widget.TextView sProResBtn;
    private static android.widget.TextView sProFpsBtn;
    private static android.widget.TextView sProEisBtn;
    private static View sProShutterBadge;

    private static void triggerProSessionRefresh() {
        ensureBg();
        sBgHandler.post(() -> {
            Object ocs = sOcsDevice;
            Surface surf = sPreviewSurface;
            if (ocs == null || surf == null || !surf.isValid() || sRecording || sVideoBusy || sSwitching) return;
            armPreviewTransition();
            sCaptureSession = null;
            sLastCamDevice = null;
            sActivePreviewSize = null;
            sWarmSessionPending = false;
            onDeviceReady(ocs, surf);
        });
    }

    private static View findShutterButtonView(View root) {
        if (root == null) return null;
        String cn = root.getClass().getName();
        if (cn.contains("MainShutterButton") && root.getVisibility() == View.VISIBLE && root.getWidth() > 0) {
            return root;
        }
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup vg = (android.view.ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findShutterButtonView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static Activity findHostActivity() {
        Object[] sources = new Object[] { sFocusStateMgr, sFocusPresenter, sBlurAnimator };
        for (Object src : sources) {
            if (src == null) continue;
            for (Class<?> c = src.getClass(); c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    try {
                        if (Activity.class.isAssignableFrom(f.getType())) {
                            f.setAccessible(true);
                            Object val = f.get(src);
                            if (val instanceof Activity && !((Activity) val).isFinishing()) {
                                return (Activity) val;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
        }
        return null;
    }

    private static android.graphics.drawable.GradientDrawable makePillBg(int color, float density) {
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(17f * density);
        return bg;
    }

    private static void ensureProVideoOverlay(Activity activity) {
        if (activity == null) return;
        if (sProVideoBar != null && sProVideoBar.getContext() == activity && sProVideoBar.getParent() != null) {
            return;
        }
        try {
            View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
            if (!(decor instanceof android.view.ViewGroup)) return;
            android.view.ViewGroup root = (android.view.ViewGroup) decor;
            float d = activity.getResources().getDisplayMetrics().density;
            int pillH = (int) (32f * d);
            int pillGap = (int) (6f * d);
            android.graphics.Typeface tf = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL);

            android.widget.LinearLayout bar = new android.widget.LinearLayout(activity);
            bar.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
            android.widget.FrameLayout.LayoutParams lp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                pillH,
                android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
            lp.topMargin = (int) (100f * d);
            bar.setLayoutParams(lp);
            bar.setElevation(4f * d);

            android.widget.TextView vidBtn = new android.widget.TextView(activity);
            vidBtn.setGravity(android.view.Gravity.CENTER);
            vidBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f);
            vidBtn.setTypeface(tf);
            vidBtn.setLetterSpacing(0.03f);
            vidBtn.setMinHeight(pillH);
            vidBtn.setPadding((int) (12f * d), 0, (int) (12f * d), 0);
            vidBtn.setOnClickListener(v -> {
                if (sRecording) {
                    toggleVideo(null);
                    sMainHandler.postDelayed(MarbleCaptureHelper::refreshProVideoOverlay, 200L);
                    return;
                }
                sProVideoMode = !sProVideoMode;
                if (!sProVideoMode) {
                    sVideoSuperEis = false;
                }
                Log.i(TAG, "Pro Video toggle -> " + sProVideoMode);
                refreshProVideoOverlay();
                triggerProSessionRefresh();
            });

            android.widget.TextView resBtn = new android.widget.TextView(activity);
            resBtn.setGravity(android.view.Gravity.CENTER);
            resBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f);
            resBtn.setTypeface(tf);
            resBtn.setLetterSpacing(0.03f);
            resBtn.setMinHeight(pillH);
            resBtn.setPadding((int) (10f * d), 0, (int) (10f * d), 0);
            android.widget.LinearLayout.LayoutParams resLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, pillH);
            resLp.leftMargin = pillGap;
            resBtn.setLayoutParams(resLp);
            resBtn.setOnClickListener(v -> {
                if (sRecording) return;
                syncVideoPrefsIfUnset();
                String cur = sVideoSizePref != null ? sVideoSizePref : "video_size_1080p";
                String next;
                if (cur.contains("720")) {
                    next = "video_size_1080p";
                } else if (cur.contains("4k")) {
                    next = "video_size_720p";
                } else {
                    next = "video_size_4kuhd";
                }
                sVideoSizePref = next;
                if (next.contains("4k") && sVideoFpsPref == 60 && Boolean.TRUE.equals(sVideoSuperEis)) {
                    sVideoSuperEis = false;
                }
                Log.i(TAG, "Pro Video resolution -> " + next);
                refreshProVideoOverlay();
                triggerProSessionRefresh();
            });

            android.widget.TextView fpsBtn = new android.widget.TextView(activity);
            fpsBtn.setGravity(android.view.Gravity.CENTER);
            fpsBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f);
            fpsBtn.setTypeface(tf);
            fpsBtn.setLetterSpacing(0.03f);
            fpsBtn.setMinHeight(pillH);
            fpsBtn.setPadding((int) (10f * d), 0, (int) (10f * d), 0);
            android.widget.LinearLayout.LayoutParams fpsLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, pillH);
            fpsLp.leftMargin = pillGap;
            fpsBtn.setLayoutParams(fpsLp);
            fpsBtn.setOnClickListener(v -> {
                if (sRecording) return;
                syncVideoPrefsIfUnset();
                int nextFps = (sVideoFpsPref == 60) ? 30 : 60;
                sVideoFpsPref = nextFps;
                String curSize = sVideoSizePref != null ? sVideoSizePref : "video_size_1080p";
                if (nextFps == 60 && curSize.contains("4k") && Boolean.TRUE.equals(sVideoSuperEis)) {
                    sVideoSuperEis = false;
                }
                Log.i(TAG, "Pro Video FPS -> " + nextFps);
                refreshProVideoOverlay();
                triggerProSessionRefresh();
            });

            android.widget.TextView eisBtn = new android.widget.TextView(activity);
            eisBtn.setGravity(android.view.Gravity.CENTER);
            eisBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f);
            eisBtn.setTypeface(tf);
            eisBtn.setLetterSpacing(0.03f);
            eisBtn.setMinHeight(pillH);
            eisBtn.setPadding((int) (10f * d), 0, (int) (10f * d), 0);
            android.widget.LinearLayout.LayoutParams eisLp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, pillH);
            eisLp.leftMargin = pillGap;
            eisBtn.setLayoutParams(eisLp);
            eisBtn.setOnClickListener(v -> {
                if (sRecording) return;
                syncVideoPrefsIfUnset();
                boolean next = !Boolean.TRUE.equals(sVideoSuperEis);
                sVideoSuperEis = next;
                String curSize = sVideoSizePref != null ? sVideoSizePref : "video_size_1080p";
                if (next && curSize.contains("4k") && sVideoFpsPref == 60) {
                    sVideoFpsPref = 30;
                    showToast("EIS enabled (4K 30fps)");
                }
                Log.i(TAG, "Pro Video EIS toggle -> " + next);
                refreshProVideoOverlay();
                triggerProSessionRefresh();
            });

            bar.addView(vidBtn);
            bar.addView(resBtn);
            bar.addView(fpsBtn);
            bar.addView(eisBtn);
            root.addView(bar);

            sProVideoBar = bar;
            sProVideoBtn = vidBtn;
            sProResBtn = resBtn;
            sProFpsBtn = fpsBtn;
            sProEisBtn = eisBtn;
        } catch (Throwable t) {
            Log.w(TAG, "ensureProVideoOverlay failed", t);
        }
    }

    private static void refreshProVideoOverlay() {
        if (sProVideoBar == null || sProVideoBtn == null || sProResBtn == null
                || sProFpsBtn == null || sProEisBtn == null) return;
        boolean inPro = "professional".equals(sCameraMode);
        boolean recording = sRecording && sProVideoMode;
        sProVideoBar.setVisibility(inPro && !recording ? View.VISIBLE : View.GONE);
        if (!inPro) {
            if (sProShutterBadge != null) sProShutterBadge.setVisibility(View.GONE);
            return;
        }
        float d = sProVideoBar.getResources().getDisplayMetrics().density;
        final int pillCharcoal = 0xAA1F1F1F;
        final int oplusAmber = 0xFFFFB300;
        if (sProVideoMode && !recording) {
            syncVideoPrefsIfUnset();
            sProVideoBtn.setText("\u25CF VIDEO");
            sProVideoBtn.setTextColor(oplusAmber);
            sProVideoBtn.setBackground(makePillBg(pillCharcoal, d));

            String sizePref = sVideoSizePref != null ? sVideoSizePref : "video_size_1080p";
            String resLabel = sizePref.contains("4k") ? "4K" : (sizePref.contains("720") ? "720P" : "1080P");
            sProResBtn.setVisibility(View.VISIBLE);
            sProResBtn.setText(resLabel);
            sProResBtn.setTextColor("4K".equals(resLabel) ? oplusAmber : 0xFFFFFFFF);
            sProResBtn.setBackground(makePillBg(pillCharcoal, d));

            boolean is60 = (sVideoFpsPref == 60);
            sProFpsBtn.setVisibility(View.VISIBLE);
            sProFpsBtn.setText(is60 ? "60FPS" : "30FPS");
            sProFpsBtn.setTextColor(is60 ? oplusAmber : 0xFFFFFFFF);
            sProFpsBtn.setBackground(makePillBg(pillCharcoal, d));

            boolean eisOn = Boolean.TRUE.equals(sVideoSuperEis);
            sProEisBtn.setVisibility(View.VISIBLE);
            sProEisBtn.setText("EIS");
            sProEisBtn.setTextColor(eisOn ? oplusAmber : 0xFFFFFFFF);
            sProEisBtn.setBackground(makePillBg(pillCharcoal, d));
        } else if (!recording) {
            sProVideoBtn.setText("VIDEO");
            sProVideoBtn.setTextColor(0xFFFFFFFF);
            sProVideoBtn.setBackground(makePillBg(pillCharcoal, d));
            sProResBtn.setVisibility(View.GONE);
            sProFpsBtn.setVisibility(View.GONE);
            sProEisBtn.setVisibility(View.GONE);
        }

        // Attach red record dot / stop square directly inside shutter's own parent so it never floats over menus
        if (!sProVideoMode) {
            if (sProShutterBadge != null) sProShutterBadge.setVisibility(View.GONE);
        } else {
            View decor = sProVideoBar.getRootView();
            View shutter = findShutterButtonView(decor);
            if (shutter != null && shutter.getParent() instanceof android.view.ViewGroup) {
                android.view.ViewGroup shutterParent = (android.view.ViewGroup) shutter.getParent();
                if (sProShutterBadge == null || sProShutterBadge.getParent() != shutterParent) {
                    if (sProShutterBadge != null && sProShutterBadge.getParent() instanceof android.view.ViewGroup) {
                        ((android.view.ViewGroup) sProShutterBadge.getParent()).removeView(sProShutterBadge);
                    }
                    View badge = new View(shutter.getContext());
                    badge.setClickable(false);
                    badge.setFocusable(false);
                    shutterParent.addView(badge, new android.view.ViewGroup.LayoutParams(
                        (int) (26f * d), (int) (26f * d)));
                    sProShutterBadge = badge;
                }
                int sizePx = (int) ((sRecording ? 22f : 28f) * d);
                android.view.ViewGroup.LayoutParams blp = sProShutterBadge.getLayoutParams();
                blp.width = sizePx;
                blp.height = sizePx;
                sProShutterBadge.setLayoutParams(blp);
                sProShutterBadge.setElevation(shutter.getElevation() + 1f);
                sProShutterBadge.setX(shutter.getX() + (shutter.getWidth() - sizePx) / 2f);
                sProShutterBadge.setY(shutter.getY() + (shutter.getHeight() - sizePx) / 2f);
                android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
                bg.setColor(0xFFE53935);
                bg.setCornerRadius((sRecording ? 5f : 14f) * d);
                sProShutterBadge.setBackground(bg);
                sProShutterBadge.setVisibility(View.VISIBLE);
            }
        }
    }

    private static void updateProVideoOverlayVisibility(final boolean show) {
        sMainHandler.post(() -> {
            if (show) {
                Activity act = findHostActivity();
                if (act != null) ensureProVideoOverlay(act);
            }
            refreshProVideoOverlay();
        });
    }

    public static void openGalleryDirect() {
        try {
            Context ctx = findHostActivity();
            if (ctx == null) ctx = getApp();
            if (ctx == null) return;
            Uri targetUri = sLastSavedUri;
            String targetMime = sLastSavedMime != null && !sLastSavedMime.isEmpty() ? sLastSavedMime : "image/*";

            if (targetUri == null) {
                ContentResolver cr = ctx.getContentResolver();
                long bestDate = -1L;
                android.os.Bundle qArgs = new android.os.Bundle();
                qArgs.putInt(ContentResolver.QUERY_ARG_LIMIT, 1);
                qArgs.putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, new String[] { MediaStore.MediaColumns.DATE_ADDED });
                qArgs.putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING);

                String[] imgProj = new String[] {
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.MIME_TYPE
                };
                try (android.database.Cursor c = cr.query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imgProj, qArgs, null)) {
                    if (c != null && c.moveToFirst()) {
                        long id = c.getLong(0);
                        bestDate = c.getLong(1);
                        String m = c.getString(2);
                        targetUri = android.content.ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                        if (m != null && !m.isEmpty()) targetMime = m;
                    }
                } catch (Throwable ignored) {}

                String[] vidProj = new String[] {
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.MIME_TYPE
                };
                try (android.database.Cursor c = cr.query(
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI, vidProj, qArgs, null)) {
                    if (c != null && c.moveToFirst()) {
                        long id = c.getLong(0);
                        long d = c.getLong(1);
                        String m = c.getString(2);
                        if (d > bestDate) {
                            targetUri = android.content.ContentUris.withAppendedId(
                                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id);
                            targetMime = (m != null && !m.isEmpty()) ? m : "video/*";
                        }
                    }
                } catch (Throwable ignored) {}

                if (targetUri != null) {
                    sLastSavedUri = targetUri;
                    sLastSavedMime = targetMime;
                }
            }

            android.content.Intent intent;
            if (targetUri != null) {
                intent = new android.content.Intent(android.content.Intent.ACTION_VIEW);
                intent.setDataAndType(targetUri, targetMime);
                intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                intent = new android.content.Intent(android.content.Intent.ACTION_MAIN);
                intent.addCategory(android.content.Intent.CATEGORY_APP_GALLERY);
            }
            if (!(ctx instanceof Activity)) {
                intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            try {
                intent.setPackage("com.oneplus.gallery");
                ctx.startActivity(intent);
            } catch (Throwable t) {
                intent.setPackage(null);
                ctx.startActivity(intent);
            }
            Log.i(TAG, "openGalleryDirect launched uri=" + targetUri + " mime=" + targetMime);
        } catch (Throwable t) {
            Log.e(TAG, "openGalleryDirect failed", t);
        }
    }

    public static synchronized void snap() {
        snap(null, 0);
    }

    private static synchronized void snap(String filter, double aspectRatio) {
        final Object interval = getActiveIntervalFeature(sLastShutterMode);
        int pendingLimit = (interval != null) ? 5 : 3;
        if (sPendingPhotos.get() >= pendingLimit) {
            if (interval != null) {
                sMainHandler.post(() -> {
                    Object active = getActiveIntervalFeature(sLastShutterMode);
                    if (active == null) return;
                    try {
                        active.getClass().getMethod("y").invoke(active);
                    } catch (Throwable t) {
                        Log.w(TAG, "interval retry invoke failed", t);
                    }
                });
            } else {
                showToast("Finishing previous photos");
            }
            return;
        }
        if (sCapturing || sSwitching || sRecording || sVideoBusy) {
            Log.w(TAG, "snap: busy capturing=" + sCapturing + " switching=" + sSwitching + " rec=" + sRecording);
            return;
        }
        ensureBg();
        Object ocs = sOcsDevice;
        Surface preview = sPreviewSurface;
        if (preview == null || !preview.isValid()) {
            preview = getLiveSurface();
            if (preview != null && preview.isValid()) {
                sPreviewSurface = preview;
            }
        }
        if (preview == null || !preview.isValid()) {
            Log.e(TAG, "snap: preview surface not ready surf=" + preview);
            return;
        }
        CameraDevice dev = sActiveCamDevice;
        if (dev == null && ocs != null) {
            dev = (CameraDevice) getField(ocs, "mCameraDevice");
            sActiveCamDevice = dev;
        }
        if (dev == null) {
            Log.e(TAG, "snap: CameraDevice is null");
            return;
        }
        final CameraDevice finalDev = dev;
        final String camId = sCurrentCamId != null ? sCurrentCamId : "0";
        final int orientation = getJpegOrientation(camId);

        sCaptureFilter = filter;
        sCaptureAspectRatio = aspectRatio;
        sCapturing = true;
        if (!sIntervalShotInFlight) {
            notifyIntervalShotStarted(sLastShutterMode);
        }
        Log.i(TAG, "snap: starting still capture camId=" + camId + " orient=" + orientation + " zoom=" + sZoomRatio);

        ensureJpegReader(camId);

        final int desiredMiviOp = targetMiviOperation(camId, sCameraMode);
        if (sWarmSessionPending && finalDev == sActiveCamDevice) {
            sSnapWhenWarmReady = true;
            Log.i(TAG, "snap: warm MIVI session is configuring, queued immediate capture once ready");
            return;
        }
        if (sCaptureSession != null && sLastCamDevice == finalDev && sMiviSessionOp == desiredMiviOp) {
            CameraCaptureSession session = sCaptureSession;
            sBgHandler.post(() -> beginStillCapture(finalDev, session, orientation));
            return;
        }

        final Surface prevSurf = preview;
        final Size desiredPreview = pickPreviewSize(camId, sCameraMode);
        sBgHandler.post(new Runnable() {
            @Override public void run() {
                try {
                    if (sCaptureSession != null) {
                        try { sCaptureSession.close(); } catch (Throwable ignored) {}
                        sCaptureSession = null;
                    }
                    sActivePreviewSize = null;
                    sMiviSessionOp = 0;
                    applyLiveSurfaceBufferSize(desiredPreview);
                    Surface jpeg = sJpegReader.getSurface();
                    CameraCaptureSession.StateCallback callback =
                        new CameraCaptureSession.StateCallback() {
                            @Override public void onConfigured(CameraCaptureSession session) {
                                Log.i(TAG, "dual preview+jpeg session configured camId=" + camId);
                                sLastCamDevice = finalDev;
                                sCaptureSession = session;
                                sActivePreviewSize = desiredPreview;
                                if (sOcsDevice != null) {
                                    setField(sOcsDevice, "mSession", session);
                                }
                                captureAfterPreviewSettles(finalDev, session, prevSurf, orientation);
                            }
                            @Override public void onConfigureFailed(CameraCaptureSession session) {
                                Log.e(TAG, "dual preview+jpeg session configure failed camId=" + camId);
                                sCapturing = false;
                                notifyIntervalShotFinished(false);
                            }
                        };
                    createStillSession(finalDev, prevSurf, jpeg, callback);
                } catch (Throwable t) {
                    Log.e(TAG, "createCaptureSession(dual) failed", t);
                    sCapturing = false;
                    notifyIntervalShotFinished(false);
                }
            }
        });
    }
}
