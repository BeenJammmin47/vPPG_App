package com.example.ece420_vppg;

import android.Manifest;
import android.content.pm.PackageManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.OptIn;
import androidx.appcompat.app.AppCompatActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.camera2.interop.Camera2CameraControl;
import androidx.camera.camera2.interop.CaptureRequestOptions;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.ResolutionInfo;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import android.util.Range;
import android.util.Size;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.nio.ByteBuffer;

import android.content.res.ColorStateList;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.switchmaterial.SwitchMaterial;
import com.google.common.util.concurrent.ListenableFuture;


public class MainActivity extends AppCompatActivity {

    // Loads the C++ library once when this class is first used.
    // Same as the Kotlin `companion object { init { System.loadLibrary(...) } }`.
    static {
        System.loadLibrary("ece420_vppg");
    }

    // JNI function implemented in C++. Kotlin wrote `external fun testNative(): Int`.
    public native int testNative();
    public native void addSamples(double[] intensities);
    public native double[] getLatestResult();
    public native void resetBuffers();   // clears the C++ 15 s buffers + last result

    // Views we need to touch from code (found by their android:id in the XML layout).
    private PreviewView previewView;
    private TextView permissionText;
    private TextView fpsText;
    private TextView bpmText;
    private TextView confidenceText;
    private TextView sourceText;
    private TextView snrText;
    private TextView bpmStatusText;
    private SwitchMaterial flashlightSwitch;
    private SwitchMaterial exposureSwitch;

    // The bound camera. Null until CameraX finishes starting up.
    private Camera camera;

    // Background thread for frame processing
    private ExecutorService cameraExecutor;

    // Variables for measuring FPS
    private int frameCount = 0;
    private long startTime = 0;

    private IntensityPlotView intensityPlot;

    // ---- Start/Stop measurement state ----
    private MaterialButton startStopButton;

    // What the button shows. Only touched on the main (UI) thread.
    private boolean measuring = false;

    // Gate checked by the camera thread before sending samples to C++.
    // volatile: written on one thread, read on another, so every thread sees the latest value.
    private volatile boolean recording = false;

    // Samples sent to C++ since Start (camera thread only). Used for the countdown.
    private int samplesSinceStart = 0;

    // C++ needs a full buffer before the first estimate: BUFFER_SIZE in vppg_dsp.cpp
    // (15 s * 30 FPS = 450). Keep these in sync if the buffer length changes.
    private static final int FIRST_ESTIMATE_SAMPLES = 450;
    private static final int ASSUMED_FPS = 30;

    // Handles the camera-permission pop-up. This replaces Compose's
    // rememberLauncherForActivityResult. The lambda runs when the user answers.
    private final ActivityResultLauncher<String> permissionLauncher =
            registerForActivityResult(
                    new ActivityResultContracts.RequestPermission(),
                    granted -> {
                        showCameraUi(granted);
                        if (granted) {
                            startCamera();
                        }
                    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {

        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);   // inflate the XML UI
        cameraExecutor = Executors.newSingleThreadExecutor();

        // Call into the C++ code, exactly like the Kotlin version did.
        int bpm = testNative();
        Log.d("vPPG", "Native C++ BPM: " + bpm);

        // Grab the views from the layout.
        previewView = findViewById(R.id.previewView);
        permissionText = findViewById(R.id.permissionText);
        flashlightSwitch = findViewById(R.id.flashlightSwitch);
        exposureSwitch = findViewById(R.id.exposureSwitch);
        fpsText = findViewById(R.id.fpsText);
        intensityPlot = findViewById(R.id.intensityPlot);
        bpmText = findViewById(R.id.bpmText);
        confidenceText = findViewById(R.id.confidenceText);
        sourceText = findViewById(R.id.sourceText);
        snrText = findViewById(R.id.snrText);
        bpmStatusText = findViewById(R.id.bpmStatusText);
        startStopButton = findViewById(R.id.startStopButton);

        // Start/Stop button: toggles between measuring and stopped.
        startStopButton.setOnClickListener(v -> {
            if (measuring) {
                stopMeasurement();
            } else {
                startMeasurement();
            }
        });

        // Flashlight toggle (Compose: Switch onCheckedChange -> enableTorch).
        flashlightSwitch.setOnCheckedChangeListener((button, isChecked) -> {
            if (camera != null) {
                camera.getCameraControl().enableTorch(isChecked);
            }
        });

        // Exposure-lock toggle.
        exposureSwitch.setOnCheckedChangeListener((button, isChecked) -> setExposureLock(isChecked));

        // Ask for the camera permission if we don't have it yet.
        if (hasCameraPermission()) {
            showCameraUi(true);
            startCamera();
        } else {
            showCameraUi(false);
            permissionLauncher.launch(Manifest.permission.CAMERA);
        }
    }

    private boolean hasCameraPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    // Shows the live preview when permission is granted, otherwise the message.
    private void showCameraUi(boolean granted) {
        previewView.setVisibility(granted ? View.VISIBLE : View.GONE);
        permissionText.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    private void startCamera() {

        ListenableFuture<ProcessCameraProvider> future =
                ProcessCameraProvider.getInstance(this);

        future.addListener(() -> {
            try {
                ProcessCameraProvider cameraProvider = future.get();

                // Force BOTH camera streams (preview + analysis) to the same 4:3 aspect ratio,
                // so the image on screen and the frames we measure show the same field of view.
                // FALLBACK_AUTO: if a camera can't do 4:3, CameraX picks the closest it can.
                AspectRatioStrategy sameAspect =
                        AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY;

                // Preview: 4:3, highest resolution available (default)
                ResolutionSelector previewSelector = new ResolutionSelector.Builder()
                        .setAspectRatioStrategy(sameAspect)
                        .build();

                // Analysis: 4:3 at 640x480 (keeps per-frame RGBA conversion cheap)
                ResolutionSelector analysisSelector = new ResolutionSelector.Builder()
                        .setAspectRatioStrategy(sameAspect)
                        .setResolutionStrategy(new ResolutionStrategy(
                                new Size(640, 480),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                        .build();

                // Camera preview
                Preview preview = new Preview.Builder()
                        .setResolutionSelector(previewSelector)
                        // target 30 FPS
                        .setTargetFrameRate(new Range<>(30, 30))
                        .build();

                preview.setSurfaceProvider(
                        previewView.getSurfaceProvider()
                );

                // Camera frame analysis
                ImageAnalysis imageAnalysis = new ImageAnalysis.Builder()
                        .setResolutionSelector(analysisSelector)
                        .setBackpressureStrategy(
                                // Keeps preview response by dropping older frames if needed
                                // Does not guarantee 30 FPS
                                ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST
                        )
                        .setOutputImageFormat(
                                // CameraX provides info in YUV format, request it in RGBA instead
                                // Bytes 0,1,2,3: alpha, red, green, blue
                                ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888
                        )
                        .build();

                // Analyze each incoming frame
                imageAnalysis.setAnalyzer(cameraExecutor, image -> {

                    try {
                        processFrame(image);
                    } finally {
                        // Release frame so CameraX can provide the next one
                        image.close();
                    }

                });

                // Bind preview and analysis to camera
                cameraProvider.unbindAll();

                camera = cameraProvider.bindToLifecycle(
                        this,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalysis
                );

                // Log what CameraX actually chose, to confirm both streams are 4:3.
                // View in Logcat with the filter tag:vPPG
                logResolution("Preview", preview.getResolutionInfo());
                logResolution("Analysis", imageAnalysis.getResolutionInfo());

                // Enable camera controls
                flashlightSwitch.setEnabled(
                        camera.getCameraInfo().hasFlashUnit()
                );

                exposureSwitch.setEnabled(true);

                // Camera is ready, so measurements can start
                startStopButton.setEnabled(true);

            } catch (Exception e) {
                Log.e("vPPG", "Camera initialization failed", e);
            }

        }, ContextCompat.getMainExecutor(this));
    }

    // Start: clear old data, then begin sending samples to C++.
    private void startMeasurement() {
        measuring = true;

        // Queue the reset on the camera thread instead of calling it here.
        // cameraExecutor runs one task at a time, so this happens BETWEEN two frames
        // and can never collide with addSamples(). recording only turns on after the
        // reset, so no old data or old result can leak into the new measurement.
        cameraExecutor.execute(() -> {
            resetBuffers();
            samplesSinceStart = 0;
            recording = true;
        });

        // Button turns red "Stop"
        startStopButton.setText("Stop");
        startStopButton.setBackgroundTintList(ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.monitor_red)));
        startStopButton.setTextColor(ContextCompat.getColor(this, R.color.white));

        // Clear the tiles for the new measurement
        bpmText.setText("-- BPM");
        confidenceText.setText("--%");
        sourceText.setText("ROI --");
        sourceText.setTextColor(ContextCompat.getColor(this, R.color.monitor_text));
        snrText.setText("-- dB");
        bpmStatusText.setText(collectingMessage(0));
    }

    // Stop: stop sending samples, keep the last reading on screen.
    private void stopMeasurement() {
        measuring = false;
        recording = false;

        // Button back to green "Start"
        startStopButton.setText("Start");
        startStopButton.setBackgroundTintList(ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.monitor_green)));
        startStopButton.setTextColor(ContextCompat.getColor(this, R.color.black));

        // Tiles are left as they are, so the final result can still be read.
        bpmStatusText.setText("Stopped");
    }

    // "Collecting data… 9 s left" while the 15 s buffer is filling.
    private String collectingMessage(int samples) {
        int samplesLeft = Math.max(0, FIRST_ESTIMATE_SAMPLES - samples);
        int secondsLeft = (int) Math.ceil((double) samplesLeft / ASSUMED_FPS);
        return "Collecting data… " + secondsLeft + " s left";
    }

    // Prints a stream's resolution, aspect ratio, and rotation to Logcat.
    private void logResolution(String name, ResolutionInfo info) {
        if (info == null) {
            Log.d("vPPG", name + " resolution: not available yet");
            return;
        }
        Size size = info.getResolution();
        Log.d("vPPG", String.format(java.util.Locale.US,
                "%s resolution: %dx%d (aspect %.3f, 4:3 = 1.333), rotation %d deg",
                name, size.getWidth(), size.getHeight(),
                (double) size.getWidth() / size.getHeight(),
                info.getRotationDegrees()));
    }

    // Locks/unlocks auto-exposure via the Camera2 interop layer.
    // @OptIn is Java's equivalent of Kotlin's @OptIn(ExperimentalCamera2Interop::class).
    @OptIn(markerClass = ExperimentalCamera2Interop.class)
    private void setExposureLock(boolean locked) {
        if (camera == null) {
            return;
        }
        CaptureRequestOptions options = new CaptureRequestOptions.Builder()
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, locked)
                .build();
        Camera2CameraControl.from(camera.getCameraControl())
                .setCaptureRequestOptions(options);
    }

    private void processFrame(ImageProxy image) {

        // call ROI extraction
        extractROI(image);

        // Get image dimensions
        int width = image.getWidth();
        int height = image.getHeight();

        // Get frame timestamp
        long timestamp = image.getImageInfo().getTimestamp();

        if (startTime == 0) {
            startTime = timestamp;
        }

        frameCount++;

        // Convert nanoseconds to seconds
        double elapsedTime = (timestamp - startTime) / 1e9;

        // Update FPS approximately once per second
        if (elapsedTime >= 1.0) {

            double fps = (frameCount - 1) / elapsedTime;

            Log.d("vPPG",
                    "Frame Size: " + width + "x" + height
                            + " | FPS: " + fps
            );

            // Update UI on main thread
            runOnUiThread(() -> {
                fpsText.setText(
                        String.format(java.util.Locale.US, "FPS: %.1f", fps)
                );
            });

            // Reset FPS counter
            frameCount = 0;
            startTime = 0;
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        if (cameraExecutor != null) {
            cameraExecutor.shutdown();
        }
    }

    private void extractROI(ImageProxy image) {

        // get ROI dimension
        int width = image.getWidth();
        int height = image.getHeight();

        // define 20x20 ROI
        int roiSize = 20;

        // relative ROI positions
        float[][] positions = {
                {0.50f, 0.50f}, // ROI 1, center
                {0.15f, 0.15f}, // ROI 2, top-left
                {0.85f, 0.15f}, // ROI 3, top-right
                {0.15f, 0.85f}, // ROI 4, bottom-left
                {0.85f, 0.85f}  // ROI 5, bottom-right
        };

        // array holds one weighted average for each ROI
        double[] averages = new double[5];

        // get image RGBA data
        ImageProxy.PlaneProxy plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();

        // get memory layout
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();

        // process each ROI
        for (int i = 0; i < 5; i++){

            // calculate centers and start/end locations
            int centerX = Math.round(positions[i][0] * width);
            int centerY = Math.round(positions[i][1] * height);
            int xStart = centerX - roiSize / 2;
            int yStart = centerY - roiSize / 2;
            int xEnd = xStart + roiSize;
            int yEnd = yStart + roiSize;

            // initialize sums. not using blue since we are not using blue in our weightedAvg
            double redSum = 0;
            double greenSum = 0;

            // calculate the average in this ROI
            for (int y = yStart; y < yEnd; y++){
                for (int x = xStart; x < xEnd; x++){

                    // find the pixel in the ROI
                    int pixelOffset = y * rowStride + x * pixelStride;

                    // RGBA byte ordering
                    int r = buffer.get(pixelOffset) & 0xFF;
                    int g = buffer.get(pixelOffset + 1) & 0xFF;

                    redSum += r;
                    greenSum += g;
                }
            }

            // get total ROI pixel size
            int pixels = roiSize * roiSize;

            // calculate averages
            double redAvg = redSum / pixels;
            double greenAvg = greenSum / pixels;

            // write weighted average onto averages array
            // research paper we based this off of uses 0.67R + 0.33G weights,
            // after testing we deciedd to use 0.90R + 0.10G
            averages[i] = 0.9 * redAvg + 0.1 * greenAvg;
        }

        // send all the averages to the plot (always, even when stopped,
        // so the signal can be checked before pressing Start)
        runOnUiThread(() -> {
            intensityPlot.addSample(averages);
        });

        // only measure BPM between Start and Stop
        if (!recording) {
            return;
        }

        // add 5 ROI intensities to buffers
        addSamples(averages);
        samplesSinceStart++;

        double[] result = getLatestResult();
        int samples = samplesSinceStart;   // copy for the UI thread

        if (result != null && result.length == 5) {
            runOnUiThread(() -> updateBPMDisplay(result, samples));
        }
    }

    private void updateBPMDisplay(double[] result, int samples){

        // A frame that was mid-processing when Stop was pressed can still arrive here.
        // Ignore it so it doesn't overwrite "Stopped" or the final reading.
        if (!measuring) {
            return;
        }

        if (result == null || result.length != 5){
            return;
        }

        boolean valid = result[4] == 1.0;

        if (!valid){
            bpmText.setText("-- BPM");
            confidenceText.setText(" --%");
            sourceText.setText("ROI -- ");
            sourceText.setTextColor(ContextCompat.getColor(this, R.color.monitor_text));
            snrText.setText("-- dB");

            // Buffer still filling -> countdown. Buffer full but no result -> bad signal.
            if (samples < FIRST_ESTIMATE_SAMPLES) {
                bpmStatusText.setText(collectingMessage(samples));
            } else {
                bpmStatusText.setText("No reliable signal – hold still, check lighting");
            }
            return;
        }

        bpmText.setText(String.format(java.util.Locale.US, "%.0f BPM", result[0])
        );

        confidenceText.setText(
                String.format(java.util.Locale.US,
                        "%.1f%%", result[1])
        );

        sourceText.setText(
                String.format(java.util.Locale.US,
                        "ROI %.0f", result[2])
        );
        // color the SOURCE value like that ROI's line on the plot
        sourceText.setTextColor(IntensityPlotView.roiColor((int) Math.round(result[2])));

        snrText.setText(
                String.format(java.util.Locale.US,
                        "%.1f dB", result[3])
        );

        bpmStatusText.setText("Heart rate detected");
    }
}
