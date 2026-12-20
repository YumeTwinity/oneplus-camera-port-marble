package com.marble.camerashim;

import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.ConditionVariable;
import android.app.Activity;
import android.util.Log;
import android.view.Surface;
import java.lang.reflect.Method;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.util.Map;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class CameraRuntime implements IXposedHookZygoteInit, IXposedHookLoadPackage {
    private static final String TAG = "MarbleCameraRuntime";
    private static final String CAMERA_PACKAGE = "com.oplus.camera";
    private String modulePath;

    @Override
    public void initZygote(StartupParam param) {
        modulePath = param.modulePath;
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam param) {
        if (!CAMERA_PACKAGE.equals(param.packageName)
            || !CAMERA_PACKAGE.equals(param.processName)
            || param.appInfo == null
            || !"marble".equals(XposedHelpers.callStaticMethod(
                XposedHelpers.findClass("android.os.SystemProperties", null), "get",
                "ro.product.odm.device"))) return;

        try (ZipFile camera = new ZipFile(param.appInfo.sourceDir)) {
            if (!matches(camera, "AndroidManifest.xml", 0xd30ce9a0L)
                || !matches(camera, "classes.dex", 0x1709c19bL)
                || !matches(camera, "classes12.dex", 0x37c10c3aL)
                || !matches(camera, "classes23.dex", 0xd49f9e2bL)) {
                Log.i(TAG, "Camera APK is outside the supported stock build");
                return;
            }
            XposedHelpers.callMethod(param.classLoader, "addDexPath", modulePath);
            addNativeLibraries(param.classLoader);
            Class<?> adapter = Class.forName(
                "com.oplus.ocs.camera.appinterface.adapter.CameraAdapterUtils",
                false, param.classLoader);
            Log.i(TAG, "OCS shim attached to stock camera: " + adapter.getClassLoader());
            installHooks(param.classLoader);
        } catch (Exception | LinkageError error) {
            Log.e(TAG, "Unable to attach OCS shim", error);
        }
    }

    private void addNativeLibraries(ClassLoader loader) throws ReflectiveOperationException {
        File directory = new File(new File(modulePath).getParentFile(), "lib/arm64");
        if (!new File(directory, "libCombineLutJni.so").isFile()) {
            Log.w(TAG, "Module native library directory is unavailable: " + directory);
            return;
        }

        Object pathList = XposedHelpers.getObjectField(loader, "pathList");
        List<?> current = (List<?>) XposedHelpers.getObjectField(pathList, "nativeLibraryDirectories");
        List<Object> directories = new ArrayList<>(current);
        directories.add(directory);
        XposedHelpers.setObjectField(pathList, "nativeLibraryDirectories", directories);
        XposedHelpers.callMethod(loader, "addNativePath", Collections.singletonList(directory.getPath()));
        Class.forName("com.marble.camerashim.RuntimeNativeLibraries", true, loader)
            .getMethod("preloadLut", String.class)
            .invoke(null, new File(directory, "libCombineLut.so").getPath());
    }

    private volatile SurfaceTexture previewTexture;
    private SurfaceTexture boundTexture;
    private Surface previewSurface;

    private void installHooks(ClassLoader loader) throws ReflectiveOperationException {
        XposedHelpers.findAndHookMethod("com.oplus.camera.util.Util$a", loader, "run",
            new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Throwable failure = param.getThrowable();
                    if (failure instanceof SecurityException && failure.getMessage() != null
                        && failure.getMessage().contains("oplus.intent.action.SCENE_CHANGE_NOTIFY")) {
                        param.setResult(null);
                    }
                }
            });
        XposedHelpers.findAndHookMethod("p9.a", loader, "a", XC_MethodReplacement.DO_NOTHING);
        XposedHelpers.findAndHookMethod(
            "com.oplus.ocs.camera.appinterface.adapter.CameraUnitAlgoSwitchConfig", loader,
            "checkConfigCondition", XC_MethodReplacement.DO_NOTHING);

        Class<?> helper = Class.forName("com.oplus.camera.MarbleCaptureHelper", false, loader);
        Method onDeviceReady = helper.getMethod("onDeviceReady", Object.class, Surface.class);
        hookFeatureConfig(loader, helper);
        hookPreviewWaits(loader);
        XposedHelpers.findAndHookMethod("xm.g", loader, "l", boolean.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(!XposedHelpers.getStaticBooleanField(helper, "sRecording")
                    && !XposedHelpers.getStaticBooleanField(helper, "sVideoBusy"));
            }
        });
        XposedHelpers.findAndHookMethod("pb.w0", loader, "Z", int.class, String.class, String.class,
            new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.getThrowable() instanceof NullPointerException) param.setResult(false);
                }
            });
        Method onShutterClick = helper.getMethod("onShutterClick", Object.class);
        XposedHelpers.findAndHookMethod("com.oplus.camera.module.BaseMode", loader, "b8",
            "kb.e", boolean.class, boolean.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws ReflectiveOperationException {
                    if (param.args[0] == null) onShutterClick.invoke(null, param.thisObject);
                }
            });
        Method toggleVideo = helper.getMethod("toggleVideo", Object.class);
        XposedHelpers.findAndHookMethod("gn.w0", loader, "Vg", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws ReflectiveOperationException {
                toggleVideo.invoke(null, param.thisObject);
                param.setResult(null);
            }
        });
        XposedHelpers.findAndHookMethod("co.a1", loader, "b", boolean.class,
            new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    previewTexture = (SurfaceTexture) XposedHelpers.getObjectField(param.thisObject, "v0");
                }
            });
        String ocs = "com.oplus.ocs.camera.";
        Method onConfigure = helper.getMethod("onDeviceConfigure", Object.class, String.class);
        XposedHelpers.findAndHookMethod(ocs + "CameraDeviceAdapterV2", loader, "configure",
            ocs + "CameraDeviceConfig", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws ReflectiveOperationException {
                    Object device = XposedHelpers.getObjectField(param.thisObject, "mCameraDeviceInterface");
                    if (device == null || param.args[0] == null) return;
                    Object config = XposedHelpers.callMethod(param.args[0], "getConfig");
                    if (config != null && config.getClass().getName().equals(
                        ocs + "common.parameter.SdkCameraDeviceConfig")) {
                        onConfigure.invoke(null, device, XposedHelpers.callMethod(config, "getModeName"));
                    }
                }
            });
        Method setBlurAnimator = helper.getMethod("setBlurAnimator", Object.class);
        XposedBridge.hookAllConstructors(Class.forName("xq.f", false, loader), new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws ReflectiveOperationException {
                setBlurAnimator.invoke(null, param.thisObject);
            }
        });
        Method directPreview = helper.getMethod("onDirectPreviewFrame");
        XposedHelpers.findAndHookMethod("co.g", loader, "onFrameAvailable", SurfaceTexture.class,
            new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws ReflectiveOperationException {
                    if (param.args[0] != previewTexture || !Boolean.TRUE.equals(directPreview.invoke(null))) return;
                    Object renderer = XposedHelpers.getObjectField(param.thisObject, "u1");
                    if (renderer != null && XposedHelpers.getIntField(renderer, "h") != 0) {
                        XposedHelpers.callMethod(renderer, "r", 0);
                    }
                    if (!XposedHelpers.getBooleanField(param.thisObject, "F1")) {
                        XposedHelpers.callMethod(param.thisObject, "k0", true, false);
                    }
                }
            });
        XposedHelpers.findAndHookMethod(ocs + "CameraDeviceAdapterV2", loader, "startPreview",
            Map.class, ocs + "CameraPreviewCallback", Handler.class, ocs + "CameraPreviewAssistCallback",
            new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws ReflectiveOperationException {
                    Map<?, ?> surfaces = (Map<?, ?>) param.args[0];
                    if (surfaces != null && !surfaces.isEmpty()) return;
                    Surface surface = getPreviewSurface();
                    if (surface == null && Looper.myLooper() != Looper.getMainLooper()) {
                        long deadline = SystemClock.uptimeMillis() + 500;
                        while (surface == null && SystemClock.uptimeMillis() < deadline) {
                            SystemClock.sleep(20);
                            surface = getPreviewSurface();
                        }
                    }
                    if (surface == null) return;
                    Object device = XposedHelpers.getObjectField(param.thisObject, "mCameraDeviceInterface");
                    if (device == null) return;
                    if (Boolean.TRUE.equals(onDeviceReady.invoke(null, device, surface))) {
                        param.setResult(null);
                    } else {
                        param.args[0] = Collections.singletonMap("preview", surface);
                    }
                }
            });
        Log.i(TAG, "Installed stock camera startup and preview hooks");
    }

    private void hookPreviewWaits(ClassLoader loader) {
        ThreadLocal<Object> previewWait = new ThreadLocal<>();
        ThreadLocal<Object> sessionWait = new ThreadLocal<>();
        XposedHelpers.findAndHookMethod("dn.l", loader, "H", String.class, boolean.class,
            new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    previewWait.set(XposedHelpers.getObjectField(param.thisObject, "m0"));
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    previewWait.remove();
                }
            });
        XposedHelpers.findAndHookMethod("kb.h0", loader, "run", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Object camera = XposedHelpers.getObjectField(param.thisObject, "a");
                sessionWait.set(XposedHelpers.getObjectField(camera, "r"));
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sessionWait.remove();
            }
        });
        XposedHelpers.findAndHookMethod(ConditionVariable.class, "block", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.thisObject == previewWait.get()) param.setResult(null);
            }
        });
        XposedHelpers.findAndHookMethod(ConditionVariable.class, "block", long.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (param.thisObject == sessionWait.get() && Long.valueOf(3500L).equals(param.args[0])) {
                    param.setResult(true);
                }
            }
        });
    }

    private void hookFeatureConfig(ClassLoader loader, Class<?> helper)
        throws ReflectiveOperationException {
        Class<?> type = Class.forName("com.oplus.ocs.camera.config.FeatureConfigureAdapter", false, loader);
        Class<?> config = Class.forName(
            "com.oplus.ocs.camera.configure.ProtobufFeatureConfigureInterface", false, loader);
        Object fallback = XposedHelpers.newInstance(type, new Class<?>[] {config}, new Object[] {null});
        Class<?> wrapper = Class.forName("xa.j", false, loader);
        Method defaultFeatures = helper.getMethod("getDefaultFeatureSet", String.class);
        ThreadLocal<String> mode = new ThreadLocal<>();
        XposedHelpers.findAndHookMethod("pb.w0", loader, "f", Activity.class, String.class,
            int.class, int.class, "com.oplus.camera.filter.IEffectProcessor",
            "com.oplus.camera.module.BaseMode", "zp.a", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    mode.set((String) param.args[1]);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    mode.remove();
                    ((ConditionVariable) XposedHelpers.getObjectField(param.thisObject, "k")).open();
                }
            });
        XposedHelpers.findAndHookMethod("xa.k", loader, "a", String.class, String.class,
            new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (mode.get() != null && param.getResult() == null && !param.hasThrowable()) {
                        param.setResult(XposedHelpers.newInstance(wrapper, fallback, param.args[0], param.args[1]));
                    }
                }
            });
        XposedHelpers.findAndHookMethod(type, "getFeatureInfoList", int.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) throws ReflectiveOperationException {
                if (param.thisObject == fallback) param.setResult(defaultFeatures.invoke(null, mode.get()));
            }
        });
        for (String name : new String[] {"getFeatureInfo", "hasConfigFeature", "getConflictMap"}) {
            XposedBridge.hookAllMethods(type, name, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.thisObject == fallback) {
                        switch (name) {
                            case "hasConfigFeature": param.setResult(false); break;
                            case "getConflictMap": param.setResult(new java.util.LinkedHashMap<>()); break;
                            default: param.setResult(null);
                        }
                    }
                }
            });
        }
    }

    private synchronized Surface getPreviewSurface() {
        SurfaceTexture texture = previewTexture;
        if (texture == null || texture.isReleased()) return null;
        if (texture != boundTexture || previewSurface == null || !previewSurface.isValid()) {
            if (previewSurface != null) previewSurface.release();
            texture.setDefaultBufferSize(1440, 1080);
            previewSurface = new Surface(texture);
            boundTexture = texture;
        }
        return previewSurface;
    }

    private static boolean matches(ZipFile apk, String name, long crc) {
        ZipEntry entry = apk.getEntry(name);
        return entry != null && entry.getCrc() == crc;
    }
}
