package app.vercel.originsd.oqteris.pdf.ocr;

/**
 * Represents a single word recognized by OCR along with its pixel bounding box
 * in the rendered page image.
 */
public record OcrWord(
        String text,
        double x,
        double y,
        double width,
        double height,
        float confidence
) {
}
