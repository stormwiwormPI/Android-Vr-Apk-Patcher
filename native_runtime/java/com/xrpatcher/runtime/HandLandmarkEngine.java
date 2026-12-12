package com.xrpatcher.runtime;

import android.content.Context;
import android.graphics.Bitmap;
import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;
import java.util.ArrayList;
import java.util.List;

/**
 * Thin wrapper around MediaPipe's HandLandmarker (21 landmarks per hand). Kept in its own class so
 * that if the MediaPipe classes / native library / model are missing from the patched APK, only this
 * class fails to load and PhoneXrOverlay falls back to its colour-based tracker.
 */
final class HandLandmarkEngine {

    /** Model injected into the patched APK's assets by the patcher. */
    static final String MODEL_ASSET = "xr_patcher/hand_landmarker.task";

    static final class Hand {
        final float[] x = new float[21]; // normalized 0..1 in the supplied bitmap
        final float[] y = new float[21];
        final float[] z = new float[21];
        /** MediaPipe label ("Left"/"Right"), which assumes a MIRRORED image; our frames are not mirrored. */
        String label = "";
        float score = 0f;
    }

    private final HandLandmarker landmarker;

    private HandLandmarkEngine(HandLandmarker landmarker) {
        this.landmarker = landmarker;
    }

    /** @return null when MediaPipe or the model is not available in this APK. */
    static HandLandmarkEngine tryCreate(Context ctx) {
        try {
            BaseOptions base = BaseOptions.builder().setModelAssetPath(MODEL_ASSET).build();
            HandLandmarker.HandLandmarkerOptions opts = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.35f)
                .setMinHandPresenceConfidence(0.35f)
                .setMinTrackingConfidence(0.35f)
                .build();
            return new HandLandmarkEngine(HandLandmarker.createFromOptions(ctx, opts));
        } catch (Throwable t) {
            return null;
        }
    }

    List<Hand> detect(Bitmap bitmap) {
        List<Hand> out = new ArrayList<>(2);
        try {
            MPImage image = new BitmapImageBuilder(bitmap).build();
            HandLandmarkerResult r = landmarker.detect(image);
            List<List<NormalizedLandmark>> all = r.landmarks();
            List<List<Category>> handed = r.handedness();
            for (int i = 0; i < all.size(); i++) {
                List<NormalizedLandmark> lms = all.get(i);
                if (lms == null || lms.size() < 21) continue;
                Hand h = new Hand();
                for (int k = 0; k < 21; k++) {
                    NormalizedLandmark lm = lms.get(k);
                    h.x[k] = lm.x();
                    h.y[k] = lm.y();
                    h.z[k] = lm.z();
                }
                if (handed != null && i < handed.size() && handed.get(i) != null && !handed.get(i).isEmpty()) {
                    Category c = handed.get(i).get(0);
                    String name = c.categoryName();
                    h.label = name != null ? name : "";
                    h.score = c.score();
                }
                out.add(h);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    void close() {
        try { landmarker.close(); } catch (Throwable ignored) {}
    }
}
