package com.oplus.ocs.camera;

import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureRequest;
import android.view.Surface;

/** Builds a portable still request for a JPEG output owned by the camera client. */
public final class OcsStillRequest {
    private OcsStillRequest() {}

    public static CaptureRequest.Builder create(CameraDevice device, Surface output, int orientation)
            throws CameraAccessException {
        CaptureRequest.Builder request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        request.addTarget(output);
        request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        request.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        request.set(CaptureRequest.JPEG_ORIENTATION, orientation);
        request.set(CaptureRequest.JPEG_QUALITY, (byte) 95);
        return request;
    }
}
