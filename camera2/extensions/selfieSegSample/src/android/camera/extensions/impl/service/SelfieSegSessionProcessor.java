/*
 * Copyright (C) 2023 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package android.camera.extensions.impl.service;

import static org.junit.Assert.assertNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import android.annotation.FlaggedApi;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.extension.AdvancedExtender;
import android.hardware.camera2.extension.CameraConfiguration;
import android.hardware.camera2.extension.CharacteristicsMap;
import android.hardware.camera2.extension.ExtensionConfiguration;
import android.hardware.camera2.extension.ExtensionOutputConfiguration;
import android.hardware.camera2.extension.CameraOutputSurface;
import android.hardware.camera2.extension.RequestProcessor;
import android.hardware.camera2.extension.SessionProcessor;
import android.hardware.camera2.utils.SurfaceUtils;
import android.media.Image;
import android.media.ImageReader;
import android.media.ImageWriter;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Log;
import android.util.Pair;
import android.util.Size;
import androidx.annotation.GuardedBy;

import com.android.internal.camera.flags.Flags;
import android.camera.extensions.impl.service.SelfieSegService.AdvancedExtenderImplBase;

/**
 * SessionProcessor for the SelfieSeg (EXTENSION_SELFIE_SEGMENTATION) reference implementation.
 * Handles both EXTENSION_FACE_RETOUCH (public test anchor) and EXTENSION_SELFIE_SEGMENTATION
 * with conditional mock path data injection.
 */
public class SelfieSegSessionProcessor extends SessionProcessor {

    private static final String TAG = "SelfieSegSessionProcessor";

    private static final int MAX_NUM_IMAGES = 10;
    private static final int CAPTURE_OUTPUT_ID = 0;
    private static final int PREVIEW_OUTPUT_ID = 1;
    private static final int POSTVIEW_OUTPUT_ID = 2;

    private HandlerThread mHandlerThread;
    private Handler mHandler;

    private CameraOutputSurface mPreviewOutputSurfaceConfig;
    private CameraOutputSurface mCaptureOutputSurfaceConfig;
    private CameraOutputSurface mPostviewOutputSurfaceConfig;

    private final Object mParametersLock = new Object();
    @GuardedBy("mParametersLock")
    private HashMap<CaptureRequest.Key, Object> mParametersMap = new HashMap<>();

    private AtomicInteger mNextCaptureSequenceId = new AtomicInteger(1);

    private final Object mLockPreviewSurfaceImageWriter = new Object();
    @GuardedBy("mLockPreviewSurfaceImageWriter")
    private ImageWriter mPreviewSurfaceImageWriter;

    private RequestProcessor mRequestProcessor;
    private AdvancedExtender mAdvancedExtender;
    private ImageReader mPreviewImageReader;
    private String mCameraId;
    private ImageListener mImageListener;

    private AtomicBoolean mOnCaptureSessionEndStarted = new AtomicBoolean(false);

    private final int mExtensionType;

    public SelfieSegSessionProcessor(AdvancedExtenderImplBase advancedExtender, int extensionType) {
        mAdvancedExtender = advancedExtender;
        mExtensionType = extensionType;
    }

    @Override
    public ExtensionConfiguration initSession(@NonNull IBinder token,
            @NonNull String cameraId, @NonNull CharacteristicsMap map,
            @NonNull CameraOutputSurface previewSurface,
            @NonNull CameraOutputSurface imageCaptureSurface) {

        Log.d(TAG, "initSession cameraId=" + cameraId);

        mCameraId = cameraId;
        mPreviewOutputSurfaceConfig = previewSurface;
        mCaptureOutputSurfaceConfig = imageCaptureSurface;

        return initialize();
    }

    @FlaggedApi(Flags.FLAG_EFV_CAPTURE_LATENCY)
    @androidx.annotation.NonNull
    @Override
    public ExtensionConfiguration initSession(@androidx.annotation.NonNull IBinder token,
            @androidx.annotation.NonNull String cameraId,
            @androidx.annotation.NonNull CharacteristicsMap map,
            @androidx.annotation.NonNull CameraConfiguration config) {
        mCameraId = cameraId;
        mPreviewOutputSurfaceConfig = config.getPreviewOutputSurface();
        mCaptureOutputSurfaceConfig = config.getStillCaptureOutputSurface();
        mPostviewOutputSurfaceConfig = config.getPostViewOutputSurface();
        if (Flags.vendorDefinedCameraExtensions()) {
            Map<CaptureRequest.Key<?>, Object> sessionParams = config.getSessionWideParams();
            if (!sessionParams.isEmpty()) {
                config.setSessionWideParams(sessionParams);
            }
        }
        return initialize();
    }

    private @NonNull ExtensionConfiguration initialize() {
        List<ExtensionOutputConfiguration> outputs = new ArrayList<>();

        if (mCaptureOutputSurfaceConfig.getSurface() != null) {
            List<CameraOutputSurface> captureList =
                    new ArrayList<>(List.of(mCaptureOutputSurfaceConfig));

            ExtensionOutputConfiguration captureConfig = new ExtensionOutputConfiguration(
                    captureList, CAPTURE_OUTPUT_ID, null, -1);
            outputs.add(captureConfig);
        }

        if ((mPostviewOutputSurfaceConfig != null) &&
                (mPostviewOutputSurfaceConfig.getSurface() != null)) {
            List<CameraOutputSurface> captureList =
                    new ArrayList<>(List.of(mPostviewOutputSurfaceConfig));

            ExtensionOutputConfiguration captureConfig = new ExtensionOutputConfiguration(
                    captureList, POSTVIEW_OUTPUT_ID, null, -1);
            outputs.add(captureConfig);
        }

        // Register the image reader surface in the output configuration to process frames
        // before enqueueing them to the clients preview surface
        if (mPreviewOutputSurfaceConfig.getSurface() != null) {
            mPreviewImageReader = ImageReader.newInstance(
                    mPreviewOutputSurfaceConfig.getSize().getWidth(),
                    mPreviewOutputSurfaceConfig.getSize().getHeight(),
                    mPreviewOutputSurfaceConfig.getImageFormat(),
                    MAX_NUM_IMAGES,
                    SurfaceUtils.getSurfaceUsage(mPreviewOutputSurfaceConfig.getSurface()));

            CameraOutputSurface previewOutputSurface = new CameraOutputSurface(
                    mPreviewImageReader.getSurface(), mPreviewOutputSurfaceConfig.getSize());
            previewOutputSurface.setDynamicRangeProfile(
                    mPreviewOutputSurfaceConfig.getDynamicRangeProfile());
            List<CameraOutputSurface> previewList = new ArrayList<>(List.of(previewOutputSurface));

            ExtensionOutputConfiguration previewConfig = new ExtensionOutputConfiguration(
                    previewList, PREVIEW_OUTPUT_ID, null, -1);

            if (Flags.multiResolutionConcurrentReaders()) {
                previewConfig.setMultiResolutionImageReader(null);
                assertNull(previewConfig.getMultiResolutionImageReader());
            }
            outputs.add(previewConfig);
        }

        ExtensionConfiguration res = new ExtensionConfiguration(0 /*session type*/,
                CameraDevice.TEMPLATE_PREVIEW, outputs, null);

        if (mCaptureOutputSurfaceConfig != null
                && mCaptureOutputSurfaceConfig.getImageFormat() == ImageFormat.YCBCR_P010) {
            res.setColorSpace(mCaptureOutputSurfaceConfig.getColorSpace());
        }

        return res;
    }

    @Override
    public void deInitSession(@NonNull IBinder token) {
        if (mPreviewImageReader != null) {
            mPreviewImageReader.close();
            mPreviewImageReader = null;
        }

        if (mImageListener != null) {
            mImageListener.close();
            mImageListener = null;
        }

        if (mHandlerThread != null){
            mHandlerThread.quitSafely();
        }

        mHandler = null;

        synchronized (mLockPreviewSurfaceImageWriter) {
            if (mPreviewSurfaceImageWriter != null) {
                mPreviewSurfaceImageWriter.close();
                mPreviewSurfaceImageWriter = null;
            }
        }
    }

    @Override
    public void onCaptureSessionStart(@NonNull RequestProcessor requestProcessor,
            @NonNull String statsKey) {
        mRequestProcessor = requestProcessor;
        if (mPreviewOutputSurfaceConfig.getSurface() == null) {
            return;
        }

        mHandlerThread = new HandlerThread(TAG);
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());

        mImageListener = new ImageListener();
        mPreviewImageReader.setOnImageAvailableListener(mImageListener, mHandler);
        synchronized (mLockPreviewSurfaceImageWriter) {
            mPreviewSurfaceImageWriter = new ImageWriter.Builder(
                    mPreviewOutputSurfaceConfig.getSurface())
                    .setImageFormat(mPreviewOutputSurfaceConfig.getImageFormat())
                    .setMaxImages(MAX_NUM_IMAGES)
                    .build();
        }
    }

    @Override
    public void onCaptureSessionEnd() {
        mOnCaptureSessionEndStarted.set(true);
        if (mPreviewImageReader != null) {
            mPreviewImageReader.setOnImageAvailableListener(null, null);
        }
        if (mRequestProcessor != null) {
            mRequestProcessor.abortCaptures();
        }
        mRequestProcessor = null;
    }

    @Override
    public int startRepeating(@NonNull Executor executor,
            @NonNull CaptureCallback captureCallback) {
        List<Integer> outputConfigIds = new ArrayList<>(List.of(PREVIEW_OUTPUT_ID));

        RequestProcessor.Request requestRes;
        requestRes = new RequestProcessor.Request(outputConfigIds, convertParameterMapToList(),
                CameraDevice.TEMPLATE_PREVIEW);

        final int seqId = mNextCaptureSequenceId.getAndIncrement();

        RequestProcessor.RequestCallback resCallback = new RequestProcessor.RequestCallback() {

            @Override
            public void onCaptureStarted(RequestProcessor.Request request,
                    long frameNumber, long timestamp) {
                if (!mOnCaptureSessionEndStarted.get()) {
                    captureCallback.onCaptureStarted(seqId, timestamp);
                }
            }

            @Override
            public void onCaptureProgressed(RequestProcessor.Request request,
                    CaptureResult partialResult) {
            }

            @Override
            public void onCaptureCompleted(RequestProcessor.Request request,
                    TotalCaptureResult totalCaptureResult) {
                if (!mOnCaptureSessionEndStarted.get()) {
                    addCaptureResultKeys(seqId, totalCaptureResult, captureCallback, request);
                    captureCallback.onCaptureProcessStarted(seqId);
                }
            }

            @Override
            public void onCaptureFailed(RequestProcessor.Request request,
                    CaptureFailure captureFailure) {
                if (!mOnCaptureSessionEndStarted.get()) {
                    captureCallback.onCaptureFailed(seqId, captureFailure.getReason());
                }
            }

            @Override
            public void onCaptureBufferLost(RequestProcessor.Request request,
                    long frameNumber, int outputStreamId) {
                if (!mOnCaptureSessionEndStarted.get()) {
                    captureCallback.onCaptureFailed(seqId, CaptureFailure.REASON_ERROR);
                }
            }

            @Override
            public void onCaptureSequenceCompleted(int sequenceId, long frameNumber) {
                if (!mOnCaptureSessionEndStarted.get()) {
                    captureCallback.onCaptureSequenceCompleted(seqId);
                }
            }

            @Override
            public void onCaptureSequenceAborted(int sequenceId) {
                if (!mOnCaptureSessionEndStarted.get()) {
                    captureCallback.onCaptureSequenceAborted(seqId);
                }
            }
        };

        try {
            mRequestProcessor.setRepeating(requestRes, executor, resCallback);
        } catch(CameraAccessException e) {
            return -1;
        }

        return seqId;
    }

    private void addCaptureResultKeys(
        @NonNull int seqId,
        @NonNull TotalCaptureResult result,
        @NonNull CaptureCallback captureCallback,
        @NonNull RequestProcessor.Request request) {

        Long shutterTimestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
        if (shutterTimestamp != null) {

            List<CaptureResult.Key> captureResultKeys =
                    mAdvancedExtender.getAvailableCaptureResultKeys(mCameraId);
            HashMap<CaptureResult.Key, Object> captureResults = new HashMap<>();
            if (captureResultKeys != null) {
                for (CaptureResult.Key key : captureResultKeys) {
                    if (result.get(key) != null) {
                        captureResults.put(key, result.get(key));
                    }
                }
            }

            // Always preserve standard JPEG metadata for the framework's JPEG compiler
            copyStandardJpegResultKeys(result, captureResults);

            // Hook for custom/conditional key injection (e.g. Selfie Path data)
            customizeCaptureResults(captureResults, shutterTimestamp);

            captureCallback.onCaptureCompleted(shutterTimestamp, seqId, captureResults);
        }
    }

    private void customizeCaptureResults(
            @NonNull Map<CaptureResult.Key, Object> captureResults, long shutterTimestamp) {
        // Inject the mock selfie segmentation path data only for the Selfie extension!
        if (mExtensionType == CameraExtensionCharacteristics.EXTENSION_SELFIE_SEGMENTATION) {
            float[] mockPathData = generateMockPathData(shutterTimestamp);
            captureResults.put(CaptureResult.EXTENSION_SELFIE_SEGMENTATION_PATH_DATA, mockPathData);
        }
    }

    private float[] generateMockPathData(long timestampNs) {
        if (mPreviewOutputSurfaceConfig == null) {
            return new float[0];
        }

        float width = mPreviewOutputSurfaceConfig.getSize().getWidth();
        float height = mPreviewOutputSurfaceConfig.getSize().getHeight();

        float scaleY = height / 480.0f;

        float t = (float) (timestampNs % 5000000000L) / 5000000000L;
        float angle = t * 2.0f * (float) Math.PI;
        float radius = 50.0f * (float) (1.0 + 0.2 * Math.sin(angle * 3.0));

        float centerX = width / 2.0f + 100.0f * (float) Math.cos(angle);
        float centerY = height / 2.0f + 80.0f * (float) Math.sin(angle);

        // TODO: b/517988641 - add detailed segmentation path documentation. We should mention
        // that the path we are receiving is defined within the boundaries of the preview output
        // and specifically how the coordinates are defined where is the origin (0,0) the maximum
        // dimensions and so on.
        List<Float> pathList = new ArrayList<>();

        // 1. MOVE_TO center top
        pathList.add(0.0f); // MOVE_TO verb
        pathList.add(centerX);
        pathList.add((centerY - radius) * scaleY);

        // 2-9. CUBIC_TO segments for circle
        float kappa = 0.5522848f; // Control point offset for circle
        float ctrlDist = radius * kappa;

        // Quad 1: Top-Right
        pathList.add(4.0f); // CUBIC_TO verb
        pathList.add(centerX + ctrlDist);
        pathList.add((centerY - radius) * scaleY);
        pathList.add(centerX + radius);
        pathList.add((centerY - ctrlDist) * scaleY);
        pathList.add(centerX + radius);
        pathList.add(centerY * scaleY);

        // Quad 2: Bottom-Right
        pathList.add(4.0f);
        pathList.add(centerX + radius);
        pathList.add((centerY + ctrlDist) * scaleY);
        pathList.add(centerX + ctrlDist);
        pathList.add((centerY + radius) * scaleY);
        pathList.add(centerX);
        pathList.add((centerY + radius) * scaleY);

        // 10. CLOSE
        pathList.add(5.0f); // CLOSE verb

        // Convert List<Float> to float[]
        float[] pathData = new float[pathList.size()];
        for (int i = 0; i < pathList.size(); i++) {
            pathData[i] = pathList.get(i);
        }

        return pathData;
    }

    private List<Pair<CaptureRequest.Key, Object>> convertParameterMapToList() {
        List<Pair<CaptureRequest.Key, Object>> mParametersList = new ArrayList<>();

        synchronized(mParametersLock) {
            for (Map.Entry<CaptureRequest.Key, Object> entry : mParametersMap.entrySet()) {
                CaptureRequest.Key key = entry.getKey();
                Object value = entry.getValue();
                Pair<CaptureRequest.Key, Object> pair = new Pair<>(key, value);
                mParametersList.add(pair);
            }
        }

        return mParametersList;
    }

    @Override
    public void stopRepeating() {
        mRequestProcessor.stopRepeating();
    }

    @Override
    public int startMultiFrameCapture(@NonNull Executor executor,
            @NonNull CaptureCallback captureCallback) {
        return startCapture(false /*isPostviewRequested*/, executor, captureCallback);
    }

    @FlaggedApi(Flags.FLAG_EFV_CAPTURE_LATENCY)
    @Override
    public int startMultiFrameCapture(boolean isPostviewRequested,
            @NonNull Executor executor, @NonNull CaptureCallback callback) {
        return startCapture(isPostviewRequested, executor, callback);
    }

    @FlaggedApi(Flags.FLAG_EFV_CAPTURE_LATENCY)
    @androidx.annotation.Nullable
    @Override
    public CaptureLatencyInfo getRealtimeStillCaptureLatency() {
        return null;
    }

    private int startCapture(boolean isPostviewRequested,
            @NonNull Executor executor,
            @NonNull CaptureCallback captureCallback) {
        List<Integer> outputConfigIds = new ArrayList<>(List.of(CAPTURE_OUTPUT_ID));
        if (isPostviewRequested) {
            outputConfigIds.add(POSTVIEW_OUTPUT_ID);
        }

        RequestProcessor.Request requestRes;
        requestRes = new RequestProcessor.Request(outputConfigIds, convertParameterMapToList(),
                CameraDevice.TEMPLATE_PREVIEW);

        final int seqId = mNextCaptureSequenceId.getAndIncrement();

        RequestProcessor.RequestCallback resCallback = new RequestProcessor.RequestCallback() {

            @Override
            public void onCaptureStarted(RequestProcessor.Request request,
                    long frameNumber, long timestamp) {
                captureCallback.onCaptureStarted(seqId, timestamp);
            }

            @Override
            public void onCaptureProgressed(RequestProcessor.Request request,
                    CaptureResult partialResult) {
            }

            @Override
            public void onCaptureCompleted(RequestProcessor.Request request,
                    TotalCaptureResult totalCaptureResult) {
                addCaptureResultKeys(seqId, totalCaptureResult, captureCallback, request);
            }

            @Override
            public void onCaptureFailed(RequestProcessor.Request request,
                    CaptureFailure captureFailure) {
                captureCallback.onCaptureFailed(seqId, captureFailure.getReason());
            }

            @Override
            public void onCaptureBufferLost(RequestProcessor.Request request,
                    long frameNumber, int outputStreamId) {
                captureCallback.onCaptureFailed(seqId, CaptureFailure.REASON_ERROR);
            }

            @Override
            public void onCaptureSequenceCompleted(int sequenceId, long frameNumber) {
                captureCallback.onCaptureSequenceCompleted(seqId);
                if (Flags.efvCaptureLatency()) {
                    captureCallback.onCaptureProcessProgressUpdated(100);
                }
            }

            @Override
            public void onCaptureSequenceAborted(int sequenceId) {
                captureCallback.onCaptureSequenceAborted(seqId);
            }
        };

        try {
            mRequestProcessor.submit(requestRes, executor, resCallback);
        } catch(CameraAccessException e) {
            return -1;
        }

        captureCallback.onCaptureProcessStarted(seqId);
        return seqId;
    }

    private List<Pair<CaptureRequest.Key, Object>>
            getTriggersRequestKeys(@NonNull CaptureRequest captureRequest) {
        List<Pair<CaptureRequest.Key, Object>> parameters = new ArrayList<>();
        List<CaptureRequest.Key> availableRequestKeys =
                mAdvancedExtender.getAvailableCaptureRequestKeys(mCameraId);

        for (CaptureRequest.Key<?> key : captureRequest.getKeys()) {
            if (availableRequestKeys.contains(key)) {
                Object value = captureRequest.get(key);
                parameters.add(new Pair<>(key, value));
            }
        }

        return parameters;
    }

    @Override
    public int startTrigger(@NonNull CaptureRequest captureRequest,
            @NonNull Executor executor, @NonNull CaptureCallback captureCallback) {
        List<Integer> outputConfigIds = new ArrayList<>(List.of(PREVIEW_OUTPUT_ID));

        RequestProcessor.Request requestRes = new RequestProcessor.Request(outputConfigIds,
                getTriggersRequestKeys(captureRequest), CameraDevice.TEMPLATE_PREVIEW);

        final int seqId = mNextCaptureSequenceId.getAndIncrement();

        RequestProcessor.RequestCallback resCallback = new RequestProcessor.RequestCallback() {

            @Override
            public void onCaptureStarted(RequestProcessor.Request request,
                    long frameNumber, long timestamp) {
                captureCallback.onCaptureStarted(seqId, timestamp);
            }

            @Override
            public void onCaptureProgressed(RequestProcessor.Request request,
                    CaptureResult partialResult) {
            }

            @Override
            public void onCaptureCompleted(RequestProcessor.Request request,
                    TotalCaptureResult totalCaptureResult) {
                addCaptureResultKeys(seqId, totalCaptureResult, captureCallback, request);
            }

            @Override
            public void onCaptureFailed(RequestProcessor.Request request,
                    CaptureFailure captureFailure) {
                captureCallback.onCaptureFailed(seqId, captureFailure.getReason());
            }

            @Override
            public void onCaptureBufferLost(RequestProcessor.Request request,
                    long frameNumber, int outputStreamId) {
                captureCallback.onCaptureFailed(seqId, CaptureFailure.REASON_ERROR);
            }

            @Override
            public void onCaptureSequenceCompleted(int sequenceId, long frameNumber) {
                captureCallback.onCaptureSequenceCompleted(seqId);
            }

            @Override
            public void onCaptureSequenceAborted(int sequenceId) {
                captureCallback.onCaptureSequenceAborted(seqId);
            }
        };

        try {
            mRequestProcessor.submit(requestRes, executor, resCallback);
        } catch(CameraAccessException e) {
            return -1;
        }

        captureCallback.onCaptureProcessStarted(seqId);
        return seqId;
    }

    @Override
    public void setParameters(@NonNull CaptureRequest captureRequest) {
        synchronized (mParametersLock) {
            List<CaptureRequest.Key> availableKeys =
                    mAdvancedExtender.getAvailableCaptureRequestKeys(mCameraId);
            for (CaptureRequest.Key<?> key : captureRequest.getKeys()) {
                if ((availableKeys != null && availableKeys.contains(key))
                        || isStandardJpegKey(key)) {
                    mParametersMap.put(key, captureRequest.get(key));
                }
            }
        }
    }

    private boolean isStandardJpegKey(CaptureRequest.Key<?> key) {
        return key.equals(CaptureRequest.JPEG_QUALITY) ||
               key.equals(CaptureRequest.JPEG_ORIENTATION) ||
               key.equals(CaptureRequest.JPEG_THUMBNAIL_QUALITY) ||
               key.equals(CaptureRequest.JPEG_THUMBNAIL_SIZE);
    }

    private void copyStandardJpegResultKeys(TotalCaptureResult result,
            Map<CaptureResult.Key, Object> captureResults) {
        CaptureResult.Key<?>[] jpegKeys = new CaptureResult.Key<?>[] {
            CaptureResult.JPEG_QUALITY,
            CaptureResult.JPEG_ORIENTATION,
            CaptureResult.JPEG_THUMBNAIL_QUALITY,
            CaptureResult.JPEG_THUMBNAIL_SIZE
        };
        for (CaptureResult.Key<?> key : jpegKeys) {
            Object value = result.get(key);
            if (value != null) {
                captureResults.put(key, value);
            }
        }
    }

    private class ImageListener implements ImageReader.OnImageAvailableListener {

        private final Object mLock = new Object();
        private AtomicBoolean mProcessing = new AtomicBoolean(false);
        private Handler backgroundHandler;
        private HandlerThread handlerThread;

        public ImageListener() {
            handlerThread = new HandlerThread("ImageProcessingThread");
            handlerThread.start();
            backgroundHandler = new Handler(handlerThread.getLooper());
        }

        void close() {
            if (handlerThread != null) {
                handlerThread.quitSafely();
            }
        }

        @Override
        public void onImageAvailable(ImageReader reader) {

            Image image = reader.acquireNextImage();
            if (image == null) {
                return;
            }

            // If processing is ongoing, drop the image and return
            if (mProcessing.get()) {
                Log.w(TAG, "Dropping image due to ongoing processing");
                image.close();
                return;
            }
            mProcessing.set(true);

            backgroundHandler.post(() -> {
                processAndQueueImage(image);
            });
        }

        private void processAndQueueImage(Image image) {
            try {
                if (image != null) {
                    // Process the image here if needed
                    synchronized (mLockPreviewSurfaceImageWriter) {
                        if (mPreviewSurfaceImageWriter != null) {
                            mPreviewSurfaceImageWriter.queueInputImage(image);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Output surface likely abandoned, dropping buffer!");
            } finally {
                if (image != null) {
                    image.close();
                }
                mProcessing.set(false);
            }
        }
    }
}
