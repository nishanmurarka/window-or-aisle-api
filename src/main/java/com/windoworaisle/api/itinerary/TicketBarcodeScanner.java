package com.windoworaisle.api.itinerary;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.InvertedLuminanceSource;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.ReaderException;
import com.google.zxing.Result;
import com.google.zxing.client.j2se.BufferedImageLuminanceSource;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.multi.GenericMultipleBarcodeReader;
import com.google.zxing.pdf417.PDF417Reader;
import com.windoworaisle.api.exception.ApiFailure;
import jakarta.annotation.PreDestroy;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.tika.Tika;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class TicketBarcodeScanner {
    private static final String MIME_PDF = "application/pdf";
    private static final String MIME_PNG = "image/png";
    private static final String MIME_JPEG = "image/jpeg";
    private static final Set<String> ALLOWED_MIME_TYPES = Set.of(MIME_PDF, MIME_PNG, MIME_JPEG);
    private static final List<BarcodeFormat> NON_PDF417_FORMATS = List.of(
            BarcodeFormat.QR_CODE,
            BarcodeFormat.AZTEC,
            BarcodeFormat.DATA_MATRIX);
    private static final int[] PRIMARY_ROTATIONS = {0, 90, 270, 180};
    private static final int MAX_EMBEDDED_IMAGES_PER_PDF = 24;
    private static final int MIN_EMBEDDED_IMAGE_DIM = 40;
    private static final int QUIET_ZONE_PX = 16;
    private static final Tika TIKA = new Tika();

    private final long maxFileBytes;
    private final int maxPdfPages;
    private final long maxImagePixels;
    private final float scanDpi;
    private final float retryDpi;
    private final long scanTimeoutSeconds;
    private final Semaphore permits;
    private final ExecutorService executor;

    public TicketBarcodeScanner(
            @Value("${app.verification.max-file-bytes:5242880}") long maxFileBytes,
            @Value("${app.verification.max-pdf-pages:5}") int maxPdfPages,
            @Value("${app.verification.max-image-pixels:25000000}") long maxImagePixels,
            @Value("${app.verification.scan-dpi:150}") float scanDpi,
            @Value("${app.verification.retry-dpi:250}") float retryDpi,
            @Value("${app.verification.scan-timeout-seconds:20}") long scanTimeoutSeconds,
            @Value("${app.verification.max-concurrent-scans:4}") int maxConcurrentScans) {
        this.maxFileBytes = maxFileBytes;
        this.maxPdfPages = maxPdfPages;
        this.maxImagePixels = maxImagePixels;
        this.scanDpi = scanDpi;
        this.retryDpi = retryDpi;
        this.scanTimeoutSeconds = scanTimeoutSeconds;
        this.permits = new Semaphore(Math.max(1, maxConcurrentScans));
        AtomicInteger threadSeq = new AtomicInteger();
        this.executor = Executors.newFixedThreadPool(Math.max(1, maxConcurrentScans), runnable -> {
            Thread thread = new Thread(runnable, "ticket-scan-" + threadSeq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /**
     * Validates an uploaded file (type via content magic bytes, size, page/pixel bounds)
     * and returns deduplicated candidate barcode payloads strictly in memory.
     * Never writes temporary files and never logs raw barcode payloads.
     */
    public List<String> scanUpload(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw ApiFailure.invalid("A non-empty ticket file (PDF, PNG, or JPEG) is required.");
        }
        if (file.getSize() > maxFileBytes) {
            throw ApiFailure.payloadTooLarge("Uploaded file exceeds the maximum allowed size.");
        }
        byte[] bytes = readCappedBytes(file);
        String detectedMime = TIKA.detect(bytes);
        if (!ALLOWED_MIME_TYPES.contains(detectedMime)) {
            throw ApiFailure.unsupportedMediaType("Only PDF, PNG, and JPEG files are supported.");
        }
        // Validate container integrity and dimensions before consuming a scan worker permit.
        if (MIME_PDF.equals(detectedMime)) {
            validatePdfHeader(bytes);
        } else {
            validateImageDimensions(bytes);
        }
        return runBounded(() -> MIME_PDF.equals(detectedMime) ? scanPdf(bytes) : scanImage(bytes));
    }

    private List<String> runBounded(java.util.concurrent.Callable<List<String>> task) {
        boolean acquired;
        try {
            acquired = permits.tryAcquire(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw ApiFailure.processingUnavailable("Ticket scanning was interrupted. Please retry.");
        }
        if (!acquired) {
            throw ApiFailure.processingUnavailable("Ticket scanning is temporarily busy. Please retry.");
        }
        Future<List<String>> future;
        try {
            future = executor.submit(() -> {
                try {
                    return task.call();
                } finally {
                    // Release inside the worker so timed-out tasks still count against max concurrency.
                    permits.release();
                }
            });
        } catch (RejectedExecutionException rejected) {
            permits.release();
            throw ApiFailure.processingUnavailable("Ticket scanning is temporarily unavailable. Please retry.");
        }
        try {
            return future.get(scanTimeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            future.cancel(true);
            throw ApiFailure.processingUnavailable("Ticket scanning timed out. Please retry.");
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw ApiFailure.processingUnavailable("Ticket scanning was interrupted. Please retry.");
        } catch (ExecutionException execution) {
            Throwable cause = execution.getCause();
            if (cause instanceof ApiFailure apiFailure) {
                throw apiFailure;
            }
            throw ApiFailure.processingUnavailable("Ticket scanning failed temporarily. Please retry.");
        }
    }

    private byte[] readCappedBytes(MultipartFile file) {
        try (InputStream in = file.getInputStream();
             ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Math.max(file.getSize(), 1024), 65536))) {
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxFileBytes) {
                    throw ApiFailure.payloadTooLarge("Uploaded file exceeds the maximum allowed size.");
                }
                out.write(buffer, 0, read);
            }
            if (total == 0) {
                throw ApiFailure.invalid("A non-empty ticket file (PDF, PNG, or JPEG) is required.");
            }
            return out.toByteArray();
        } catch (IOException io) {
            throw ApiFailure.invalid("Unable to read uploaded file.");
        }
    }

    private void validatePdfHeader(byte[] bytes) {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            if (doc.isEncrypted()) {
                throw ApiFailure.invalid("Encrypted or password-protected PDF files are not supported.");
            }
            int pages = doc.getNumberOfPages();
            if (pages <= 0) {
                throw ApiFailure.invalid("PDF file contains no pages.");
            }
            if (pages > maxPdfPages) {
                throw ApiFailure.invalid("PDF exceeds the maximum allowed page count of " + maxPdfPages + ".");
            }
            for (int i = 0; i < pages; i++) {
                checkPagePixelLimit(doc.getPage(i), scanDpi);
            }
        } catch (InvalidPasswordException encrypted) {
            throw ApiFailure.invalid("Encrypted or password-protected PDF files are not supported.");
        } catch (ApiFailure failure) {
            throw failure;
        } catch (IOException | RuntimeException corrupt) {
            throw ApiFailure.invalid("Corrupt or unreadable PDF file.");
        }
    }

    private void validateImageDimensions(byte[] bytes) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (iis == null) {
                throw ApiFailure.invalid("Corrupt or unreadable image file.");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw ApiFailure.unsupportedMediaType("Only PDF, PNG, and JPEG files are supported.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0) {
                    throw ApiFailure.invalid("Corrupt or unreadable image file.");
                }
                if ((long) width * (long) height > maxImagePixels) {
                    throw ApiFailure.payloadTooLarge("Image dimensions exceed the maximum allowed pixel count.");
                }
            } finally {
                reader.dispose();
            }
        } catch (ApiFailure failure) {
            throw failure;
        } catch (IOException | RuntimeException corrupt) {
            throw ApiFailure.invalid("Corrupt or unreadable image file.");
        }
    }

    private List<String> scanPdf(byte[] bytes) {
        Set<String> payloads = new LinkedHashSet<>();
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            if (doc.isEncrypted()) {
                throw ApiFailure.invalid("Encrypted or password-protected PDF files are not supported.");
            }
            int pages = doc.getNumberOfPages();
            // Fast path: scan native embedded raster images first (preserves resolution & adds quiet zone).
            scanEmbeddedPdfImages(doc, pages, payloads);
            if (!hasBcbpCandidate(payloads)) {
                PDFRenderer renderer = new PDFRenderer(doc);
                scanPdfPass(doc, renderer, pages, scanDpi, false, payloads);
                if (!hasBcbpCandidate(payloads) && retryDpi > scanDpi) {
                    scanPdfPass(doc, renderer, pages, retryDpi, true, payloads);
                }
            }
        } catch (InvalidPasswordException encrypted) {
            throw ApiFailure.invalid("Encrypted or password-protected PDF files are not supported.");
        } catch (ApiFailure failure) {
            throw failure;
        } catch (IOException | RuntimeException corrupt) {
            throw ApiFailure.invalid("Corrupt or unreadable PDF file.");
        }
        return List.copyOf(payloads);
    }

    private void scanEmbeddedPdfImages(PDDocument doc, int pages, Set<String> payloads) {
        int inspected = 0;
        for (int i = 0; i < pages && inspected < MAX_EMBEDDED_IMAGES_PER_PDF; i++) {
            checkInterrupted();
            PDResources resources = doc.getPage(i).getResources();
            if (resources == null) {
                continue;
            }
            for (COSName name : resources.getXObjectNames()) {
                checkInterrupted();
                if (inspected >= MAX_EMBEDDED_IMAGES_PER_PDF) {
                    break;
                }
                try {
                    if (!resources.isImageXObject(name)) {
                        continue;
                    }
                    PDXObject xObject = resources.getXObject(name);
                    if (!(xObject instanceof PDImageXObject imgObj)) {
                        continue;
                    }
                    int w = imgObj.getWidth();
                    int h = imgObj.getHeight();
                    if (w < MIN_EMBEDDED_IMAGE_DIM || h < MIN_EMBEDDED_IMAGE_DIM) {
                        continue;
                    }
                    if ((long) w * (long) h > maxImagePixels) {
                        continue;
                    }
                    inspected++;
                    BufferedImage raw = imgObj.getImage();
                    if (raw == null) {
                        continue;
                    }
                    BufferedImage padded = addQuietZone(raw);
                    raw.flush();
                    try {
                        scanBufferedImage(padded, false, payloads);
                    } finally {
                        padded.flush();
                    }
                } catch (IOException ignored) {
                    // Fall back to rendered page scan if an individual image XObject cannot be extracted.
                }
            }
        }
    }

    private void scanPdfPass(
            PDDocument doc,
            PDFRenderer renderer,
            int pages,
            float targetDpi,
            boolean thorough,
            Set<String> payloads) throws IOException {
        for (int i = 0; i < pages; i++) {
            checkInterrupted();
            float effectiveDpi = capDpiForPage(doc.getPage(i), targetDpi);
            if (effectiveDpi < scanDpi) {
                continue;
            }
            BufferedImage pageImage = renderer.renderImageWithDPI(i, effectiveDpi, ImageType.RGB);
            try {
                scanBufferedImage(pageImage, thorough, payloads);
            } finally {
                pageImage.flush();
            }
        }
    }

    private List<String> scanImage(byte[] bytes) {
        BufferedImage image = decodeImageBounded(bytes);
        try {
            Set<String> payloads = new LinkedHashSet<>();
            scanBufferedImage(image, true, payloads);
            return List.copyOf(payloads);
        } finally {
            image.flush();
        }
    }

    private BufferedImage decodeImageBounded(byte[] bytes) {
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            if (iis == null) {
                throw ApiFailure.invalid("Corrupt or unreadable image file.");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                throw ApiFailure.unsupportedMediaType("Only PDF, PNG, and JPEG files are supported.");
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * (long) height > maxImagePixels) {
                    throw ApiFailure.payloadTooLarge("Image dimensions exceed the maximum allowed pixel count.");
                }
                BufferedImage decoded = reader.read(0);
                if (decoded == null) {
                    throw ApiFailure.invalid("Corrupt or unreadable image file.");
                }
                return decoded;
            } finally {
                reader.dispose();
            }
        } catch (ApiFailure failure) {
            throw failure;
        } catch (IOException | RuntimeException corrupt) {
            throw ApiFailure.invalid("Corrupt or unreadable image file.");
        }
    }

    private void scanBufferedImage(BufferedImage original, boolean thorough, Set<String> payloads) {
        Map<DecodeHintType, Object> pdf417Hints = pdf417Hints(true);
        Map<DecodeHintType, Object> fast2dHints = nonPdf417Hints(false);
        Map<DecodeHintType, Object> hard2dHints = nonPdf417Hints(true);

        for (int angle : PRIMARY_ROTATIONS) {
            checkInterrupted();
            BufferedImage target = angle == 0 ? original : rotate(original, angle);
            try {
                LuminanceSource source = new BufferedImageLuminanceSource(target);
                Set<String> foundOnOrientation = new LinkedHashSet<>();

                // Separate PDF417Reader from GenericMultipleBarcodeReader so promo QR codes
                // never trigger exponential recursive TRY_HARDER PDF417 quadrant scans.
                decodePdf417(source, pdf417Hints, false, foundOnOrientation);
                if (!hasBcbpCandidate(foundOnOrientation)) {
                    decodeOther2d(source, angle == 0 ? fast2dHints : hard2dHints, angle == 0, foundOnOrientation);
                }
                if (thorough && !hasBcbpCandidate(foundOnOrientation)) {
                    decodePdf417(source, pdf417Hints, true, foundOnOrientation);
                }
                if (thorough && !hasBcbpCandidate(foundOnOrientation)) {
                    LuminanceSource inverted = new InvertedLuminanceSource(source);
                    decodePdf417(inverted, pdf417Hints, false, foundOnOrientation);
                    if (!hasBcbpCandidate(foundOnOrientation)) {
                        decodeOther2d(inverted, hard2dHints, false, foundOnOrientation);
                    }
                }
                payloads.addAll(foundOnOrientation);
                if (hasBcbpCandidate(foundOnOrientation)) {
                    return;
                }
            } finally {
                if (target != original) {
                    target.flush();
                }
            }
        }
    }

    private static void decodePdf417(
            LuminanceSource source,
            Map<DecodeHintType, Object> hints,
            boolean useHistogram,
            Set<String> payloads) {
        PDF417Reader reader = new PDF417Reader();
        BinaryBitmap bitmap = new BinaryBitmap(
                useHistogram ? new GlobalHistogramBinarizer(source) : new HybridBinarizer(source));
        try {
            Result[] results = reader.decodeMultiple(bitmap, hints);
            addResults(results, payloads);
        } catch (NotFoundException ignored) {
            try {
                Result single = reader.decode(bitmap, hints);
                if (single != null && single.getText() != null) {
                    payloads.add(single.getText());
                }
            } catch (ReaderException ignoredSingle) {
                // No readable PDF417 found on this pass.
            }
        } finally {
            reader.reset();
        }
    }

    private static void decodeOther2d(
            LuminanceSource source,
            Map<DecodeHintType, Object> hints,
            boolean allowMultiple,
            Set<String> payloads) {
        MultiFormatReader reader = new MultiFormatReader();
        try {
            BinaryBitmap bitmap = new BinaryBitmap(new HybridBinarizer(source));
            if (allowMultiple) {
                GenericMultipleBarcodeReader multiReader = new GenericMultipleBarcodeReader(reader);
                try {
                    Result[] results = multiReader.decodeMultiple(bitmap, hints);
                    addResults(results, payloads);
                } catch (NotFoundException ignored) {
                    trySingle(reader, bitmap, hints, payloads);
                }
            } else {
                trySingle(reader, bitmap, hints, payloads);
            }
        } finally {
            reader.reset();
        }
    }

    private static void trySingle(
            MultiFormatReader reader,
            BinaryBitmap bitmap,
            Map<DecodeHintType, Object> hints,
            Set<String> payloads) {
        try {
            Result single = reader.decode(bitmap, hints);
            if (single != null && single.getText() != null) {
                payloads.add(single.getText());
            }
        } catch (NotFoundException ignored) {
            // No barcode readable on this pass.
        } finally {
            reader.reset();
        }
    }

    private static void addResults(Result[] results, Set<String> payloads) {
        if (results == null) {
            return;
        }
        for (Result result : results) {
            if (result != null && result.getText() != null) {
                payloads.add(result.getText());
            }
        }
    }

    private static boolean hasBcbpCandidate(Set<String> payloads) {
        for (String payload : payloads) {
            BcbpParser.Status status = BcbpParser.parse(payload).status();
            if (status == BcbpParser.Status.VALID || status == BcbpParser.Status.UNSUPPORTED_MULTI_LEG) {
                return true;
            }
        }
        return false;
    }

    private static BufferedImage addQuietZone(BufferedImage source) {
        int w = source.getWidth() + QUIET_ZONE_PX * 2;
        int h = source.getHeight() + QUIET_ZONE_PX * 2;
        BufferedImage padded = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = padded.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, w, h);
            g.drawImage(source, QUIET_ZONE_PX, QUIET_ZONE_PX, null);
        } finally {
            g.dispose();
        }
        return padded;
    }

    private void checkPagePixelLimit(PDPage page, float dpi) {
        PDRectangle box = page.getCropBox() != null ? page.getCropBox() : page.getMediaBox();
        if (box == null || box.getWidth() <= 0 || box.getHeight() <= 0) {
            throw ApiFailure.invalid("PDF page dimensions are invalid.");
        }
        double widthPx = Math.ceil((box.getWidth() / 72.0) * dpi);
        double heightPx = Math.ceil((box.getHeight() / 72.0) * dpi);
        if (widthPx * heightPx > maxImagePixels) {
            throw ApiFailure.payloadTooLarge("PDF page dimensions exceed the maximum allowed pixel count.");
        }
    }

    private float capDpiForPage(PDPage page, float requestedDpi) {
        PDRectangle box = page.getCropBox() != null ? page.getCropBox() : page.getMediaBox();
        if (box == null || box.getWidth() <= 0 || box.getHeight() <= 0) {
            return requestedDpi;
        }
        double pixelsAtRequested = Math.ceil((box.getWidth() / 72.0) * requestedDpi)
                * Math.ceil((box.getHeight() / 72.0) * requestedDpi);
        if (pixelsAtRequested <= maxImagePixels) {
            return requestedDpi;
        }
        double areaPts = (box.getWidth() / 72.0) * (box.getHeight() / 72.0);
        double maxDpi = Math.floor(Math.sqrt(maxImagePixels / areaPts));
        return (float) maxDpi;
    }

    private static BufferedImage rotate(BufferedImage source, int angleDegrees) {
        int w = source.getWidth();
        int h = source.getHeight();
        boolean swap = angleDegrees == 90 || angleDegrees == 270;
        BufferedImage rotated = new BufferedImage(swap ? h : w, swap ? w : h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rotated.createGraphics();
        try {
            AffineTransform transform = new AffineTransform();
            switch (angleDegrees) {
                case 90 -> {
                    transform.translate(h, 0);
                    transform.rotate(Math.toRadians(90));
                }
                case 180 -> {
                    transform.translate(w, h);
                    transform.rotate(Math.toRadians(180));
                }
                case 270 -> {
                    transform.translate(0, w);
                    transform.rotate(Math.toRadians(270));
                }
                default -> { }
            }
            g.drawImage(source, transform, null);
        } finally {
            g.dispose();
        }
        return rotated;
    }

    private static Map<DecodeHintType, Object> pdf417Hints(boolean tryHarder) {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, List.of(BarcodeFormat.PDF_417));
        if (tryHarder) {
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        }
        return hints;
    }

    private static Map<DecodeHintType, Object> nonPdf417Hints(boolean tryHarder) {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, NON_PDF417_FORMATS);
        if (tryHarder) {
            hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        }
        return hints;
    }

    private static void checkInterrupted() {
        if (Thread.currentThread().isInterrupted()) {
            throw ApiFailure.processingUnavailable("Ticket scanning timed out. Please retry.");
        }
    }
}
