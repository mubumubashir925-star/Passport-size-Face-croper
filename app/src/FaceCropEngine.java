import org.opencv.core.*;
import org.opencv.imgproc.Imgproc;
import org.opencv.objdetect.CascadeClassifier;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Offline face-guided portrait cropper. All coordinates use source image pixels.
 * This is a baseline algorithm, not a guarantee of official passport compliance.
 */
public final class FaceCropEngine {
    private final CascadeClassifier detector;
    private final CascadeClassifier eyes;
    public FaceCropEngine(File modelFile) {
        if (!modelFile.isFile()) throw new IllegalArgumentException("Missing face model: " + modelFile);
        detector = new CascadeClassifier(modelFile.getAbsolutePath());
        if (detector.empty()) throw new IllegalStateException("Unable to load face model");
        File eyeModel = new File(modelFile.getParentFile(), "haarcascade_eye.xml");
        eyes = eyeModel.isFile() ? new CascadeClassifier(eyeModel.getAbsolutePath()) : null;
    }
    public List<Rect> detect(Mat source) {
        if (source == null || source.empty()) throw new IllegalArgumentException("Empty image");
        Mat gray = new Mat();
        MatOfRect found = new MatOfRect();
        try {
            if (source.channels() == 1) source.copyTo(gray);
            else if (source.channels() == 3) Imgproc.cvtColor(source, gray, Imgproc.COLOR_BGR2GRAY);
            else if (source.channels() == 4) Imgproc.cvtColor(source, gray, Imgproc.COLOR_BGRA2GRAY);
            else throw new IllegalArgumentException("Unsupported channel count");
            Imgproc.equalizeHist(gray, gray);
            detector.detectMultiScale(gray, found, 1.08, 4, 0, new Size(35, 35), new Size());
            List<Rect> result = new ArrayList<Rect>();
            for (Rect face : found.toArray()) result.add(face);
            result.sort((a,b) -> Double.compare(b.area(), a.area()));
            return result;
        } finally { gray.release(); found.release(); }
    }
    /** Estimate eye-line angle; returns 0 when landmarks are uncertain. */
    private double eyeAngle(Mat source, Rect face) {
        if (eyes == null || eyes.empty()) return 0;
        Rect upper = new Rect(face.x, face.y, face.width, Math.max(1, face.height * 2 / 3));
        Mat region = new Mat(source, upper);
        Mat gray = new Mat();
        MatOfRect found = new MatOfRect();
        try {
            if (region.channels() == 1) region.copyTo(gray);
            else Imgproc.cvtColor(region, gray, region.channels() == 4 ?
                Imgproc.COLOR_BGRA2GRAY : Imgproc.COLOR_BGR2GRAY);
            Imgproc.equalizeHist(gray, gray);
            eyes.detectMultiScale(gray, found, 1.08, 3, 0, new Size(12, 12), new Size());
            Rect[] candidates = found.toArray();
            double best = -1;
            Rect left = null, right = null;
            for (int i = 0; i < candidates.length; i++) {
                for (int j = i + 1; j < candidates.length; j++) {
                    Rect a = candidates[i], b = candidates[j];
                    double ax = a.x + a.width / 2.0, bx = b.x + b.width / 2.0;
                    double ay = a.y + a.height / 2.0, by = b.y + b.height / 2.0;
                    double dx = Math.abs(ax - bx);
                    double dy = Math.abs(ay - by);
                    if (dx < face.width * .22 || dx > face.width * .8 || dy > face.height * .2) continue;
                    double score = dx - 2 * dy;
                    if (score > best) {
                        best = score;
                        left = ax < bx ? a : b;
                        right = ax < bx ? b : a;
                    }
                }
            }
            if (left == null) return 0;
            double dy = (right.y + right.height / 2.0) - (left.y + left.height / 2.0);
            double dx = (right.x + right.width / 2.0) - (left.x + left.width / 2.0);
            double degrees = Math.toDegrees(Math.atan2(dy, dx));
            return Math.abs(degrees) <= 20 ? degrees : 0;
        } finally { region.release(); gray.release(); found.release(); }
    }

    /** Deskew around face center, then crop using the selected portrait framing. */
    public Mat cropAligned(Mat source, Rect face, int outW, int outH) {
        return cropAligned(source, face, outW, outH, false);
    }
    private Mat cropAligned(Mat source, Rect face, int outW, int outH, boolean legacyV024) {
        double angle = eyeAngle(source, face);
        if (Math.abs(angle) < 1.0) return crop(source, face, outW, outH, legacyV024);
        Point center = new Point(face.x + face.width / 2.0, face.y + face.height / 2.0);
        Mat transform = Imgproc.getRotationMatrix2D(center, angle, 1.0);
        Mat rotated = new Mat();
        try {
            Imgproc.warpAffine(source, rotated, transform, source.size(),
                Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE, new Scalar(255, 255, 255));
            return crop(rotated, face, outW, outH, legacyV024);
        } finally { transform.release(); rotated.release(); }
    }

    /** Calculates a bounded crop with the current portrait framing. */
    public static Rect cropRect(Rect face, int imageW, int imageH, double ratio) {
        return cropRect(face, imageW, imageH, ratio, false);
    }

    /** v0.2.4 framing is kept intact for Full Body / Portrait mode. */
    private static Rect cropRect(Rect face, int imageW, int imageH, double ratio, boolean legacyV024) {
        if (face == null || imageW <= 0 || imageH <= 0 || ratio <= 0)
            throw new IllegalArgumentException("Invalid crop inputs");
        double centerX = face.x + face.width * 0.5;
        double desiredTop = face.y - face.height * (legacyV024 ? 0.62 : 0.68);
        double desiredHeight = face.height * (legacyV024 ? 2.70 : 3.35);
        double desiredWidth = desiredHeight * ratio;
        double minimumWidthFactor = legacyV024 ? 1.40 : 1.45;
        double minimumWidthThreshold = legacyV024 ? 1.55 : 1.45;
        if (desiredWidth < face.width * minimumWidthThreshold) {
            desiredWidth = face.width * minimumWidthFactor;
            desiredHeight = desiredWidth / ratio;
        }
        double fit = Math.min(1.0, Math.min(imageW / desiredWidth, imageH / desiredHeight));
        int iw = Math.max(1, Math.min(imageW, (int)Math.floor(desiredWidth * fit)));
        int ih = Math.max(1, Math.min(imageH, (int)Math.floor(iw / ratio)));
        if (ih > imageH) {
            ih = imageH;
            iw = Math.max(1, Math.min(imageW, (int)Math.floor(ih * ratio)));
        }
        int ix = (int)Math.round(Math.max(0, Math.min(imageW - iw, centerX - iw / 2.0)));
        int iy = (int)Math.round(Math.max(0, Math.min(imageH - ih, desiredTop)));
        if (!legacyV024 && face.y < face.height * 0.48) iy = 0;
        return new Rect(ix, iy, iw, ih);
    }

    public static Mat crop(Mat image, Rect face, int outW, int outH) {
        return crop(image, face, outW, outH, false);
    }
    private static Mat crop(Mat image, Rect face, int outW, int outH, boolean legacyV024) {
        if (outW < 1 || outH < 1) throw new IllegalArgumentException("Invalid output size");
        Rect bounds = cropRect(face, image.cols(), image.rows(), (double)outW/outH, legacyV024);
        Mat region = new Mat(image, bounds);
        Mat output = new Mat();
        try { Imgproc.resize(region, output, new Size(outW,outH), 0, 0,
                bounds.width > outW ? Imgproc.INTER_AREA : Imgproc.INTER_CUBIC); }
        finally { region.release(); }
        return output;
    }

    /**
     * Try quarter-turn orientations when the upright detector cannot find a face.
     * Returns a finished crop; original source Mat remains untouched.
     */
    /** Compare every quarter-turn: Haar can mistake a sideways mouth for a face. */
    public int detectBestRotation(Mat source) {
        int[] rotations = {-1, Core.ROTATE_90_CLOCKWISE,
            Core.ROTATE_90_COUNTERCLOCKWISE, Core.ROTATE_180};
        double bestScore = -1;
        int bestRotation = -1;
        for (int rotation : rotations) {
            Mat oriented = new Mat();
            try {
                if (rotation == -1) source.copyTo(oriented);
                else Core.rotate(source, oriented, rotation);
                for (Rect face : detect(oriented)) {
                    // Reject extremely small detections and implausible partial faces.
                    if (face.width < oriented.cols() * .075 ||
                        face.height < oriented.rows() * .075) continue;
                    double score = face.area() / (oriented.cols() * (double)oriented.rows());
                    // Real frontal faces usually have an eye pair in the upper face.
                    if (hasEyePair(oriented, face)) score += 0.30;
                    // A detected face close to the center is more plausible.
                    double cx = (face.x + face.width * .5) / oriented.cols();
                    double cy = (face.y + face.height * .5) / oriented.rows();
                    score -= 0.07 * (Math.abs(cx - .5) + Math.abs(cy - .40));
                    if (score > bestScore) {
                        bestScore = score;
                        bestRotation = rotation;
                    }
                }
            } finally { oriented.release(); }
        }
        return bestScore < 0 ? -1 : bestRotation;
    }

    public Mat cropAutoOriented(Mat source, int outW, int outH) {
        return cropAutoOriented(source, outW, outH, false);
    }
    private Mat cropAutoOriented(Mat source, int outW, int outH, boolean legacyV024) {
        int rotation=detectBestRotation(source);
        if(rotation == -1) {
            java.util.List<Rect> faces=detect(source);
            if(faces.isEmpty()) return null;
            Rect best=faces.get(0);
            for(Rect face:faces) if(face.area()>best.area()) best=face;
            return cropAligned(source,best,outW,outH,legacyV024);
        }
        Mat oriented=new Mat();
        try {
            Core.rotate(source,oriented,rotation);
            java.util.List<Rect> faces=detect(oriented);
            if(faces.isEmpty()) return null;
            Rect best=faces.get(0);
            for(Rect face:faces) if(face.area()>best.area()) best=face;
            return cropAligned(oriented,best,outW,outH,legacyV024);
        } finally {oriented.release();}
    }

    /**
     * Explicit border-photo mode: rectify and trim the printed/scan border first,
     * then run the same face framing used by the standard portrait algorithm.
     * If trimming would discard too much of the source or hides the face, safely
     * fall back to the untouched original photo.
     */
    public Mat cropAutoOrientedWithBorderTrim(Mat source, int outW, int outH) {
        Mat straight = null, cleaned = null;
        try {
            straight = PerspectivePhotoTrim.trim(source);
            cleaned = PhotoBorderTrim.trim(straight);
            boolean safeSize = cleaned.cols() >= source.cols() * .58 &&
                cleaned.rows() >= source.rows() * .58;
            if (safeSize && !detect(cleaned).isEmpty()) {
                Mat candidate = cropAutoOriented(cleaned, outW, outH);
                if (candidate != null && !candidate.empty()) return candidate;
                if (candidate != null) candidate.release();
            }
            return cropAutoOriented(source, outW, outH);
        } finally {
            if (cleaned != null) cleaned.release();
            if (straight != null) straight.release();
        }
    }

    /**
     * Reproduce the v0.2.4 Full Body pipeline exactly:
     * optional perspective/border trim, normal face detection on that image,
     * eye-line deskew, then the original v0.2.4 crop rectangle.
     * Deliberately does not use the newer quarter-turn auto-orientation path.
     */
    private Mat cropFullBodyV024(Mat source, int outW, int outH, boolean trimEnabled) {
        Mat rectified = null, cleaned = null;
        Mat working = source;
        try {
            if (trimEnabled) {
                rectified = PerspectivePhotoTrim.trim(source);
                cleaned = PhotoBorderTrim.trim(rectified);
                if (cleaned != null && !cleaned.empty()) working = cleaned;
            }
            java.util.List<Rect> faces = detect(working);
            if (faces.isEmpty()) return null;
            return cropAligned(working, faces.get(0), outW, outH, true);
        } finally {
            if (cleaned != null) cleaned.release();
            if (rectified != null) rectified.release();
        }
    }

    /** Shared entry point for the three UI cropping modes. */
    public Mat cropForMode(Mat source, int outW, int outH, int mode, boolean trimEnabled) {
        // 0 = Border Photo, 1 = Full Body (exact v0.2.4 pipeline), 2 = Smart Auto (Both).
        if (mode == 1) return cropFullBodyV024(source, outW, outH, trimEnabled);
        if (!trimEnabled) return cropAutoOriented(source, outW, outH);
        if (mode == 0) return cropAutoOrientedWithBorderTrim(source, outW, outH);
        return cropAutoOrientedWithScanTrim(source, outW, outH);
    }

    /**
     * Conservative scan-aware crop. Only accept border correction when the scan
     * trimming actually removes a visible strip and a face is still detectable.
     * Ordinary photographs retain the established face crop behaviour.
     */
    public Mat cropAutoOrientedWithScanTrim(Mat source, int outW, int outH) {
        Mat straight = null, cleaned = null;
        try {
            straight = PerspectivePhotoTrim.trim(source);
            cleaned = PhotoBorderTrim.trim(straight);
            double originalArea = source.cols() * (double) source.rows();
            double cleanArea = cleaned.cols() * (double) cleaned.rows();
            boolean meaningful = cleanArea < originalArea * .94;
            boolean safeSize = cleaned.cols() >= source.cols() * .58 &&
                cleaned.rows() >= source.rows() * .58;
            if (meaningful && safeSize) {
                Mat candidate = cropAutoOriented(cleaned, outW, outH);
                if (candidate != null && !candidate.empty()) return candidate;
                if (candidate != null) candidate.release();
            }
            return cropAutoOriented(source, outW, outH);
        } finally {
            if (cleaned != null) cleaned.release();
            if (straight != null) straight.release();
        }
    }

    private boolean hasEyePair(Mat source, Rect face) {
        if (eyes == null || eyes.empty()) return false;
        Rect top = new Rect(face.x, face.y, face.width,
            Math.max(1, Math.min(face.height * 2 / 3, source.rows() - face.y)));
        Mat region = new Mat(source, top);
        Mat gray = new Mat();
        MatOfRect found = new MatOfRect();
        try {
            Imgproc.cvtColor(region, gray, region.channels() == 4 ?
                Imgproc.COLOR_BGRA2GRAY : Imgproc.COLOR_BGR2GRAY);
            Imgproc.equalizeHist(gray, gray);
            eyes.detectMultiScale(gray, found, 1.08, 3, 0, new Size(12,12), new Size());
            Rect[] candidates = found.toArray();
            for (int i = 0; i < candidates.length; i++)
                for (int j = i+1; j < candidates.length; j++) {
                    double dx = Math.abs((candidates[i].x+candidates[i].width*.5) -
                        (candidates[j].x+candidates[j].width*.5));
                    double dy = Math.abs((candidates[i].y+candidates[i].height*.5) -
                        (candidates[j].y+candidates[j].height*.5));
                    if (dx > face.width*.22 && dx < face.width*.8 &&
                        dy < face.height*.2) return true;
                }
            return false;
        } finally { found.release(); gray.release(); region.release(); }
    }
}
