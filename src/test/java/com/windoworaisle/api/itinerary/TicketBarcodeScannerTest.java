package com.windoworaisle.api.itinerary;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.aztec.AztecWriter;
import com.google.zxing.client.j2se.MatrixToImageWriter;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.datamatrix.DataMatrixWriter;
import com.google.zxing.pdf417.PDF417Writer;
import com.google.zxing.qrcode.QRCodeWriter;
import com.windoworaisle.api.exception.ApiFailure;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TicketBarcodeScannerTest {
    private static final String SAMPLE_BCBP = BcbpParserTest.buildBcbp(
            1, "SYNTHETIC/TEST", "PNR001", "BLR", "CCU", "6E", "6439", "359", "012A", "00010", "");

    private final TicketBarcodeScanner scanner =
            new TicketBarcodeScanner(5 * 1024 * 1024L, 5, 25_000_000L, 150f, 250f, 10L, 2);

    @AfterEach
    void tearDown() {
        scanner.shutdown();
    }

    static byte[] encodeImage(BarcodeFormat format, String text, String formatName, int width, int height) throws Exception {
        BufferedImage barcode = renderBarcode(format, text, width, height);
        BufferedImage canvas = new BufferedImage(barcode.getWidth() + 40, barcode.getHeight() + 40, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, canvas.getWidth(), canvas.getHeight());
        g.drawImage(barcode, 20, 20, null);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(canvas, formatName, out);
        return out.toByteArray();
    }

    static BufferedImage renderBarcode(BarcodeFormat format, String text, int width, int height) throws Exception {
        BitMatrix matrix = switch (format) {
            case QR_CODE -> new QRCodeWriter().encode(text, format, width, height);
            case PDF_417 -> new PDF417Writer().encode(text, format, width, height);
            case AZTEC -> new AztecWriter().encode(text, format, width, height);
            case DATA_MATRIX -> new DataMatrixWriter().encode(text, format, width, height);
            default -> throw new IllegalArgumentException("Unsupported: " + format);
        };
        BufferedImage binary = MatrixToImageWriter.toBufferedImage(matrix);
        BufferedImage rgb = new BufferedImage(binary.getWidth(), binary.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.drawImage(binary, 0, 0, null);
        g.dispose();
        return rgb;
    }

    static byte[] createPdf(List<BufferedImage> pageImages, String password) throws Exception {
        try (PDDocument doc = new PDDocument()) {
            for (BufferedImage img : pageImages) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                if (img != null) {
                    var pdImg = LosslessFactory.createFromImage(doc, img);
                    try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                        float scale = Math.min(400f / img.getWidth(), 300f / img.getHeight());
                        float drawW = img.getWidth() * scale;
                        float drawH = img.getHeight() * scale;
                        stream.drawImage(pdImg, 80, 400, drawW, drawH);
                    }
                }
            }
            if (password != null) {
                doc.protect(new StandardProtectionPolicy(password, password, new AccessPermission()));
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void decodesQrPdf417AztecAndDataMatrixFromPngJpegAndPdf() throws Exception {
        assertThat(scanner.scanUpload(new MockMultipartFile(
                "file", "qr.png", "image/png", encodeImage(BarcodeFormat.QR_CODE, SAMPLE_BCBP, "png", 260, 260))))
                .contains(SAMPLE_BCBP);
        assertThat(scanner.scanUpload(new MockMultipartFile(
                "file", "pdf417.jpg", "image/jpeg", encodeImage(BarcodeFormat.PDF_417, SAMPLE_BCBP, "jpg", 500, 180))))
                .contains(SAMPLE_BCBP);
        assertThat(scanner.scanUpload(new MockMultipartFile(
                "file", "aztec.png", "image/png", encodeImage(BarcodeFormat.AZTEC, SAMPLE_BCBP, "png", 260, 260))))
                .contains(SAMPLE_BCBP);
        assertThat(scanner.scanUpload(new MockMultipartFile(
                "file", "dm.png", "image/png", encodeImage(BarcodeFormat.DATA_MATRIX, SAMPLE_BCBP, "png", 260, 260))))
                .contains(SAMPLE_BCBP);

        byte[] pdfBytes = createPdf(List.of(
                new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB),
                renderBarcode(BarcodeFormat.QR_CODE, SAMPLE_BCBP, 320, 320)), null);
        assertThat(scanner.scanUpload(new MockMultipartFile("file", "ticket.pdf", "application/pdf", pdfBytes)))
                .contains(SAMPLE_BCBP);
    }

    @Test
    void decodesRotatedInvertedAndMultipleBarcodesOnSameImage() throws Exception {
        BufferedImage qr = renderBarcode(BarcodeFormat.QR_CODE, SAMPLE_BCBP, 260, 260);
        BufferedImage rotated = new BufferedImage(qr.getHeight() + 40, qr.getWidth() + 40, BufferedImage.TYPE_INT_RGB);
        Graphics2D rg = rotated.createGraphics();
        rg.setColor(Color.WHITE);
        rg.fillRect(0, 0, rotated.getWidth(), rotated.getHeight());
        AffineTransform at = new AffineTransform();
        at.translate(qr.getHeight() + 20, 20);
        at.rotate(Math.toRadians(90));
        rg.drawImage(qr, at, null);
        rg.dispose();
        ByteArrayOutputStream rotOut = new ByteArrayOutputStream();
        ImageIO.write(rotated, "png", rotOut);
        assertThat(scanner.scanUpload(new MockMultipartFile("file", "rot.png", "image/png", rotOut.toByteArray())))
                .contains(SAMPLE_BCBP);

        // Inverted dark-mode screenshot.
        BufferedImage inverted = new BufferedImage(qr.getWidth() + 40, qr.getHeight() + 40, BufferedImage.TYPE_INT_RGB);
        Graphics2D ig = inverted.createGraphics();
        ig.setColor(Color.BLACK);
        ig.fillRect(0, 0, inverted.getWidth(), inverted.getHeight());
        ig.dispose();
        for (int y = 0; y < qr.getHeight(); y++) {
            for (int x = 0; x < qr.getWidth(); x++) {
                int rgb = qr.getRGB(x, y);
                inverted.setRGB(x + 20, y + 20, 0xFFFFFF ^ (rgb & 0xFFFFFF));
            }
        }
        ByteArrayOutputStream invOut = new ByteArrayOutputStream();
        ImageIO.write(inverted, "png", invOut);
        assertThat(scanner.scanUpload(new MockMultipartFile("file", "inv.png", "image/png", invOut.toByteArray())))
                .contains(SAMPLE_BCBP);

        // Promo QR + BCBP PDF417 side by side.
        BufferedImage promo = renderBarcode(BarcodeFormat.QR_CODE, "https://example.invalid/promo", 200, 200);
        BufferedImage pass = renderBarcode(BarcodeFormat.PDF_417, SAMPLE_BCBP, 460, 160);
        BufferedImage combo = new BufferedImage(800, 320, BufferedImage.TYPE_INT_RGB);
        Graphics2D cg = combo.createGraphics();
        cg.setColor(Color.WHITE);
        cg.fillRect(0, 0, 800, 320);
        cg.drawImage(promo, 30, 60, null);
        cg.drawImage(pass, 290, 80, null);
        cg.dispose();
        ByteArrayOutputStream comboOut = new ByteArrayOutputStream();
        ImageIO.write(combo, "png", comboOut);
        List<String> decoded = scanner.scanUpload(new MockMultipartFile("file", "combo.png", "image/png", comboOut.toByteArray()));
        assertThat(decoded).contains(SAMPLE_BCBP);
    }

    @Test
    void decodesFourPagePdfWithMultiplePromoQrsAndCornerVerticalPdf417Fast() throws Exception {
        // Synthetic 4-page layout: page 1 banner, page 2 four promo QRs, page 3 blank/icons,
        // page 4 vertical 90-degree rotated PDF417 placed in the top-right corner.
        BufferedImage promoPage = new BufferedImage(800, 1100, BufferedImage.TYPE_INT_RGB);
        Graphics2D pg = promoPage.createGraphics();
        pg.setColor(Color.WHITE);
        pg.fillRect(0, 0, 800, 1100);
        for (int i = 0; i < 4; i++) {
            BufferedImage promo = renderBarcode(BarcodeFormat.QR_CODE, "https://example.invalid/promo/" + i, 150, 150);
            pg.drawImage(promo, (i % 2) * 350 + 60, (i / 2) * 320 + 60, null);
        }
        pg.dispose();

        BufferedImage pass = renderBarcode(BarcodeFormat.PDF_417, SAMPLE_BCBP, 440, 140);
        BufferedImage verticalPass = new BufferedImage(pass.getHeight(), pass.getWidth(), BufferedImage.TYPE_INT_RGB);
        Graphics2D vg = verticalPass.createGraphics();
        vg.setColor(Color.WHITE);
        vg.fillRect(0, 0, verticalPass.getWidth(), verticalPass.getHeight());
        AffineTransform vat = new AffineTransform();
        vat.translate(pass.getHeight(), 0);
        vat.rotate(Math.toRadians(90));
        vg.drawImage(pass, vat, null);
        vg.dispose();

        byte[] pdfBytes;
        try (PDDocument doc = new PDDocument()) {
            // Page 1: busy banner
            PDPage p1 = new PDPage(PDRectangle.A4);
            doc.addPage(p1);
            BufferedImage banner = new BufferedImage(600, 400, BufferedImage.TYPE_INT_RGB);
            try (PDPageContentStream s1 = new PDPageContentStream(doc, p1)) {
                s1.drawImage(LosslessFactory.createFromImage(doc, banner), 40, 100, 515, 250);
            }
            // Page 2: 4 promo QRs
            PDPage p2 = new PDPage(PDRectangle.A4);
            doc.addPage(p2);
            try (PDPageContentStream s2 = new PDPageContentStream(doc, p2)) {
                s2.drawImage(LosslessFactory.createFromImage(doc, promoPage), 0, 0, PDRectangle.A4.getWidth(), PDRectangle.A4.getHeight());
            }
            // Page 3: blank
            doc.addPage(new PDPage(PDRectangle.A4));
            // Page 4: narrow vertical PDF417 in the top-right corner
            PDPage p4 = new PDPage(PDRectangle.A4);
            doc.addPage(p4);
            try (PDPageContentStream s4 = new PDPageContentStream(doc, p4)) {
                s4.drawImage(LosslessFactory.createFromImage(doc, verticalPass), PDRectangle.A4.getWidth() - 55, PDRectangle.A4.getHeight() - 185, 38, 130);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            pdfBytes = out.toByteArray();
        }

        long startMs = System.nanoTime() / 1_000_000L;
        List<String> decoded = scanner.scanUpload(new MockMultipartFile("file", "four-page.pdf", "application/pdf", pdfBytes));
        long elapsedMs = (System.nanoTime() / 1_000_000L) - startMs;
        assertThat(decoded).contains(SAMPLE_BCBP);
        assertThat(elapsedMs).isLessThan(5_000L);
    }

    @Test
    void rejectsSpoofedOversizedEncryptedCorruptAndTooManyPagesFiles() throws Exception {
        // Spoofed MIME/extension (plain text pretending to be PDF).
        assertThatThrownBy(() -> scanner.scanUpload(
                new MockMultipartFile("file", "fake.pdf", "application/pdf", "hello world".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("UNSUPPORTED_FILE_TYPE");

        // Empty file.
        assertThatThrownBy(() -> scanner.scanUpload(new MockMultipartFile("file", "empty.png", "image/png", new byte[0])))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");

        // Oversized (> 5 MB).
        byte[] oversized = new byte[5 * 1024 * 1024 + 10];
        assertThatThrownBy(() -> scanner.scanUpload(new MockMultipartFile("file", "big.png", "image/png", oversized)))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("FILE_TOO_LARGE");

        // Encrypted PDF.
        byte[] encrypted = createPdf(List.of(renderBarcode(BarcodeFormat.QR_CODE, SAMPLE_BCBP, 200, 200)), "secret");
        assertThatThrownBy(() -> scanner.scanUpload(new MockMultipartFile("file", "enc.pdf", "application/pdf", encrypted)))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");

        // Corrupt PDF bytes with PDF magic header.
        assertThatThrownBy(() -> scanner.scanUpload(
                new MockMultipartFile("file", "bad.pdf", "application/pdf", "%PDF-1.7\ngarbage".getBytes(StandardCharsets.UTF_8))))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");

        // PDF with 6 pages (> 5 limit).
        byte[] sixPages = createPdf(List.of(
                new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB),
                new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB),
                new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB),
                new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB),
                new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB),
                new BufferedImage(50, 50, BufferedImage.TYPE_INT_RGB)), null);
        assertThatThrownBy(() -> scanner.scanUpload(new MockMultipartFile("file", "six.pdf", "application/pdf", sixPages)))
                .isInstanceOf(ApiFailure.class)
                .extracting("code").isEqualTo("VALIDATION_ERROR");

        // Blank PNG returns empty list (inconclusive, not an error).
        BufferedImage blank = new BufferedImage(300, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = blank.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 300, 300);
        g.dispose();
        ByteArrayOutputStream blankOut = new ByteArrayOutputStream();
        ImageIO.write(blank, "png", blankOut);
        assertThat(scanner.scanUpload(new MockMultipartFile("file", "blank.png", "image/png", blankOut.toByteArray())))
                .isEmpty();

        // Excessive image dimensions rejected before decoding pixels.
        TicketBarcodeScanner tinyPixelLimit =
                new TicketBarcodeScanner(5 * 1024 * 1024L, 5, 100L, 150f, 250f, 10L, 1);
        try {
            assertThatThrownBy(() -> tinyPixelLimit.scanUpload(
                    new MockMultipartFile("file", "large-dim.png", "image/png", blankOut.toByteArray())))
                    .isInstanceOf(ApiFailure.class)
                    .extracting("code").isEqualTo("FILE_TOO_LARGE");
        } finally {
            tinyPixelLimit.shutdown();
        }
    }
}
