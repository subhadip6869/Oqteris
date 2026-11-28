package app.vercel.originsd.oqteris.pdf.ocr;

import app.vercel.originsd.oqteris.config.AppConfig;
import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.ITesseract;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.Word;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

/**
 * Bundled Tess4J OCR engine wrapper.
 * Automatically extracts the bundled {@code eng.traineddata} into the application
 * {@code tessdata} directory on first use.
 */
public class Tess4jOcrEngine {

    private static final String BUNDLED_ENG_RESOURCE = "/tessdata/eng.traineddata";

    /**
     * Resolves and initializes the {@code tessdata} directory, extracting the bundled
     * English traineddata file if it is not already present.
     */
    public static Path ensureTessDataDirectory() throws IOException {
        Path tessDataDir = AppConfig.getAppDataDirectory().resolve("tessdata");
        Files.createDirectories(tessDataDir);

        Path engFile = tessDataDir.resolve("eng.traineddata");
        if (!Files.exists(engFile) || Files.size(engFile) == 0) {
            try (InputStream in = Tess4jOcrEngine.class.getResourceAsStream(BUNDLED_ENG_RESOURCE)) {
                if (in == null) {
                    throw new IOException("Bundled OCR language data not found at " + BUNDLED_ENG_RESOURCE);
                }
                Files.copy(in, engFile, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        return tessDataDir;
    }

    /**
     * Returns the list of available language codes (e.g., {@code "eng"}) found in {@code tessdata}.
     */
    public static List<String> getAvailableLanguages() {
        try {
            Path dir = ensureTessDataDirectory();
            List<String> langs = new ArrayList<>();
            try (Stream<Path> files = Files.list(dir)) {
                files.filter(p -> p.getFileName().toString().endsWith(".traineddata"))
                        .forEach(p -> {
                            String name = p.getFileName().toString();
                            langs.add(name.substring(0, name.length() - ".traineddata".length()));
                        });
            }
            Collections.sort(langs);
            return langs.isEmpty() ? List.of("eng") : langs;
        } catch (Exception e) {
            return List.of("eng");
        }
    }

    /**
     * Runs word-level OCR on the given rasterized page image.
     */
    public List<OcrWord> recognize(BufferedImage image, String language) throws IOException {
        if (image == null) {
            return Collections.emptyList();
        }
        configureNativeLibraryPath();
        Path tessDataDir = ensureTessDataDirectory();
        ITesseract tesseract = new Tesseract();
        tesseract.setDatapath(tessDataDir.toAbsolutePath().toString());
        tesseract.setLanguage(language != null && !language.isBlank() ? language : "eng");
        tesseract.setOcrEngineMode(ITessAPI.TessOcrEngineMode.OEM_LSTM_ONLY);
        tesseract.setPageSegMode(ITessAPI.TessPageSegMode.PSM_AUTO);

        List<Word> rawWords;
        try {
            rawWords = tesseract.getWords(image, ITessAPI.TessPageIteratorLevel.RIL_WORD);
        } catch (UnsatisfiedLinkError e) {
            throw new IOException(
                    "Tesseract native library could not be loaded on this OS. " +
                    "On Linux install 'libtesseract-dev' (e.g. sudo apt install tesseract-ocr libtesseract-dev); " +
                    "on macOS run 'brew install tesseract'.", e);
        }
        if (rawWords == null || rawWords.isEmpty()) {
            return Collections.emptyList();
        }

        List<OcrWord> result = new ArrayList<>(rawWords.size());
        for (Word w : rawWords) {
            String text = w.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            Rectangle box = w.getBoundingBox();
            if (box == null || box.width <= 0 || box.height <= 0) {
                continue;
            }
            result.add(new OcrWord(text.trim(), box.x, box.y, box.width, box.height, w.getConfidence()));
        }
        return result;
    }

    private static void configureNativeLibraryPath() {
        String existing = System.getProperty("jna.library.path", "");
        List<String> candidates = List.of(
                "/opt/homebrew/lib",
                "/usr/local/lib",
                "/usr/lib/x86_64-linux-gnu",
                "/usr/lib/aarch64-linux-gnu"
        );
        StringBuilder sb = new StringBuilder(existing);
        for (String dir : candidates) {
            if (Files.isDirectory(Path.of(dir)) && !existing.contains(dir)) {
                if (!sb.isEmpty()) {
                    sb.append(java.io.File.pathSeparator);
                }
                sb.append(dir);
            }
        }
        if (!sb.isEmpty()) {
            System.setProperty("jna.library.path", sb.toString());
        }
    }
}
