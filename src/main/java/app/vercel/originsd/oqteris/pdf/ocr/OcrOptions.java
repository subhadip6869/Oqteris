package app.vercel.originsd.oqteris.pdf.ocr;

/**
 * Configuration options for running OCR on a PDF document.
 */
public record OcrOptions(
        String language,
        float dpi,
        int startPage,
        int endPage,
        boolean skipPagesWithText
) {
    public OcrOptions {
        if (language == null || language.isBlank()) {
            language = "eng";
        }
        if (dpi <= 0) {
            dpi = 300f;
        }
    }
}
