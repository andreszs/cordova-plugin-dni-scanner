package com.crediser.plugins.dniscanner;

import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;

final class FrameAnalyzer implements ImageAnalysis.Analyzer {
    private static final String TAG = "DniScanner";
    interface Listener {
        void onAnalysis(AnalysisResult result, int frameWidth, int frameHeight);
        void onAnalysisFailure(Throwable error);
    }

    private final ScannerConfig config;
    private final TemporalDocumentTracker tracker;
    private final Listener listener;
    private long lastAnalysisMs;
    private volatile boolean enabled = true;
    private volatile boolean resetPending;

    FrameAnalyzer(ScannerConfig config, ScanChecks checks, DetectionRegion detectionRegion,
                  Listener listener) {
        this.config = config;
        this.listener = listener;
        this.tracker = new TemporalDocumentTracker(config, checks, detectionRegion);
    }

    @Override
    public void analyze(@NonNull ImageProxy image) {
        if (resetPending) {
            // Applied on the analysis thread so callers never block on a frame
            // that is still being processed.
            resetPending = false;
            tracker.reset();
        }
        long now = SystemClock.elapsedRealtime();
        if (!enabled || now - lastAnalysisMs < config.analysisIntervalMs) {
            image.close();
            return;
        }
        lastAnalysisMs = now;
        try {
            LumaFrame frame = LumaExtractor.fromImageProxy(image, config.analysisMaxDimension);
            AnalysisResult result = tracker.update(frame, now);
            listener.onAnalysis(result, frame.width, frame.height);
        } catch (Throwable error) {
            tracker.reset();
            Log.e(TAG, "Frame analysis failed", error);
            listener.onAnalysisFailure(error);
        } finally {
            image.close();
        }
    }

    void setEnabled(boolean enabled) {
        if (!enabled) {
            resetPending = true;
        }
        this.enabled = enabled;
    }

    /** Releases native tracker buffers; call on the analysis executor. */
    void release() {
        resetPending = false;
        enabled = false;
        tracker.close();
    }
}
