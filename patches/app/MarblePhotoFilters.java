package com.oplus.camera;

import android.app.Activity;
import android.content.Context;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLContext;
import android.opengl.GLES30;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewTreeObserver;
import android.view.animation.DecelerateInterpolator;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.DataInputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class MarblePhotoFilters {
    private static final String TAG = "MarblePhotoFilters";
    private static final String ASSETS = "marble/photo-luts/";
    private static final int EDGE = 32;
    private static final int LUT_BYTES = EDGE * EDGE * EDGE * 4;
    private static final int OES = 0x8d65;
    private static final int OES_BINDING = 0x8d67;
    private static final String LOOKUP =
        "uniform highp sampler3D marbleLut;\n"
        + "uniform int marbleFilterOn;\n"
        + "vec3 marbleColor(vec3 rgb) {\n"
        + "  if (marbleFilterOn == 0) return rgb;\n"
        + "  return texture(marbleLut, (clamp(rgb, 0.0, 1.0) * 31.0 + 0.5) / 32.0).rgb;\n"
        + "}\n";

    private static volatile Context application;
    private static volatile int assetStatus;
    private static volatile float itemPitch;
    private static volatile int thumbnailRotation;
    private static Strip strip;
    private static volatile String selected;
    private static volatile byte[] selectedLut;
    private static final Map<String, byte[]> cubes = new ConcurrentHashMap<>();
    private static final ThreadLocal<Renderer> renderers = new ThreadLocal<>();

    private MarblePhotoFilters() {}

    static boolean available() {
        int status = assetStatus;
        return status != 0 ? status == 1 : initializeAssets();
    }

    private static synchronized boolean initializeAssets() {
        if (assetStatus == 0) {
            Context context = MarbleCaptureHelper.getApp();
            if (context == null) return false;
            application = context.getApplicationContext();
            assetStatus = cube("mono.cube.rgb.bin") != null ? 1 : 2;
        }
        return assetStatus == 1;
    }

    static byte[] cube(String name) {
        Context context = application;
        if (context == null || name == null || "default".equals(name)
                || !name.matches("[A-Za-z0-9_.-]+")) return null;
        byte[] data = cubes.get(name);
        if (data != null) return data.length == 0 ? null : data;
        try (DataInputStream input = new DataInputStream(context.getAssets().open(ASSETS + name))) {
            data = new byte[LUT_BYTES];
            input.readFully(data);
            if (input.read() != -1) data = new byte[0];
        } catch (IOException error) {
            data = new byte[0];
        }
        cubes.put(name, data);
        return data.length == 0 ? null : data;
    }

    static String selection() {
        return selectedLut != null ? selected : null;
    }

    public static void select(String name) {
        if (!MarbleCaptureHelper.localPhotoFilters()) return;
        selectedLut = cube(name);
        selected = selectedLut == null ? "default" : name;
        Log.d(TAG, "PHOTO filter=" + selected);
    }

    public static int stripSelection(List<?> items, int stockIndex) {
        if (!MarbleCaptureHelper.localPhotoFilters() || items == null || items.isEmpty()) return stockIndex;
        String name = selected;
        if (name == null) {
            if (stockIndex >= 0 && stockIndex < items.size()) {
                Object type = MarbleCaptureHelper.getField(items.get(stockIndex), "mType");
                if (type instanceof String) select((String) type);
            }
            return stockIndex;
        }
        for (int index = 0; index < items.size(); index++) {
            if (name.equals(MarbleCaptureHelper.getField(items.get(index), "mType"))) return index;
        }
        return stockIndex;
    }

    // Keep the stock projection and camera transform in the native preview shader.
    public static String previewShader(String source) {
        if (source == null || !source.contains("samplerExternalOES uTextureSampler;")
                || !source.contains("out vec4 vFragColor;")) return source;
        if (!available()) return source;
        String direct = "vFragColor *= uAlpha;";
        String color = "vFragColor = color * uAlpha;";
        if (source.contains(direct)) {
            source = source.replace(direct, "vFragColor = vec4(marbleColor(vFragColor.rgb), vFragColor.a) * uAlpha;");
        } else if (source.contains(color)) {
            source = source.replace(color, "vFragColor = vec4(marbleColor(color.rgb), color.a) * uAlpha;");
        } else {
            return source;
        }
        return source.replace("void main() {", LOOKUP + "\nvoid main() {");
    }

    private static Renderer renderer() {
        EGLContext context = EGL14.eglGetCurrentContext();
        Renderer renderer = renderers.get();
        if (renderer == null || !context.equals(renderer.context)) {
            renderer = new Renderer(context);
            renderers.set(renderer);
        }
        return renderer;
    }

    public static void drawPreview(int mode, int first, int count) {
        if (assetStatus != 1) {
            GLES30.glDrawArrays(mode, first, count);
            captureHistogramIfNeeded();
            MarbleLivePhoto.onPreviewFrame();
            return;
        }
        Renderer gl = renderer();
        int program = gl.integer(GLES30.GL_CURRENT_PROGRAM);
        Integer toggle = gl.previewUniforms.get(program);
        if (toggle == null) {
            toggle = program == 0 ? -1 : GLES30.glGetUniformLocation(program, "marbleFilterOn");
            gl.previewUniforms.put(program, toggle);
        }
        if (toggle < 0) {
            GLES30.glDrawArrays(mode, first, count);
            captureHistogramIfNeeded();
            MarbleLivePhoto.onPreviewFrame();
            return;
        }

        byte[] lut = MarbleCaptureHelper.localPhotoFilters() ? selectedLut : null;
        int active = gl.integer(GLES30.GL_ACTIVE_TEXTURE);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE7);
        int previous = gl.integer(GLES30.GL_TEXTURE_BINDING_3D);
        try {
            // Samplers of different targets must use separate units, even when the LUT is off.
            GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "marbleLut"), 7);
            GLES30.glUniform1i(toggle, lut != null ? 1 : 0);
            if (lut != null) GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, gl.texture(lut));
            GLES30.glDrawArrays(mode, first, count);
            captureHistogramIfNeeded();
            MarbleLivePhoto.onPreviewFrame();
        } finally {
            GLES30.glUniform1i(toggle, 0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, previous);
            GLES30.glActiveTexture(active);
        }
    }

    private static ByteBuffer sHistBuf;
    private static final int[] sHistVp = new int[4];

    private static void captureHistogramIfNeeded() {
        if (!MarbleCaptureHelper.needsHistogramFrame()) return;
        try {
            GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, sHistVp, 0);
            int vw = sHistVp[2], vh = sHistVp[3];
            if (vw < 128 || vh < 96) return;
            final int w = 96, h = 72;
            if (sHistBuf == null) sHistBuf = ByteBuffer.allocateDirect(w * h * 4);
            sHistBuf.clear();
            int x = sHistVp[0] + (vw - w) / 2;
            int y = sHistVp[1] + (vh - h) / 2;
            GLES30.glReadPixels(x, y, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, sHistBuf);
            sHistBuf.rewind();
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(sHistBuf);
            MarbleCaptureHelper.onHistogramBitmap(bmp);
        } catch (Throwable ignored) {}
    }

    public static int thumbnailTextureName(int name) {
        if (name != 0 || !MarbleCaptureHelper.localPhotoFilters()) return name;
        int[] texture = new int[1];
        GLES30.glGenTextures(1, texture, 0);
        return texture[0];
    }

    public static void startThumbnails(SurfaceTexture source, int texture) {
        Renderer gl = renderer();
        source.getTransformMatrix(gl.transform);
        gl.cameraTexture = texture;
    }

    public static void finishThumbnails() {
        Renderer gl = renderers.get();
        if (gl != null) gl.cameraTexture = 0;
    }

    public static void releaseThumbnails() {
        Renderer gl = renderers.get();
        if (gl == null || gl.atlasProgram == 0 || !gl.context.equals(EGL14.eglGetCurrentContext())) return;
        for (int texture : gl.textures.values()) {
            gl.scratch[0] = texture;
            GLES30.glDeleteTextures(1, gl.scratch, 0);
        }
        gl.scratch[0] = gl.framebuffer;
        GLES30.glDeleteFramebuffers(1, gl.scratch, 0);
        GLES30.glDeleteProgram(gl.atlasProgram);
        renderers.remove();
    }

    public static boolean drawThumbnails(int output, List<?> items, int width, int height) {
        Renderer gl = renderer();
        if (gl.cameraTexture <= 0 || output <= 0 || items == null || items.isEmpty()
                || width <= 0 || height <= 0 || !gl.initializeAtlas()) return false;

        int framebuffer = gl.integer(GLES30.GL_DRAW_FRAMEBUFFER_BINDING);
        int program = gl.integer(GLES30.GL_CURRENT_PROGRAM);
        int active = gl.integer(GLES30.GL_ACTIVE_TEXTURE);
        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, gl.viewport, 0);
        boolean scissor = GLES30.glIsEnabled(GLES30.GL_SCISSOR_TEST);
        boolean blend = GLES30.glIsEnabled(GLES30.GL_BLEND);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        int previousCamera = gl.integer(OES_BINDING);
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
        int previousLut = gl.integer(GLES30.GL_TEXTURE_BINDING_3D);
        try {
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, gl.framebuffer);
            GLES30.glFramebufferTexture2D(GLES30.GL_DRAW_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, output, 0);
            if (GLES30.glCheckFramebufferStatus(GLES30.GL_DRAW_FRAMEBUFFER)
                    != GLES30.GL_FRAMEBUFFER_COMPLETE) return false;
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST);
            GLES30.glDisable(GLES30.GL_BLEND);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(OES, gl.cameraTexture);
            GLES30.glUseProgram(gl.atlasProgram);
            GLES30.glUniform1i(gl.atlasLut, 1);
            int rot = MarbleCaptureHelper.getFilterThumbnailRotation(thumbnailRotation);
            GLES30.glUniform1i(gl.atlasRotation, rot);
            GLES30.glUniformMatrix4fv(gl.atlasTransform, 1, false, gl.transform, 0);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            int firstTop = -1;
            for (Object item : items) {
                if (!(item instanceof Map)) continue;
                Map<?, ?> row = (Map<?, ?>) item;
                Object area = row.get("drawing_item_rect");
                Object id = row.get("drawing_item_filter_type");
                if (!(area instanceof Rect) || !(id instanceof String)) continue;
                Rect rect = (Rect) area;
                int left = Math.max(0, rect.left);
                int top = Math.max(0, rect.top);
                int right = Math.min(width, rect.right);
                int bottom = Math.min(height, rect.bottom);
                if (right <= left || bottom <= top) continue;
                if (firstTop == -1) firstTop = top;
                else if (itemPitch <= 0 && top > firstTop) itemPitch = top - firstTop;
                byte[] lut = cube((String) id);
                GLES30.glUniform1i(gl.atlasToggle, lut != null ? 1 : 0);
                if (lut != null) GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, gl.texture(lut));
                GLES30.glViewport(left, top, right - left, bottom - top);
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
            }
            return true;
        } finally {
            GLES30.glFramebufferTexture2D(GLES30.GL_DRAW_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, 0, 0);
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, framebuffer);
            GLES30.glViewport(gl.viewport[0], gl.viewport[1], gl.viewport[2], gl.viewport[3]);
            GLES30.glUseProgram(program);
            if (scissor) GLES30.glEnable(GLES30.GL_SCISSOR_TEST);
            if (blend) GLES30.glEnable(GLES30.GL_BLEND);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, previousLut);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(OES, previousCamera);
            GLES30.glActiveTexture(active);
        }
    }

    static void bindStrip(View view, Object panel, Activity activity) {
        Display display = view.getDisplay();
        if (display != null) thumbnailRotation = display.getRotation();
        if (strip != null && strip.view.get() == view) return;
        if (strip != null) strip.dispose();
        try {
            strip = new Strip(view, panel, activity);
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Native filter strip controls unavailable", error);
        }
    }

    public static boolean closeStrip() {
        Strip control = strip;
        if (control == null || !MarbleCaptureHelper.localPhotoFilters()) return false;
        View view = control.view.get();
        Object panel = control.panel.get();
        if (view == null || !view.isShown() || panel == null) return false;
        try {
            control.hide.invoke(panel);
            control.dispose();
            return true;
        } catch (ReflectiveOperationException error) {
            Log.w(TAG, "Native filter strip could not close", error);
            return false;
        }
    }

    public static boolean onStripTouch(MotionEvent event) {
        Strip control = strip;
        if (control == null || !MarbleCaptureHelper.localPhotoFilters()) return false;
        View view = control.view.get();
        if (view == null || !view.isShown() || view.getAlpha() == 0) return false;
        return control.touch(view, event);
    }

    private static final class Strip implements ViewTreeObserver.OnGlobalLayoutListener,
            View.OnAttachStateChangeListener {
        final WeakReference<View> view;
        final WeakReference<Object> panel;
        final Method position, index, count, itemPosition, scroll, hide;
        final OnBackInvokedDispatcher back;
        final OnBackInvokedCallback backCallback;
        final Rect bounds = new Rect();
        final DecelerateInterpolator easing = new DecelerateInterpolator();
        final int touchSlop;
        boolean handling, vertical;
        float start, center;
        int startIndex;

        Strip(View view, Object panel, Activity activity) throws ReflectiveOperationException {
            this.view = new WeakReference<>(view);
            this.panel = new WeakReference<>(panel);
            hide = panel.getClass().getMethod("g3");
            Class<?> type = view.getClass();
            position = type.getMethod("getCurrPosition");
            index = type.getMethod("c", float.class);
            count = type.getMethod("getModelNum");
            itemPosition = type.getMethod("b", int.class);
            scroll = type.getMethod("h", float.class, DecelerateInterpolator.class, boolean.class);
            touchSlop = ViewConfiguration.get(view.getContext()).getScaledTouchSlop();
            back = activity.getOnBackInvokedDispatcher();
            backCallback = () -> {
                if (!closeStrip()) {
                    dispose();
                    activity.onBackPressed();
                }
            };
            view.addOnAttachStateChangeListener(this);
            view.getViewTreeObserver().addOnGlobalLayoutListener(this);
            back.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }

        void dispose() {
            if (strip == this) strip = null;
            back.unregisterOnBackInvokedCallback(backCallback);
            View surface = view.get();
            if (surface != null) {
                surface.removeOnAttachStateChangeListener(this);
                surface.getViewTreeObserver().removeOnGlobalLayoutListener(this);
            }
        }

        @Override
        public void onGlobalLayout() {
            View surface = view.get();
            if (surface == null || !surface.isShown()) dispose();
        }

        @Override
        public void onViewAttachedToWindow(View view) {}

        @Override
        public void onViewDetachedFromWindow(View view) {
            dispose();
        }

        boolean touch(View view, MotionEvent event) {
            int action = event.getActionMasked();
            try {
                if (action == MotionEvent.ACTION_DOWN) {
                    handling = false;
                    if (!view.getGlobalVisibleRect(bounds) || itemPitch <= 0
                            || !bounds.contains((int) event.getRawX(), (int) event.getRawY())) return false;
                    int items = (Integer) count.invoke(view);
                    if (items < 2) return false;
                    vertical = bounds.height() > bounds.width();
                    center = vertical ? -bounds.exactCenterY() : bounds.exactCenterX();
                    start = vertical ? -event.getRawY() : event.getRawX();
                    startIndex = (Integer) index.invoke(view, position.invoke(view));
                    handling = true;
                } else if (handling && action == MotionEvent.ACTION_UP) {
                    handling = false;
                    float current = vertical ? -event.getRawY() : event.getRawX();
                    float delta = Math.abs(current - start) <= touchSlop ? current - center : start - current;
                    int maximum = (Integer) count.invoke(view) - 1;
                    int next = Math.min(maximum, Math.max(0, startIndex + Math.round(delta / itemPitch)));
                    if (next != startIndex) scroll.invoke(view, itemPosition.invoke(view, next), easing, true);
                    return true;
                } else if (handling && action == MotionEvent.ACTION_CANCEL) {
                    handling = false;
                    return true;
                }
                return handling;
            } catch (ReflectiveOperationException error) {
                Log.w(TAG, "Native filter strip gesture failed", error);
                handling = false;
                return false;
            }
        }
    }

    private static final class Renderer {
        final EGLContext context;
        final int[] scratch = new int[1];
        final int[] viewport = new int[4];
        final float[] transform = new float[16];
        final Map<byte[], Integer> textures = new HashMap<>();
        final Map<Integer, Integer> previewUniforms = new HashMap<>();
        int cameraTexture, framebuffer, atlasProgram, atlasTransform, atlasToggle, atlasLut, atlasRotation;
        boolean atlasAttempted;

        Renderer(EGLContext context) {
            this.context = context;
        }

        int integer(int key) {
            GLES30.glGetIntegerv(key, scratch, 0);
            return scratch[0];
        }

        int texture(byte[] rgba) {
            Integer existing = textures.get(rgba);
            if (existing != null) return existing;
            GLES30.glGenTextures(1, scratch, 0);
            int texture = scratch[0];
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texture);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE);
            ByteBuffer data = ByteBuffer.allocateDirect(rgba.length);
            data.put(rgba).flip();
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, EDGE, EDGE, EDGE,
                0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, data);
            textures.put(rgba, texture);
            return texture;
        }

        boolean initializeAtlas() {
            if (atlasAttempted) return atlasProgram != 0;
            atlasAttempted = true;
            int vertex = compile(GLES30.GL_VERTEX_SHADER,
                "#version 300 es\nuniform mat4 cameraMatrix; uniform int rotation; out vec2 uv;\n"
                + "void main() { vec2 p=vec2((gl_VertexID<<1)&2,gl_VertexID&2); vec2 sampleAt=p;"
                + "if (rotation==1) sampleAt=vec2(p.y,1.0-p.x);"
                + "else if (rotation==2) sampleAt=vec2(1.0-p.x,1.0-p.y);"
                + "else if (rotation==3) sampleAt=vec2(1.0-p.y,p.x);"
                + "uv=(cameraMatrix*vec4(sampleAt,0,1)).xy; gl_Position=vec4(p*2.0-1.0,0,1); }");
            int fragment = compile(GLES30.GL_FRAGMENT_SHADER,
                "#version 300 es\n#extension GL_OES_EGL_image_external_essl3 : require\n"
                + "precision mediump float; uniform samplerExternalOES camera; in vec2 uv; out vec4 color;\n"
                + LOOKUP + "\nvoid main(){ color=vec4(marbleColor(texture(camera,uv).rgb),1.0); }");
            if (vertex != 0 && fragment != 0) {
                int program = GLES30.glCreateProgram();
                GLES30.glAttachShader(program, vertex);
                GLES30.glAttachShader(program, fragment);
                GLES30.glLinkProgram(program);
                GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, scratch, 0);
                if (scratch[0] != 0) {
                    atlasProgram = program;
                    atlasTransform = GLES30.glGetUniformLocation(program, "cameraMatrix");
                    atlasToggle = GLES30.glGetUniformLocation(program, "marbleFilterOn");
                    atlasLut = GLES30.glGetUniformLocation(program, "marbleLut");
                    atlasRotation = GLES30.glGetUniformLocation(program, "rotation");
                    GLES30.glGenFramebuffers(1, scratch, 0);
                    framebuffer = scratch[0];
                } else {
                    Log.w(TAG, GLES30.glGetProgramInfoLog(program));
                    GLES30.glDeleteProgram(program);
                }
            }
            if (vertex != 0) GLES30.glDeleteShader(vertex);
            if (fragment != 0) GLES30.glDeleteShader(fragment);
            return atlasProgram != 0;
        }

        int compile(int type, String source) {
            int shader = GLES30.glCreateShader(type);
            GLES30.glShaderSource(shader, source);
            GLES30.glCompileShader(shader);
            GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, scratch, 0);
            if (scratch[0] != 0) return shader;
            Log.w(TAG, GLES30.glGetShaderInfoLog(shader));
            GLES30.glDeleteShader(shader);
            return 0;
        }
    }
}
