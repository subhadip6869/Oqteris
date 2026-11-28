package app.vercel.originsd.oqteris.pdf.ocr;

import app.vercel.originsd.oqteris.pdf.model.PdfPageContent;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

public class PdfOcrServiceTest {

    @Test
    public void testOcrEmbedsSearchableTextLayerOnScannedImagePage() throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);

            // Render crisp text into a raster image (simulating a scanned PDF with no text layer)
            BufferedImage scanImg = new BufferedImage(1200, 400, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = scanImg.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, scanImg.getWidth(), scanImg.getHeight());
            g.setColor(Color.BLACK);
            g.setFont(new Font("SansSerif", Font.BOLD, 72));
            g.drawString("INVOICE 2026", 100, 220);
            g.dispose();

            PDImageXObject pdImage = LosslessFactory.createFromImage(doc, scanImg);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(pdImage, 50, 550, 450, 150);
            }

            // Confirm page has no selectable text before OCR
            assertTrue(PdfPageContent.findMatches(doc, 0, "INVOICE").isEmpty());

            PdfOcrService service = new PdfOcrService();
            OcrOptions opts = new OcrOptions("eng", 300f, 0, 0, true);
            PdfOcrService.OcrSummary summary = service.recognizeAndEmbed(doc, opts, new AtomicBoolean(false), null);

            assertEquals(1, summary.processedPages());
            assertEquals(0, summary.skippedPages());
            assertFalse(summary.cancelled());
            assertTrue(summary.totalWords() >= 1, "OCR should recognize at least 1 word");

            String extracted = new PDFTextStripper().getText(doc);
            assertTrue(extracted.toUpperCase().contains("INVOICE"),
                    "Embedded invisible text layer should contain 'INVOICE', got: " + extracted);

            List<PdfPageContent.SearchMatch> matches = PdfPageContent.findMatches(doc, 0, "INVOICE");
            assertFalse(matches.isEmpty(), "Find should locate OCR-embedded 'INVOICE' with bounding box");
        }
    }

    @Test
    public void testSkipPagesWithExistingText() throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.beginText();
                cs.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                cs.newLineAtOffset(50, 750);
                cs.showText("Already searchable text");
                cs.endText();
            }

            PdfOcrService service = new PdfOcrService();
            OcrOptions opts = new OcrOptions("eng", 300f, 0, 0, true);
            PdfOcrService.OcrSummary summary = service.recognizeAndEmbed(doc, opts, new AtomicBoolean(false), null);

            assertEquals(0, summary.processedPages());
            assertEquals(1, summary.skippedPages());
            assertEquals(0, summary.totalWords());
        }
    }
}
