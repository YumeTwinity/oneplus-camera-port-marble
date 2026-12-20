package com.oplus.camera;

import android.content.ContentResolver;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES30;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

public final class MarbleLivePhoto {
    private static final String TAG = "MarbleLivePhoto";
    private static final int ENC_W = 720;
    private static final int ENC_H = 960;
    private static final int BITRATE = 4_000_000;
    private static final int FPS = 30;
    private static final long MIN_FRAME_INTERVAL_MS = 32L;
    private static final long RING_WINDOW_US = 1_800_000L;

    private static final Object LOCK = new Object();
    private static MediaCodec sCodec;
    private static Surface sInputSurface;
    private static EGLSurface sEglSurface = EGL14.EGL_NO_SURFACE;
    private static EGLContext sBoundContext = EGL14.EGL_NO_CONTEXT;
    private static MediaFormat sOutputFormat;
    private static final ArrayDeque<Packet> sRing = new ArrayDeque<>();
    private static long sLastFrameMs = 0L;
    private static final int[] sViewport = new int[4];
    private static boolean sFailed = false;

    private static final class Packet {
        final byte[] data;
        final long ptsUs;
        final int flags;

        Packet(byte[] data, long ptsUs, int flags) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.flags = flags;
        }
    }

    private MarbleLivePhoto() {}

    public static void onPreviewFrame() {
        if (!MarbleCaptureHelper.isLivePhotoActive()) {
            if (sCodec != null) {
                releaseOnGlThread();
            }
            sFailed = false;
            return;
        }
        if (sFailed) return;

        long nowMs = SystemClock.elapsedRealtime();
        if (nowMs - sLastFrameMs < MIN_FRAME_INTERVAL_MS) return;

        EGLDisplay display = EGL14.eglGetCurrentDisplay();
        EGLContext context = EGL14.eglGetCurrentContext();
        EGLSurface drawSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW);
        EGLSurface readSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_READ);
        if (display == EGL14.EGL_NO_DISPLAY || context == EGL14.EGL_NO_CONTEXT
                || drawSurface == EGL14.EGL_NO_SURFACE) {
            return;
        }

        if (sCodec == null || !context.equals(sBoundContext)) {
            releaseOnGlThread();
            if (!initOnGlThread(display, context)) {
                sFailed = true;
                return;
            }
        }

        try {
            GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, sViewport, 0);
            int srcW = sViewport[2];
            int srcH = sViewport[3];
            if (srcW < 64 || srcH < 64) return;

            if (!EGL14.eglMakeCurrent(display, sEglSurface, drawSurface, context)) {
                return;
            }
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0);
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0);
            GLES30.glViewport(0, 0, ENC_W, ENC_H);
            GLES30.glBlitFramebuffer(
                0, 0, srcW, srcH,
                0, 0, ENC_W, ENC_H,
                GLES30.GL_COLOR_BUFFER_BIT, GLES30.GL_LINEAR);

            long ptsNs = SystemClock.elapsedRealtimeNanos();
            EGLExt.eglPresentationTimeANDROID(display, sEglSurface, ptsNs);
            EGL14.eglSwapBuffers(display, sEglSurface);
            EGL14.eglMakeCurrent(display, drawSurface, readSurface, context);
            GLES30.glViewport(sViewport[0], sViewport[1], srcW, srcH);

            sLastFrameMs = nowMs;
            drainCodecLocked();
        } catch (Throwable t) {
            Log.w(TAG, "onPreviewFrame error", t);
            try {
                EGL14.eglMakeCurrent(display, drawSurface, readSurface, context);
            } catch (Throwable ignored) {}
            releaseOnGlThread();
            sFailed = true;
        }
    }

    private static boolean initOnGlThread(EGLDisplay display, EGLContext context) {
        try {
            int[] cfgAttrib = new int[] {
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, 0x0040, // EGL_OPENGL_ES3_BIT_KHR
                0x3142, 1, // EGL_RECORDABLE_ANDROID
                EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numCfg = new int[1];
            if (!EGL14.eglChooseConfig(display, cfgAttrib, 0, configs, 0, 1, numCfg, 0) || numCfg[0] == 0) {
                cfgAttrib[9] = EGL14.EGL_OPENGL_ES2_BIT;
                if (!EGL14.eglChooseConfig(display, cfgAttrib, 0, configs, 0, 1, numCfg, 0) || numCfg[0] == 0) {
                    Log.w(TAG, "No recordable EGLConfig found");
                    return false;
                }
            }

            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ENC_W, ENC_H);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface surf = codec.createInputSurface();
            codec.start();

            EGLSurface eglSurf = EGL14.eglCreateWindowSurface(
                display, configs[0], surf, new int[] {EGL14.EGL_NONE}, 0);
            if (eglSurf == null || eglSurf == EGL14.EGL_NO_SURFACE) {
                codec.stop();
                codec.release();
                surf.release();
                Log.w(TAG, "eglCreateWindowSurface failed");
                return false;
            }

            synchronized (LOCK) {
                sCodec = codec;
                sInputSurface = surf;
                sEglSurface = eglSurf;
                sBoundContext = context;
                sOutputFormat = null;
                sRing.clear();
            }
            Log.i(TAG, "LivePhoto ring encoder started " + ENC_W + "x" + ENC_H);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "initOnGlThread failed", t);
            return false;
        }
    }

    private static void drainCodecLocked() {
        MediaCodec codec = sCodec;
        if (codec == null) return;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int outIdx = codec.dequeueOutputBuffer(info, 0);
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized (LOCK) {
                    sOutputFormat = codec.getOutputFormat();
                }
            } else if (outIdx >= 0) {
                try {
                    ByteBuffer buf = codec.getOutputBuffer(outIdx);
                    if (buf != null && info.size > 0
                            && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        byte[] bytes = new byte[info.size];
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        buf.get(bytes);
                        synchronized (LOCK) {
                            sRing.addLast(new Packet(bytes, info.presentationTimeUs, info.flags));
                            long cutoff = info.presentationTimeUs - RING_WINDOW_US;
                            while (sRing.size() > 6 && sRing.peekFirst().ptsUs < cutoff) {
                                sRing.removeFirst();
                            }
                        }
                    }
                } finally {
                    codec.releaseOutputBuffer(outIdx, false);
                }
            }
        }
    }

    public static void stop() {
        sFailed = false;
        synchronized (LOCK) {
            sRing.clear();
            sOutputFormat = null;
        }
    }

    private static void releaseOnGlThread() {
        EGLDisplay display = EGL14.eglGetCurrentDisplay();
        synchronized (LOCK) {
            if (sEglSurface != EGL14.EGL_NO_SURFACE && display != EGL14.EGL_NO_DISPLAY) {
                try { EGL14.eglDestroySurface(display, sEglSurface); } catch (Throwable ignored) {}
            }
            sEglSurface = EGL14.EGL_NO_SURFACE;
            sBoundContext = EGL14.EGL_NO_CONTEXT;
            if (sCodec != null) {
                try { sCodec.stop(); } catch (Throwable ignored) {}
                try { sCodec.release(); } catch (Throwable ignored) {}
                sCodec = null;
            }
            if (sInputSurface != null) {
                try { sInputSurface.release(); } catch (Throwable ignored) {}
                sInputSurface = null;
            }
            sOutputFormat = null;
            sRing.clear();
        }
    }

    public static boolean appendMotionPhotoToUri(Context ctx, ContentResolver cr, Uri uri) {
        MediaFormat fmt;
        List<Packet> snapshot;
        synchronized (LOCK) {
            fmt = sOutputFormat;
            if (fmt == null || sRing.size() < 4) return false;
            snapshot = new ArrayList<>(sRing);
        }

        // Start from earliest keyframe in the ring window
        int startIdx = -1;
        for (int i = 0; i < snapshot.size(); i++) {
            if ((snapshot.get(i).flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                startIdx = i;
                break;
            }
        }
        if (startIdx < 0 || snapshot.size() - startIdx < 3) return false;

        File tmpMp4 = null;
        try {
            tmpMp4 = File.createTempFile("marble_live_", ".mp4", ctx.getCacheDir());
            MediaMuxer muxer = new MediaMuxer(tmpMp4.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int track = muxer.addTrack(fmt);
            muxer.start();
            long basePts = snapshot.get(startIdx).ptsUs;
            long lastPts = 0L;
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            for (int i = startIdx; i < snapshot.size(); i++) {
                Packet p = snapshot.get(i);
                long pts = Math.max(lastPts, p.ptsUs - basePts);
                lastPts = pts;
                bi.offset = 0;
                bi.size = p.data.length;
                bi.presentationTimeUs = pts;
                bi.flags = p.flags;
                muxer.writeSampleData(track, ByteBuffer.wrap(p.data), bi);
            }
            muxer.stop();
            muxer.release();

            byte[] mp4Bytes = readAll(new FileInputStream(tmpMp4));
            if (mp4Bytes.length < 1024) return false;

            byte[] jpegBytes;
            try (InputStream is = cr.openInputStream(uri)) {
                if (is == null) return false;
                jpegBytes = readAll(is);
            }
            if (jpegBytes.length < 4 || (jpegBytes[0] & 0xFF) != 0xFF || (jpegBytes[1] & 0xFF) != 0xD8) {
                return false;
            }

            byte[] xmpApp1 = buildMotionPhotoXmpSegment(mp4Bytes.length, lastPts);
            try (OutputStream os = cr.openOutputStream(uri, "wt")) {
                if (os == null) return false;
                os.write(jpegBytes, 0, 2); // SOI FF D8
                os.write(xmpApp1);
                os.write(jpegBytes, 2, jpegBytes.length - 2);
                os.write(mp4Bytes);
            }
            Log.i(TAG, "Attached Motion Photo MP4 (" + mp4Bytes.length + " bytes, "
                + (snapshot.size() - startIdx) + " frames) to " + uri);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "appendMotionPhotoToUri failed", t);
            return false;
        } finally {
            if (tmpMp4 != null) tmpMp4.delete();
        }
    }

    private static byte[] buildMotionPhotoXmpSegment(int mp4Length, long presentationUs) {
        String xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\" x:xmptk=\"Adobe XMP Core 5.1.0-jc003\">"
            + "<rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">"
            + "<rdf:Description rdf:about=\"\""
            + " xmlns:GCamera=\"http://ns.google.com/photos/1.0/camera/\""
            + " xmlns:Container=\"http://ns.google.com/photos/1.0/container/\""
            + " xmlns:Item=\"http://ns.google.com/photos/1.0/container/item/\""
            + " GCamera:MotionPhoto=\"1\""
            + " GCamera:MotionPhotoVersion=\"1\""
            + " GCamera:MotionPhotoPresentationTimestampUs=\"" + presentationUs + "\">"
            + "<Container:Directory><rdf:Seq>"
            + "<rdf:li rdf:parseType=\"Resource\"><Container:Item"
            + " Item:Mime=\"image/jpeg\" Item:Semantic=\"Primary\" Item:Length=\"0\" Item:Padding=\"0\"/></rdf:li>"
            + "<rdf:li rdf:parseType=\"Resource\"><Container:Item"
            + " Item:Mime=\"video/mp4\" Item:Semantic=\"MotionPhoto\" Item:Length=\"" + mp4Length + "\" Item:Padding=\"0\"/></rdf:li>"
            + "</rdf:Seq></Container:Directory>"
            + "</rdf:Description></rdf:RDF></x:xmpmeta>";
        byte[] header = "http://ns.adobe.com/xap/1.0/\0".getBytes(StandardCharsets.US_ASCII);
        byte[] body = xmp.getBytes(StandardCharsets.UTF_8);
        int payloadLen = header.length + body.length + 2;
        ByteArrayOutputStream out = new ByteArrayOutputStream(payloadLen + 2);
        out.write(0xFF);
        out.write(0xE1);
        out.write((payloadLen >> 8) & 0xFF);
        out.write(payloadLen & 0xFF);
        out.write(header, 0, header.length);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static byte[] readAll(InputStream is) throws Exception {
        try (InputStream in = is) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }
}
