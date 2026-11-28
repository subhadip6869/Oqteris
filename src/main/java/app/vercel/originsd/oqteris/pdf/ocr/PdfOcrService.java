package app.vercel.originsd.oqteris.pdf.ocr;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.util.Matrix;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Service that renders PDF pages, runs OCR via {@link Tess4jOcrEngine}, and embeds
 * an invisible, searchable, and editable PDF text layer ({@link RenderingMode#NEITHER})
 * aligned to the scanned page content.
 */
public class PdfOcrService {

    public record OcrSummary(int processedPages, int skippedPages, int totalWords, boolean cancelled) {
    }

    private final Tess4jOcrEngine engine;

    public PdfOcrService() {
        this(new Tess4jOcrEngine());
    }

    public PdfOcrService(Tess4jOcrEngine engine) {
        this.engine = engine;
    }

    /**
     * Runs OCR on the configured page range of {@code doc} and embeds invisible text objects
     * directly into each processed page's content stream.
     */
    public OcrSummary recognizeAndEmbed(PDDocument doc,
                                        OcrOptions options,
                                        AtomicBoolean cancelled,
                                        BiConsumer<Integer, Integer> progressCallback) throws IOException {
        if (doc == null || doc.getNumberOfPages() == 0) {
            return new OcrSummary(0, 0, 0, false);
        }

        int totalDocPages = doc.getNumberOfPages();
        int start = Math.max(0, Math.min(totalDocPages - 1, options.startPage()));
        int end = Math.max(start, Math.min(totalDocPages - 1, options.endPage()));
        int totalToProcess = (end - start) + 1;

        PDFRenderer renderer = new PDFRenderer(doc);
        PDFont font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);

        int processed = 0;
        int skipped = 0;
        int totalWords = 0;

        for (int p = start; p <= end; p++) {
            if (cancelled != null && cancelled.get()) {
                return new OcrSummary(processed, skipped, totalWords, true);
            }
            if (progressCallback != null) {
                progressCallback.accept(p - start + 1, totalToProcess);
            }

            if (options.skipPagesWithText() && pageHasSelectableText(doc, p)) {
                skipped++;
                continue;
            }

            BufferedImage pageImage = renderer.renderImageWithDPI(p, options.dpi(), ImageType.RGB);
            List<OcrWord> words = engine.recognize(pageImage, options.language());
            if (!words.isEmpty()) {
                embedInvisibleText(doc, doc.getPage(p), font, words, options.dpi(),
                        pageImage.getWidth(), pageImage.getHeight());
                totalWords += words.size();
            }
            processed++;
        }

        return new OcrSummary(processed, skipped, totalWords, false);
    }

    /**
     * Checks whether a page already contains selectable text.
     */
    static boolean pageHasSelectableText(PDDocument doc, int pageIndex) {
        try {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(pageIndex + 1);
            stripper.setEndPage(pageIndex + 1);
            String text = stripper.getText(doc);
            return text != null && !text.isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Embeds recognized words as standard PDF text objects using {@link RenderingMode#NEITHER}
     * (invisible, searchable, selectable, and editable by future PDF text editors).
     */
    static void embedInvisibleText(PDDocument doc,
                                   PDPage page,
                                   PDFont font,
                                   List<OcrWord> words,
                                   float dpi,
                                   int imageWidthPx,
                                   int imageHeightPx) throws IOException {
        PDRectangle box = page.getCropBox() != null ? page.getCropBox() : page.getMediaBox();
        if (box == null) {
            box = PDRectangle.A4;
        }
        double scale = 72.0 / dpi;
        int rotation = ((page.getRotation() % 360) + 360) % 360;

        try (PDPageContentStream cs = new PDPageContentStream(
                doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
            cs.setRenderingMode(RenderingMode.NEITHER);

            // Undo page rotation transform so coordinates map cleanly to the visual top-down image
            if (rotation == 90) {
                cs.transform(Matrix.getRotateInstance(Math.toRadians(90), box.getUpperRightX(), box.getLowerLeftY()));
            } else if (rotation == 180) {
                cs.transform(Matrix.getRotateInstance(Math.toRadians(180), box.getUpperRightX(), box.getUpperRightY()));
            } else if (rotation == 270) {
                cs.transform(Matrix.getRotateInstance(Math.toRadians(270), box.getLowerLeftX(), box.getUpperRightY()));
            }

            double originX = (rotation == 0) ? box.getLowerLeftX() : 0.0;
            double topY = (rotation == 0)
                    ? box.getUpperRightY()
                    : (rotation == 90 || rotation == 270 ? box.getWidth() : box.getHeight());

            for (OcrWord word : words) {
                String safeText = sanitizeForType1Font(word.text());
                if (safeText.isBlank()) {
                    continue;
                }

                double pdfX = originX + word.x() * scale;
                double pdfH = Math.max(4.0, word.height() * scale);
                double pdfW = Math.max(1.0, word.width() * scale);
                double pdfY = topY - (word.y() * scale) - (pdfH * 0.82);

                float fontSize = (float) Math.max(4.0, pdfH * 0.88);
                float rawWidth = font.getStringWidth(safeText) / 1000f * fontSize;
                float hScale = (rawWidth > 0.01f) ? (float) ((pdfW / rawWidth) * 100.0) : 100f;
                hScale = Math.max(20f, Math.min(500f, hScale));

                cs.beginText();
                cs.setFont(font, fontSize);
                cs.setHorizontalScaling(hScale);
                cs.newLineAtOffset((float) pdfX, (float) pdfY);
                cs.showText(safeText);
                cs.endText();
            }
        }
    }

    /**
     * Normalizes common Unicode punctuation and strips characters unsupported by WinAnsiEncoding
     * so {@link PDType1Font} never throws on unusual OCR glyphs.
     */
    static String sanitizeForType1Font(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String normalized = text
                .replace('\u2018', '\'')
                .replace('\u2019', '\'')
                .replace('\u201C', '"')
                .replace('\u201D', '"')
                .replace('\u2013', '-')
                .replace('\u2014', '-')
                .replace('\u00A0', ' ');

        StringBuilder sb = new StringBuilder(normalized.length());
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (c >= 0x20 && c <= 0xFF && c != 0x7F) {
                sb.append(c);
            } else if (Character.isWhitespace(c)) {
                sb.append(' ');
            }
        }
        return sb.toString().trim();
    }
}
