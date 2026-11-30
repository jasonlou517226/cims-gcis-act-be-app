package com.gcis.support;

/**
 * Facade that picks the best available OCR backend for the current platform:
 *
 * - macOS  → {@link VisionOcr} (system Vision framework via tools/captcha-ocr.swift)
 * - Linux  → {@link TesseractOcr} (tesseract CLI; used in Docker / AWS / CI)
 *
 * Override the auto-detection with -Docr.engine=vision or -Docr.engine=tesseract
 * (e.g. to benchmark both backends on macOS). When the selected backend is not
 * available the other one is tried as a fallback.
 *
 * {@link #solveCleanWithConfidence(String)} additionally reports how strongly the
 * backend agreed on a candidate, so callers can refuse to submit guesses (the
 * production environments do not echo the captcha answer, unlike the test
 * environment's captchaForACT field).
 */
public final class CaptchaOcr {

    /** Lazily resolved backend name (vision / tesseract) for logging. */
    private static volatile String activeBackend;

    private CaptchaOcr() {
    }

    /**
     * Solved text plus how strongly the backend agreed on it. {@code agree}
     * is {@code null} when the backend has no notion of agreement (macOS
     * Vision); Tesseract reports how many of its preprocessing variants
     * returned the candidate (1–4, see {@link TesseractOcr.Result}). A low
     * count means the image is ambiguous and the text is a guess — measured
     * on 399 labelled test-env captchas, a read backed by 1–2 variants is
     * right ~7–11% of the time, by 3 variants ~38%, by all 4 ~53%.
     */
    public record Result(String text, Integer agree) {
    }

    /** Raw backend output before the alphanumeric clean-up. */
    private record Read(String text, String backend, Integer agree) {
    }

    /** Name of the backend used for the last solve (diagnostics). */
    public static String activeBackend() {
        return activeBackend;
    }

    /**
     * Runs OCR on a base64-encoded JPEG (no data: URI prefix) and returns the
     * recognized text, or {@code null} on failure. Case is preserved — the
     * captcha comparison is case-sensitive; backends also latinize Cyrillic
     * homoglyphs.
     */
    public static String solve(String base64Image) {
        Read read = read(base64Image);
        return read == null ? null : read.text();
    }

    private static Read read(String base64Image) {
        String engine = System.getProperty("ocr.engine", "auto").trim().toLowerCase();
        // Auto: macOS prefers Vision, everything else uses Tesseract.
        boolean preferVision = !"tesseract".equals(engine)
                && ("vision".equals(engine) || VisionOcr.isAvailable());
        if (preferVision ? !VisionOcr.isAvailable() : !TesseractOcr.isAvailable()) {
            System.out.println("[CaptchaOcr] preferred backend unavailable; trying the other one");
            return tryBackend(base64Image, !preferVision);
        }
        return tryBackend(base64Image, preferVision);
    }

    /** Runs one backend if it is available on this platform, else returns {@code null}. */
    private static Read tryBackend(String base64Image, boolean vision) {
        if (vision && VisionOcr.isAvailable()) {
            activeBackend = "vision";
            String text = VisionOcr.solve(base64Image);
            return text == null ? null : new Read(text, "vision", null);
        }
        if (!vision && TesseractOcr.isAvailable()) {
            activeBackend = "tesseract";
            TesseractOcr.Result result = TesseractOcr.solveWithVotes(base64Image);
            // Preprocessing variants, not raw passes: the two PSM modes nearly
            // always return the same text, so raw votes are just 2 x variants.
            return result == null ? null : new Read(result.text(), "tesseract", result.distinctVariants());
        }
        return null;
    }

    /**
     * Convenience: solves and keeps only alphanumerics.
     * Case is preserved — the captcha comparison is case-sensitive, so the
     * OCR backends (which also latinize Cyrillic homoglyphs) are the
     * authority on casing.
     */
    public static String solveClean(String base64Image) {
        Result result = solveCleanWithConfidence(base64Image);
        return result == null ? null : result.text();
    }

    /**
     * Like {@link #solveClean(String)}, plus the agreement strength of the
     * read ({@code null} when the backend has no such notion). Returns
     * {@code null} when nothing could be read.
     */
    public static Result solveCleanWithConfidence(String base64Image) {
        Read read = read(base64Image);
        if (read == null) {
            return null;
        }
        String clean = read.text().replaceAll("[^A-Za-z0-9]", "");
        return clean.isEmpty() ? null : new Result(clean, read.agree());
    }
}
