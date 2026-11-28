package app.vercel.originsd.oqteris.pdf;

import app.vercel.originsd.oqteris.pdf.model.PdfAnnotation;
import app.vercel.originsd.oqteris.pdf.model.PdfDocumentModel;
import javafx.scene.paint.Color;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class PdfPageArrangementTest {

    @TempDir
    Path tempDir;

    private File createSamplePdf(String filename, String... pageTexts) throws IOException {
        File file = tempDir.resolve(filename).toFile();
        try (PDDocument doc = new PDDocument()) {
            PDType1Font font = new PDType1Font(Standard14Fonts.FontName.HELVETICA);
            for (String text : pageTexts) {
                PDPage page = new PDPage(PDRectangle.A4);
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    cs.beginText();
                    cs.setFont(font, 12);
                    cs.newLineAtOffset(50, 750);
                    cs.showText(text);
                    cs.endText();
                }
            }
            doc.save(file);
        }
        return file;
    }

    private String pageText(PdfDocumentModel model, int pageIndex) throws IOException {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setStartPage(pageIndex + 1);
        stripper.setEndPage(pageIndex + 1);
        return stripper.getText(model.getPdDocument()).trim();
    }

    @Test
    public void testCopyCutAndPastePages() throws IOException {
        File pdf = createSamplePdf("sample.pdf", "PageOne", "PageTwo", "PageThree");
        try (PdfDocumentModel model = new PdfDocumentModel(pdf)) {
            model.addAnnotation(new PdfAnnotation(PdfAnnotation.Type.NOTE, 1, 0.1, 0.1, 0.2, 0.2, Color.YELLOW, "OnTwo"));

            // Copy page 0 and paste at index 2 (between PageTwo and PageThree)
            byte[] copied = model.exportPageToBytes(0);
            int inserted = model.pastePageFromBytes(copied, 2);
            assertEquals(1, inserted);
            assertEquals(4, model.getPageCount());
            assertEquals("PageOne", pageText(model, 0));
            assertEquals("PageTwo", pageText(model, 1));
            assertEquals("PageOne", pageText(model, 2));
            assertEquals("PageThree", pageText(model, 3));
            assertEquals(1, model.getAnnotations().get(0).getPageIndex());

            // Cut page 1 (PageTwo) and paste at index 0
            byte[] cutBytes = model.exportPageToBytes(1);
            model.removePage(1);
            assertEquals(3, model.getPageCount());
            assertTrue(model.getAnnotations().isEmpty(), "Annotation on removed page should be removed");

            model.pastePageFromBytes(cutBytes, 0);
            assertEquals(4, model.getPageCount());
            assertEquals("PageTwo", pageText(model, 0));
            assertEquals("PageOne", pageText(model, 1));
            assertEquals("PageOne", pageText(model, 2));
            assertEquals("PageThree", pageText(model, 3));
            assertTrue(model.isModified());
        }
    }

    @Test
    public void testMoveAndRearrangePages() throws IOException {
        File pdf = createSamplePdf("rearrange.pdf", "Alpha", "Beta", "Gamma", "Delta");
        try (PdfDocumentModel model = new PdfDocumentModel(pdf)) {
            model.addAnnotation(new PdfAnnotation(PdfAnnotation.Type.HIGHLIGHT, 0, 0.1, 0.1, 0.2, 0.05, Color.YELLOW, "A"));
            model.addAnnotation(new PdfAnnotation(PdfAnnotation.Type.HIGHLIGHT, 2, 0.1, 0.1, 0.2, 0.05, Color.YELLOW, "G"));

            // Move page 0 ("Alpha") down to index 2 -> Beta, Gamma, Alpha, Delta
            model.movePage(0, 2);
            assertEquals("Beta", pageText(model, 0));
            assertEquals("Gamma", pageText(model, 1));
            assertEquals("Alpha", pageText(model, 2));
            assertEquals("Delta", pageText(model, 3));
            assertEquals(2, model.getAnnotations().get(0).getPageIndex());
            assertEquals(1, model.getAnnotations().get(1).getPageIndex());

            // Rearrange [3, 1, 0, 2] -> Delta, Gamma, Beta, Alpha
            model.rearrangePages(List.of(3, 1, 0, 2));
            assertEquals("Delta", pageText(model, 0));
            assertEquals("Gamma", pageText(model, 1));
            assertEquals("Beta", pageText(model, 2));
            assertEquals("Alpha", pageText(model, 3));
            assertEquals(3, model.getAnnotations().get(0).getPageIndex());
            assertEquals(1, model.getAnnotations().get(1).getPageIndex());
        }
    }

    @Test
    public void testAddBlankPageAndInsertFromPdf() throws IOException {
        File mainPdf = createSamplePdf("main.pdf", "Main1", "Main2");
        File extraPdf = createSamplePdf("extra.pdf", "ExtraA", "ExtraB");

        try (PdfDocumentModel model = new PdfDocumentModel(mainPdf)) {
            model.addBlankPage(1, PDRectangle.LETTER);
            assertEquals(3, model.getPageCount());
            assertEquals("Main1", pageText(model, 0));
            assertEquals("", pageText(model, 1));
            assertEquals("Main2", pageText(model, 2));
            assertEquals(PDRectangle.LETTER.getWidth(), model.getPage(1).getMediaBox().getWidth(), 0.5);

            int inserted = model.insertPagesFromPdf(extraPdf, 2);
            assertEquals(2, inserted);
            assertEquals(5, model.getPageCount());
            assertEquals("Main1", pageText(model, 0));
            assertEquals("", pageText(model, 1));
            assertEquals("ExtraA", pageText(model, 2));
            assertEquals("ExtraB", pageText(model, 3));
            assertEquals("Main2", pageText(model, 4));
        }
    }

    @Test
    public void testRemoveOnlyRemainingPageThrows() throws IOException {
        File singlePdf = createSamplePdf("single.pdf", "OnlyPage");
        try (PdfDocumentModel model = new PdfDocumentModel(singlePdf)) {
            assertThrows(IllegalStateException.class, () -> model.removePage(0));
        }
    }

    @Test
    public void testCopyPastePageWithEmbeddedImageRendersCleanly() throws IOException {
        File file = tempDir.resolve("with_image.pdf").toFile();
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            BufferedImage img = new BufferedImage(40, 40, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < 40; y++) {
                for (int x = 0; x < 40; x++) {
                    img.setRGB(x, y, 0xFF0000);
                }
            }
            PDImageXObject pdImg = LosslessFactory.createFromImage(doc, img);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(pdImg, 100, 500, 100, 100);
            }
            doc.save(file);
        }

        try (PdfDocumentModel model = new PdfDocumentModel(file)) {
            byte[] copied = model.exportPageToBytes(0);
            int inserted = model.pastePageFromBytes(copied, 1);
            assertEquals(1, inserted);
            assertEquals(2, model.getPageCount());

            PDFRenderer renderer = new PDFRenderer(model.getPdDocument());
            BufferedImage rendered = renderer.renderImageWithDPI(1, 72);
            assertNotNull(rendered);
            assertTrue(rendered.getWidth() > 0 && rendered.getHeight() > 0);
        }
    }
}
