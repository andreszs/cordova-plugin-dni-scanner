package com.crediser.plugins.dniscanner;

import android.graphics.PointF;

import org.opencv.android.OpenCVLoader;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfDouble;
import org.opencv.core.MatOfInt;
import org.opencv.core.MatOfPoint;
import org.opencv.core.MatOfPoint2f;
import org.opencv.core.Rect;
import org.opencv.core.Scalar;
import org.opencv.core.Size;
import org.opencv.imgproc.CLAHE;
import org.opencv.imgproc.Imgproc;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * OpenCV document engine adapted from the detection strategies used by DocShot
 * (MIT, Copyright 2026 Artem Shamsuarov) and the side-evidence/quality approach
 * used by Open Android Doc Scanner (Apache-2.0).
 *
 * This is deliberately DNI-specific: it produces several contour proposals,
 * verifies that all four physical sides have evidence and ranks the proposals
 * against the guide and the existing temporal track. It never synthesizes a
 * rectangle from four unrelated guide-aligned lines.
 */
final class OpenCvDocumentEngine {
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final float MIN_CANDIDATE_AREA = 0.10f;
    private static final float MAX_CANDIDATE_AREA = 0.92f;
    private static final float MIN_EDGE_SUPPORT = 0.41f;
    private static final float MIN_SIDE_EDGE_SUPPORT = 0.22f;
    private static final float MAX_PRIOR_DISTANCE = 0.14f;
    private static final float MIN_CANDIDATE_SOLIDITY = 0.55f;
    // A candidate needs quad area >= MIN_CANDIDATE_AREA and solidity
    // (contour area / quad area) >= MIN_CANDIDATE_SOLIDITY, so smaller contours
    // can never be accepted. Pruning them up-front only skips wasted work.
    private static final double MIN_PROPOSAL_AREA = MIN_CANDIDATE_AREA * MIN_CANDIDATE_SOLIDITY;
    private static final int EDGE_SAMPLES_PER_SIDE = 40;
    private static final int EDGE_SEARCH_RADIUS = 2;

    private final ScannerConfig config;
    private final DetectionRegion detectionRegion;

    OpenCvDocumentEngine(ScannerConfig config, DetectionRegion detectionRegion) {
        this.config = config;
        this.detectionRegion = detectionRegion;
        ensureInitialized();
    }

    private static void ensureInitialized() {
        if (INITIALIZED.get()) {
            return;
        }
        synchronized (INITIALIZED) {
            if (!INITIALIZED.get()) {
                if (!OpenCVLoader.initLocal()) {
                    throw new IllegalStateException("OpenCV could not be initialized");
                }
                INITIALIZED.set(true);
            }
        }
    }

    Mat gray(LumaFrame frame) {
        Mat gray = new Mat(frame.height, frame.width, CvType.CV_8UC1);
        gray.put(0, 0, frame.data);
        return gray;
    }

    DocumentDetection detect(LumaFrame frame, DocumentQuad prior) {
        Mat gray = gray(frame);
        try {
            return detect(gray, frame.width, frame.height, prior);
        } finally {
            gray.release();
        }
    }

    DocumentDetection detect(Mat gray, int width, int height, DocumentQuad prior) {
        List<Candidate> candidates = new ArrayList<>();
        MatOfDouble mean = new MatOfDouble();
        MatOfDouble deviation = new MatOfDouble();
        Core.meanStdDev(gray, mean, deviation);
        double average = mean.toArray()[0];
        double contrast = deviation.toArray()[0];
        mean.release();
        deviation.release();

        // Low-contrast and pale scenes start with DoG. Normal scenes use the
        // cheapest Canny pass first. Additional strategies are miss-only.
        if (contrast < 42.0 || average > 170.0) {
            collect(gray, width, height, prior, Strategy.DOG, candidates);
            if (!hasStrongCandidate(candidates)) {
                collect(gray, width, height, prior, Strategy.CLAHE, candidates);
            }
            if (!hasStrongCandidate(candidates)) {
                collect(gray, width, height, prior, Strategy.STANDARD, candidates);
            }
        } else {
            collect(gray, width, height, prior, Strategy.STANDARD, candidates);
            if (!hasStrongCandidate(candidates)) {
                collect(gray, width, height, prior, Strategy.DOG, candidates);
            }
            if (!hasStrongCandidate(candidates)) {
                collect(gray, width, height, prior, Strategy.ADAPTIVE, candidates);
            }
        }
        if (candidates.isEmpty()) {
            return null;
        }
        candidates.sort((a, b) -> Float.compare(b.score, a.score));
        Candidate best = candidates.get(0);
        float second = candidates.size() > 1 ? candidates.get(1).score : 0f;
        float ambiguityMargin = Math.max(0f, best.score - second);
        float confidence = clamp01(best.score * (0.82f + 0.18f * Math.min(1f, ambiguityMargin / 0.20f)));
        if (confidence < 0.40f) {
            return null;
        }
        return new DocumentDetection(
            best.quad,
            confidence,
            best.areaFraction,
            best.centerOffset,
            best.observedAspect
        );
    }

    private boolean hasStrongCandidate(List<Candidate> candidates) {
        for (Candidate candidate : candidates) {
            if (candidate.score >= 0.72f) {
                return true;
            }
        }
        return false;
    }

    private void collect(Mat gray, int width, int height, DocumentQuad prior,
                         Strategy strategy, List<Candidate> output) {
        Mat edges = preprocess(gray, strategy);
        Mat hierarchy = new Mat();
        List<MatOfPoint> contours = new ArrayList<>();
        try {
            // Copy the edge map to the Java heap once. Edge-support scoring samples
            // thousands of pixels per candidate; per-pixel Mat.get() calls cross JNI
            // and allocate on every lookup, which dominated detection time.
            EdgeMap edgeMap = EdgeMap.from(edges, width, height);
            // CHAIN_APPROX_SIMPLE only drops collinear chain points: area, perimeter,
            // hull and polygon approximation are unchanged, with far fewer points.
            Imgproc.findContours(edges, contours, hierarchy, Imgproc.RETR_LIST, Imgproc.CHAIN_APPROX_SIMPLE);
            List<ContourArea> proposals = new ArrayList<>();
            double pixels = width * (double) height;
            for (MatOfPoint contour : contours) {
                double area = Math.abs(Imgproc.contourArea(contour));
                if (area >= pixels * MIN_PROPOSAL_AREA && area <= pixels * MAX_CANDIDATE_AREA) {
                    proposals.add(new ContourArea(contour, area));
                }
            }
            proposals.sort((a, b) -> Double.compare(b.area, a.area));
            int count = Math.min(100, proposals.size());
            for (int index = 0; index < count; index++) {
                addContourCandidates(
                    proposals.get(index), edgeMap, width, height, prior, strategy, output
                );
            }
        } finally {
            for (MatOfPoint contour : contours) {
                contour.release();
            }
            hierarchy.release();
            edges.release();
        }
    }

    private Mat preprocess(Mat gray, Strategy strategy) {
        Mat result = new Mat();
        Mat smooth = new Mat();
        Mat kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, new Size(3, 3));
        try {
            switch (strategy) {
                case STANDARD:
                    Imgproc.GaussianBlur(gray, smooth, new Size(5, 5), 0);
                    Imgproc.Canny(smooth, result, 28, 88);
                    break;
                case DOG:
                    Mat small = new Mat();
                    Mat broad = new Mat();
                    try {
                        Imgproc.GaussianBlur(gray, small, new Size(3, 3), 0);
                        Imgproc.GaussianBlur(gray, broad, new Size(21, 21), 0);
                        Core.absdiff(small, broad, result);
                        Imgproc.threshold(result, result, 0, 255, Imgproc.THRESH_BINARY | Imgproc.THRESH_OTSU);
                    } finally {
                        small.release();
                        broad.release();
                    }
                    break;
                case CLAHE:
                    CLAHE clahe = Imgproc.createCLAHE(4.0, new Size(8, 8));
                    try {
                        clahe.apply(gray, smooth);
                        Imgproc.GaussianBlur(smooth, smooth, new Size(5, 5), 0);
                        Imgproc.Canny(smooth, result, 18, 58);
                    } finally {
                        clahe.collectGarbage();
                        clahe.clear();
                    }
                    break;
                case ADAPTIVE:
                    Imgproc.GaussianBlur(gray, smooth, new Size(5, 5), 0);
                    Imgproc.adaptiveThreshold(
                        smooth, result, 255, Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                        Imgproc.THRESH_BINARY, 51, 4
                    );
                    break;
            }
            Imgproc.morphologyEx(result, result, Imgproc.MORPH_CLOSE, kernel);
            return result;
        } finally {
            smooth.release();
            kernel.release();
        }
    }

    private void addContourCandidates(ContourArea contourArea, EdgeMap edges, int width, int height,
                                      DocumentQuad prior, Strategy strategy,
                                      List<Candidate> output) {
        MatOfPoint contour = contourArea.contour;
        MatOfInt indices = new MatOfInt();
        try {
            Imgproc.convexHull(contour, indices);
            org.opencv.core.Point[] boundary = contour.toArray();
            int[] hullIndices = indices.toArray();
            org.opencv.core.Point[] hull = new org.opencv.core.Point[hullIndices.length];
            for (int i = 0; i < hullIndices.length; i++) {
                hull[i] = boundary[hullIndices[i]];
            }
            propose(boundary, contourArea.area, edges, width, height, prior, strategy, output);
            propose(hull, contourArea.area, edges, width, height, prior, strategy, output);
        } finally {
            indices.release();
        }
    }

    private void propose(org.opencv.core.Point[] points, double contourArea, EdgeMap edges,
                         int width, int height, DocumentQuad prior, Strategy strategy,
                         List<Candidate> output) {
        if (points.length < 4) {
            return;
        }
        MatOfPoint2f curve = new MatOfPoint2f(points);
        MatOfPoint2f approximation = new MatOfPoint2f();
        try {
            double perimeter = Imgproc.arcLength(curve, true);
            for (double epsilon : new double[] { 0.012, 0.022, 0.035 }) {
                Imgproc.approxPolyDP(curve, approximation, perimeter * epsilon, true);
                if (approximation.total() != 4) {
                    continue;
                }
                MatOfPoint polygon = new MatOfPoint(approximation.toArray());
                boolean convex = Imgproc.isContourConvex(polygon);
                polygon.release();
                if (!convex) {
                    continue;
                }
                List<PointF> corners = new ArrayList<>(4);
                for (org.opencv.core.Point point : approximation.toArray()) {
                    corners.add(new PointF((float) point.x, (float) point.y));
                }
                DocumentQuad quad = DocumentQuad.ordered(corners);
                Candidate candidate = scoreCandidate(
                    quad, contourArea, edges, width, height, prior, strategy
                );
                if (candidate != null) {
                    addUnique(output, candidate, width, height);
                    break;
                }
            }
        } finally {
            curve.release();
            approximation.release();
        }
    }

    private Candidate scoreCandidate(DocumentQuad quad, double contourArea, EdgeMap edges,
                                     int width, int height, DocumentQuad prior,
                                     Strategy strategy) {
        if (quad == null || !validQuad(quad, width, height)) {
            return null;
        }
        if (detectionRegion != null && !detectionRegion.contains(quad, width, height)) {
            return null;
        }
        float areaFraction = quad.area() / (width * (float) height);
        if (areaFraction < MIN_CANDIDATE_AREA || areaFraction > MAX_CANDIDATE_AREA) {
            return null;
        }
        float averageWidth = (quad.topWidth() + quad.bottomWidth()) * 0.5f;
        float averageHeight = (quad.leftHeight() + quad.rightHeight()) * 0.5f;
        if (averageHeight < 8f) {
            return null;
        }
        float observedAspect = averageWidth / averageHeight;
        if (!DocumentShapeGate.accepts(quad, width, height)) {
            return null;
        }
        float[] sideSupports = edgeSupports(quad, edges);
        float edgeSupport = average(sideSupports);
        if (edgeSupport < MIN_EDGE_SUPPORT) {
            return null;
        }
        for (float sideSupport : sideSupports) {
            if (sideSupport < MIN_SIDE_EDGE_SUPPORT) {
                return null;
            }
        }
        float solidity = clamp01((float) (contourArea / Math.max(1.0, quad.area())));
        if (solidity < MIN_CANDIDATE_SOLIDITY) {
            return null;
        }
        PointF center = quad.center();
        float centerOffset = (float) Math.hypot(
            (center.x - width * 0.5f) / (width * 0.5f),
            (center.y - height * 0.5f) / (height * 0.5f)
        );
        float targetArea = detectionRegion == null
            ? 0.47f : detectionRegion.targetAreaFraction(width, height);
        float areaScore = clamp01(1f - Math.abs(areaFraction - targetArea) / Math.max(0.18f, targetArea));
        float aspectScore = clamp01(1f - Math.abs(observedAspect - config.expectedDocumentAspect) / 0.85f);
        float shapeScore = quad.rectangularityScore();
        float centerScore = clamp01(1f - centerOffset);
        float priorScore = 0.5f;
        if (prior != null) {
            float distance = quadDistance(prior, quad, width, height);
            if (distance > MAX_PRIOR_DISTANCE) {
                return null;
            }
            priorScore = clamp01(1f - distance / MAX_PRIOR_DISTANCE);
        }
        float score = 0.30f * edgeSupport
            + 0.17f * solidity
            + 0.15f * areaScore
            + 0.12f * aspectScore
            + 0.10f * shapeScore
            + 0.06f * centerScore
            + 0.10f * priorScore;
        if (strategy != Strategy.STANDARD) {
            // Enhanced preprocessing may expose faint edges, but never earns
            // confidence merely because it amplified them.
            score = Math.min(score, 0.90f);
        }
        return new Candidate(quad, score, areaFraction, centerOffset, observedAspect);
    }

    private void addUnique(List<Candidate> output, Candidate candidate, int width, int height) {
        for (int index = 0; index < output.size(); index++) {
            Candidate existing = output.get(index);
            if (quadDistance(existing.quad, candidate.quad, width, height) < 0.018f) {
                if (candidate.score > existing.score) {
                    output.set(index, candidate);
                }
                return;
            }
        }
        output.add(candidate);
    }

    float edgeSupport(DocumentQuad quad, Mat edges, int width, int height) {
        return average(edgeSupports(quad, EdgeMap.from(edges, width, height)));
    }

    private static float[] edgeSupports(DocumentQuad quad, EdgeMap edges) {
        PointF[] points = {
            quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft
        };
        float[] supports = new float[4];
        for (int side = 0; side < 4; side++) {
            PointF first = points[side];
            PointF second = points[(side + 1) % 4];
            int supported = 0;
            for (int sample = 0; sample < EDGE_SAMPLES_PER_SIDE; sample++) {
                float t = 0.08f + 0.84f * (sample + 0.5f) / EDGE_SAMPLES_PER_SIDE;
                int x = Math.round(first.x + (second.x - first.x) * t);
                int y = Math.round(first.y + (second.y - first.y) * t);
                if (edges.hasEdgeNear(x, y, EDGE_SEARCH_RADIUS)) {
                    supported++;
                }
            }
            supports[side] = supported / (float) EDGE_SAMPLES_PER_SIDE;
        }
        return supports;
    }

    /**
     * Average four-side edge evidence of each quad against one standard Canny
     * edge map of the frame, so several geometries can be compared fairly.
     */
    float[] standardEdgeSupport(LumaFrame frame, DocumentQuad... quads) {
        Mat gray = gray(frame);
        Mat edges = null;
        try {
            edges = preprocess(gray, Strategy.STANDARD);
            EdgeMap edgeMap = EdgeMap.from(edges, frame.width, frame.height);
            float[] result = new float[quads.length];
            for (int index = 0; index < quads.length; index++) {
                result[index] = quads[index] == null
                    ? 0f : average(edgeSupports(quads[index], edgeMap));
            }
            return result;
        } finally {
            gray.release();
            if (edges != null) {
                edges.release();
            }
        }
    }

    private static float average(float[] values) {
        float total = 0f;
        for (float value : values) {
            total += value;
        }
        return values.length == 0 ? 0f : total / values.length;
    }

    QualityMetrics assess(LumaFrame frame, DocumentQuad quad) {
        Mat gray = gray(frame);
        try {
            return assess(gray, quad);
        } finally {
            gray.release();
        }
    }

    QualityMetrics assess(Mat gray, DocumentQuad quad) {
        int targetWidth = 512;
        int targetHeight = Math.max(32, Math.round(targetWidth / config.expectedDocumentAspect));
        Mat document = new Mat();
        MatOfPoint2f source = points(quad);
        MatOfPoint2f destination = new MatOfPoint2f(
            new org.opencv.core.Point(0, 0),
            new org.opencv.core.Point(targetWidth - 1, 0),
            new org.opencv.core.Point(targetWidth - 1, targetHeight - 1),
            new org.opencv.core.Point(0, targetHeight - 1)
        );
        Mat transform = Imgproc.getPerspectiveTransform(source, destination);
        try {
            Imgproc.warpPerspective(
                gray, document, transform, new Size(targetWidth, targetHeight),
                Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE, Scalar.all(0)
            );
            return assessRectified(document, quad.rectangularityScore());
        } finally {
            document.release();
            source.release();
            destination.release();
            transform.release();
        }
    }

    private QualityMetrics assessRectified(Mat document, float perspectiveScore) {
        int marginX = Math.max(2, Math.round(document.cols() * 0.08f));
        int marginY = Math.max(2, Math.round(document.rows() * 0.08f));
        Rect interiorRect = new Rect(
            marginX, marginY,
            document.cols() - marginX * 2,
            document.rows() - marginY * 2
        );
        Mat interior = document.submat(interiorRect);
        try {
            byte[] pixels = new byte[(int) interior.total()];
            interior.get(0, 0, pixels);
            long sum = 0;
            int dark = 0;
            int clipped = 0;
            for (byte raw : pixels) {
                int value = raw & 0xff;
                sum += value;
                if (value <= 20) dark++;
                if (value >= 250) clipped++;
            }
            float brightness = pixels.length == 0 ? 0f : sum / (float) pixels.length;
            float darkFraction = pixels.length == 0 ? 1f : dark / (float) pixels.length;
            float clippedFraction = pixels.length == 0 ? 1f : clipped / (float) pixels.length;

            List<Double> sharpnessScores = new ArrayList<>();
            List<Double> informative = new ArrayList<>();
            double[][] tileMeans = new double[3][3];
            for (int row = 0; row < 3; row++) {
                for (int column = 0; column < 3; column++) {
                    int left = interior.cols() * column / 3;
                    int right = interior.cols() * (column + 1) / 3;
                    int top = interior.rows() * row / 3;
                    int bottom = interior.rows() * (row + 1) / 3;
                    Mat tile = interior.submat(top, bottom, left, right);
                    Mat laplacian = new Mat();
                    MatOfDouble mean = new MatOfDouble();
                    MatOfDouble deviation = new MatOfDouble();
                    try {
                        Core.meanStdDev(tile, mean, deviation);
                        tileMeans[row][column] = mean.toArray()[0];
                        double texture = deviation.toArray()[0];
                        Imgproc.Laplacian(tile, laplacian, CvType.CV_64F);
                        Core.meanStdDev(laplacian, mean, deviation);
                        double score = deviation.toArray()[0] * deviation.toArray()[0];
                        sharpnessScores.add(score);
                        if (texture >= 8.0) informative.add(score);
                    } finally {
                        tile.release();
                        laplacian.release();
                        mean.release();
                        deviation.release();
                    }
                }
            }
            List<Double> selected = informative.isEmpty() ? sharpnessScores : informative;
            Collections.sort(selected);
            double sharpness = selected.get(Math.round((selected.size() - 1) * 0.75f));

            double minimumTile = Double.MAX_VALUE;
            double maximumTile = 0;
            double maximumBoundary = 0;
            for (int row = 0; row < 3; row++) {
                for (int column = 0; column < 3; column++) {
                    minimumTile = Math.min(minimumTile, tileMeans[row][column]);
                    maximumTile = Math.max(maximumTile, tileMeans[row][column]);
                    if (row > 0) {
                        maximumBoundary = Math.max(maximumBoundary,
                            Math.abs(tileMeans[row][column] - tileMeans[row - 1][column]));
                    }
                    if (column > 0) {
                        maximumBoundary = Math.max(maximumBoundary,
                            Math.abs(tileMeans[row][column] - tileMeans[row][column - 1]));
                    }
                }
            }

            Mat highlight = new Mat();
            Mat labels = new Mat();
            Mat stats = new Mat();
            Mat centroids = new Mat();
            float largestHighlight = 0f;
            try {
                Imgproc.threshold(interior, highlight, 250, 255, Imgproc.THRESH_BINARY);
                int components = Imgproc.connectedComponentsWithStats(
                    highlight, labels, stats, centroids, 8, CvType.CV_32S
                );
                for (int component = 1; component < components; component++) {
                    double[] value = stats.get(component, Imgproc.CC_STAT_AREA);
                    if (value != null) {
                        largestHighlight = Math.max(
                            largestHighlight,
                            (float) (value[0] / Math.max(1.0, interior.total()))
                        );
                    }
                }
            } finally {
                highlight.release();
                labels.release();
                stats.release();
                centroids.release();
            }

            return new QualityMetrics(
                sharpness,
                brightness,
                darkFraction,
                clippedFraction,
                clippedFraction,
                largestHighlight,
                perspectiveScore,
                0f,
                0f,
                (float) ((maximumTile - minimumTile) / 255.0),
                (float) (maximumBoundary / 255.0),
                0f
            );
        } finally {
            interior.release();
        }
    }

    AnalysisResult.State classify(DocumentDetection detection, QualityMetrics quality,
                                  ScanChecks checks) {
        return classify(detection, quality, checks, false);
    }

    AnalysisResult.State classify(DocumentDetection detection, QualityMetrics quality,
                                  ScanChecks checks, boolean useExitGeometryLimits) {
        if (checks.documentSize
            && detection.areaFraction < ScannerConfig.MINIMUM_DOCUMENT_AREA) {
            return AnalysisResult.State.MOVE_CLOSER;
        }
        if (checks.documentSize
            && detection.areaFraction > ScannerConfig.MAXIMUM_DOCUMENT_AREA) {
            return AnalysisResult.State.MOVE_AWAY;
        }
        if (checks.centering
            && detection.centerOffset > ScannerConfig.MAXIMUM_CENTER_OFFSET) {
            return AnalysisResult.State.CENTER_DOCUMENT;
        }
        if (checks.perspective) {
            float rotationLimit = useExitGeometryLimits
                ? ScannerConfig.EXIT_IN_PLANE_ROTATION_DEGREES
                : ScannerConfig.MAX_IN_PLANE_ROTATION_DEGREES;
            float freeLimit = useExitGeometryLimits
                ? ScannerConfig.EXIT_RECTANGLE_DEVIATION_DEGREES
                : ScannerConfig.MAX_RECTANGLE_DEVIATION_DEGREES;
            float perspectiveLimit = useExitGeometryLimits
                ? ScannerConfig.EXIT_SYMMETRIC_PERSPECTIVE_DEVIATION_DEGREES
                : ScannerConfig.MAX_SYMMETRIC_PERSPECTIVE_DEVIATION_DEGREES;
            float symmetryLimit = useExitGeometryLimits
                ? ScannerConfig.EXIT_TRAPEZOID_SYMMETRY_ERROR_DEGREES
                : ScannerConfig.MAX_TRAPEZOID_SYMMETRY_ERROR_DEGREES;
            if (detection.quad.maximumInPlaneRotationDegrees() > rotationLimit
                || !detection.quad.hasAcceptablePerspective(
                    freeLimit, perspectiveLimit, symmetryLimit)) {
                return AnalysisResult.State.ADJUST_PERSPECTIVE;
            }
        }
        if (checks.sharpness && quality.sharpness < config.minStillSharpnessVariance) {
            return AnalysisResult.State.WAITING_FOR_FOCUS;
        }
        if (checks.brightness && (quality.brightness < 34f || quality.darkFraction > 0.48f)) {
            return AnalysisResult.State.IMPROVE_LIGHTING;
        }
        // White DNI stock is not overexposure. Require both substantial sensor
        // clipping and a connected specular region before blocking capture.
        if (checks.brightness && quality.clippedFraction > 0.48f
            && quality.glareBlobFraction > 0.12f) {
            return AnalysisResult.State.REDUCE_LIGHTING;
        }
        if (checks.glare && quality.glareBlobFraction > 0.14f) {
            return AnalysisResult.State.AVOID_GLARE;
        }
        if (checks.shadows && quality.illuminationSpread > 0.52f
            && quality.shadowBoundary > 0.30f) {
            return AnalysisResult.State.UNEVEN_LIGHTING;
        }
        return AnalysisResult.State.READY;
    }

    private boolean validQuad(DocumentQuad quad, int width, int height) {
        PointF[] p = { quad.topLeft, quad.topRight, quad.bottomRight, quad.bottomLeft };
        float sign = 0f;
        for (int i = 0; i < 4; i++) {
            PointF a = p[i];
            PointF b = p[(i + 1) % 4];
            PointF c = p[(i + 2) % 4];
            if (a.x < 1 || a.y < 1 || a.x > width - 2 || a.y > height - 2) {
                return false;
            }
            float cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x);
            if (Math.abs(cross) < 1e-3f) return false;
            if (sign == 0f) sign = Math.signum(cross);
            else if (cross * sign < 0f) return false;
        }
        return true;
    }

    static float quadDistance(DocumentQuad first, DocumentQuad second, int width, int height) {
        float diagonal = Math.max(1f, (float) Math.hypot(width, height));
        List<PointF> a = first.points();
        List<PointF> b = second.points();
        float squared = 0f;
        for (int i = 0; i < 4; i++) {
            float distance = DocumentQuad.distance(a.get(i), b.get(i)) / diagonal;
            squared += distance * distance;
        }
        return (float) Math.sqrt(squared / 4f);
    }

    static float quadMaxCornerDistance(DocumentQuad first, DocumentQuad second,
                                       int width, int height) {
        float diagonal = Math.max(1f, (float) Math.hypot(width, height));
        List<PointF> a = first.points();
        List<PointF> b = second.points();
        float maximum = 0f;
        for (int i = 0; i < 4; i++) {
            maximum = Math.max(
                maximum,
                DocumentQuad.distance(a.get(i), b.get(i)) / diagonal
            );
        }
        return maximum;
    }

    static DocumentQuad blend(DocumentQuad previous, DocumentQuad current, float currentWeight) {
        List<PointF> a = previous.points();
        List<PointF> b = current.points();
        List<PointF> result = new ArrayList<>(4);
        for (int i = 0; i < 4; i++) {
            result.add(new PointF(
                a.get(i).x + (b.get(i).x - a.get(i).x) * currentWeight,
                a.get(i).y + (b.get(i).y - a.get(i).y) * currentWeight
            ));
        }
        return new DocumentQuad(result.get(0), result.get(1), result.get(2), result.get(3));
    }

    static MatOfPoint2f points(DocumentQuad quad) {
        return new MatOfPoint2f(
            new org.opencv.core.Point(quad.topLeft.x, quad.topLeft.y),
            new org.opencv.core.Point(quad.topRight.x, quad.topRight.y),
            new org.opencv.core.Point(quad.bottomRight.x, quad.bottomRight.y),
            new org.opencv.core.Point(quad.bottomLeft.x, quad.bottomLeft.y)
        );
    }

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private enum Strategy { STANDARD, DOG, CLAHE, ADAPTIVE }

    /** Heap copy of a binary CV_8UC1 edge image for cheap random access. */
    static final class EdgeMap {
        final byte[] data;
        final int width;
        final int height;

        private EdgeMap(byte[] data, int width, int height) {
            this.data = data;
            this.width = width;
            this.height = height;
        }

        static EdgeMap from(Mat edges, int width, int height) {
            Mat source = edges;
            boolean copied = false;
            if (!edges.isContinuous()) {
                source = edges.clone();
                copied = true;
            }
            try {
                byte[] data = new byte[width * height];
                source.get(0, 0, data);
                return new EdgeMap(data, width, height);
            } finally {
                if (copied) {
                    source.release();
                }
            }
        }

        boolean hasEdgeNear(int x, int y, int radius) {
            int top = Math.max(0, y - radius);
            int bottom = Math.min(height - 1, y + radius);
            int left = Math.max(0, x - radius);
            int right = Math.min(width - 1, x + radius);
            for (int py = top; py <= bottom; py++) {
                int row = py * width;
                for (int px = left; px <= right; px++) {
                    if (data[row + px] != 0) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private static final class ContourArea {
        final MatOfPoint contour;
        final double area;
        ContourArea(MatOfPoint contour, double area) {
            this.contour = contour;
            this.area = area;
        }
    }

    private static final class Candidate {
        final DocumentQuad quad;
        final float score;
        final float areaFraction;
        final float centerOffset;
        final float observedAspect;
        Candidate(DocumentQuad quad, float score, float areaFraction,
                  float centerOffset, float observedAspect) {
            this.quad = quad;
            this.score = score;
            this.areaFraction = areaFraction;
            this.centerOffset = centerOffset;
            this.observedAspect = observedAspect;
        }
    }
}
