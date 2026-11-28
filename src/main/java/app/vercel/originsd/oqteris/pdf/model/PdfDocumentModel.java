package app.vercel.originsd.oqteris.pdf.model;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageTree;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline;
import org.apache.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem;
import app.vercel.originsd.oqteris.core.model.AbstractDocumentModel;
import app.vercel.originsd.oqteris.core.model.DocumentType;
import app.vercel.originsd.oqteris.crypto.signature.PdfSignatureInfo;
import app.vercel.originsd.oqteris.crypto.signature.PdfSignatureVerifier;
import app.vercel.originsd.oqteris.pdf.render.BoundedResourceCache;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In-memory document model representing an open PDF document.
 */
public class PdfDocumentModel extends AbstractDocumentModel implements Closeable {
    private final PDDocument pdDocument;
    private final List<PdfSignatureInfo> signatures = new ArrayList<>();
    private final List<PdfAnnotation> annotations = new ArrayList<>();
    private PdfBookmarkNode rootBookmark;
    private final String openPassword;

    public PdfDocumentModel(File file) throws IOException {
        this(file, null);
    }

    public PdfDocumentModel(File file, String password) throws IOException {
        super(DocumentType.PDF, file.getName());
        setFile(file);
        this.openPassword = password;
        this.pdDocument = (password != null)
                ? Loader.loadPDF(file, password, IOUtils.createTempFileOnlyStreamCache())
                : Loader.loadPDF(file, IOUtils.createTempFileOnlyStreamCache());
        this.pdDocument.setResourceCache(new BoundedResourceCache());
        extractMetadata();
        extractBookmarks();
        extractSignatures();
    }

    public String getOpenPassword() {
        return openPassword;
    }

    public boolean isEncrypted() {
        return pdDocument != null && pdDocument.isEncrypted();
    }

    public PDDocument getPdDocument() {
        return pdDocument;
    }

    public int getPageCount() {
        return pdDocument.getNumberOfPages();
    }

    public PDPage getPage(int index) {
        if (index >= 0 && index < pdDocument.getNumberOfPages()) {
            return pdDocument.getPage(index);
        }
        return null;
    }

    public List<PdfSignatureInfo> getSignatures() {
        return Collections.unmodifiableList(signatures);
    }

    public void reVerifySignatures() {
        signatures.clear();
        extractSignatures();
        notifyChanged();
    }

    public List<PdfAnnotation> getAnnotations() {
        return annotations;
    }

    public void addAnnotation(PdfAnnotation annot) {
        if (annot != null) {
            annotations.add(annot);
            setModified(true);
            notifyChanged();
        }
    }

    public PdfBookmarkNode getRootBookmark() {
        return rootBookmark;
    }

    /**
     * Appends all pages from {@code srcDoc} into {@code pdDocument} using {@link PDFMergerUtility}
     * (which deep-clones all streams so {@code srcDoc} can be safely closed), then repositions
     * them to {@code insertIndex}.
     */
    private int mergePagesAt(PDDocument srcDoc, int insertIndex) throws IOException {
        int srcCount = srcDoc.getNumberOfPages();
        if (srcCount == 0) {
            return 0;
        }
        int prevCount = getPageCount();
        int clampedIndex = Math.max(0, Math.min(prevCount, insertIndex));
        new PDFMergerUtility().appendDocument(pdDocument, srcDoc);
        if (clampedIndex < prevCount) {
            PDPageTree pages = pdDocument.getPages();
            for (int i = 0; i < srcCount; i++) {
                int fromIdx = prevCount + i;
                PDPage page = pages.get(fromIdx);
                pages.remove(fromIdx);
                insertPageAt(pages, page, clampedIndex + i);
            }
        }
        return srcCount;
    }

    /**
     * Serializes a single page into a standalone 1-page PDF byte array for clipboard copy/cut.
     */
    public byte[] exportPageToBytes(int pageIndex) throws IOException {
        if (pageIndex < 0 || pageIndex >= getPageCount()) {
            throw new IndexOutOfBoundsException("Invalid page index: " + pageIndex);
        }
        try (PDDocument tempDoc = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            tempDoc.importPage(pdDocument.getPage(pageIndex));
            tempDoc.save(out);
            return out.toByteArray();
        }
    }

    /**
     * Inserts a page from a 1-page (or multi-page) PDF byte array at {@code insertIndex}.
     *
     * @return the number of pages inserted
     */
    public int pastePageFromBytes(byte[] pdfBytes, int insertIndex) throws IOException {
        if (pdfBytes == null || pdfBytes.length == 0) {
            return 0;
        }
        int clampedIndex = Math.max(0, Math.min(getPageCount(), insertIndex));
        int inserted;
        try (PDDocument srcDoc = Loader.loadPDF(pdfBytes)) {
            inserted = mergePagesAt(srcDoc, clampedIndex);
        }
        if (inserted > 0) {
            shiftAnnotationsOnInsert(clampedIndex, inserted);
            setModified(true);
            notifyChanged();
        }
        return inserted;
    }

    /**
     * Removes the page at {@code pageIndex}. Requires at least 2 pages in the document.
     */
    public void removePage(int pageIndex) {
        if (getPageCount() <= 1) {
            throw new IllegalStateException("Cannot delete the only remaining page in the document.");
        }
        if (pageIndex < 0 || pageIndex >= getPageCount()) {
            throw new IndexOutOfBoundsException("Invalid page index: " + pageIndex);
        }
        pdDocument.removePage(pageIndex);
        annotations.removeIf(a -> a.getPageIndex() == pageIndex);
        for (PdfAnnotation a : annotations) {
            if (a.getPageIndex() > pageIndex) {
                a.setPageIndex(a.getPageIndex() - 1);
            }
        }
        setModified(true);
        notifyChanged();
    }

    /**
     * Moves a page from {@code fromIndex} to {@code toIndex}.
     */
    public void movePage(int fromIndex, int toIndex) {
        int count = getPageCount();
        if (fromIndex < 0 || fromIndex >= count || toIndex < 0 || toIndex >= count) {
            throw new IndexOutOfBoundsException("Invalid page indices: " + fromIndex + " -> " + toIndex);
        }
        if (fromIndex == toIndex) {
            return;
        }
        PDPageTree pages = pdDocument.getPages();
        PDPage page = pages.get(fromIndex);
        pages.remove(fromIndex);
        insertPageAt(pages, page, toIndex);

        for (PdfAnnotation a : annotations) {
            int p = a.getPageIndex();
            if (p == fromIndex) {
                a.setPageIndex(toIndex);
            } else if (fromIndex < toIndex && p > fromIndex && p <= toIndex) {
                a.setPageIndex(p - 1);
            } else if (fromIndex > toIndex && p >= toIndex && p < fromIndex) {
                a.setPageIndex(p + 1);
            }
        }
        setModified(true);
        notifyChanged();
    }

    /**
     * Reorders all pages according to {@code newOrder}, which must be a permutation of {@code 0..getPageCount()-1}.
     */
    public void rearrangePages(List<Integer> newOrder) {
        int count = getPageCount();
        if (newOrder == null || newOrder.size() != count) {
            throw new IllegalArgumentException("New page order must contain exactly " + count + " entries.");
        }
        Set<Integer> seen = new HashSet<>();
        for (Integer idx : newOrder) {
            if (idx == null || idx < 0 || idx >= count || !seen.add(idx)) {
                throw new IllegalArgumentException("Invalid page index in newOrder: " + idx);
            }
        }

        PDPageTree pages = pdDocument.getPages();
        List<PDPage> ordered = new ArrayList<>(count);
        Map<Integer, Integer> oldToNew = new HashMap<>(count);
        for (int newIdx = 0; newIdx < count; newIdx++) {
            int oldIdx = newOrder.get(newIdx);
            ordered.add(pages.get(oldIdx));
            oldToNew.put(oldIdx, newIdx);
        }
        while (pages.getCount() > 0) {
            pages.remove(0);
        }
        for (PDPage p : ordered) {
            pages.add(p);
        }
        for (PdfAnnotation a : annotations) {
            Integer mapped = oldToNew.get(a.getPageIndex());
            if (mapped != null) {
                a.setPageIndex(mapped);
            }
        }
        setModified(true);
        notifyChanged();
    }

    /**
     * Inserts a blank page of {@code size} (defaulting to A4 if null) at {@code insertIndex}.
     */
    public void addBlankPage(int insertIndex, PDRectangle size) {
        int clampedIndex = Math.max(0, Math.min(getPageCount(), insertIndex));
        PDRectangle mediaBox = size != null ? size : PDRectangle.A4;
        PDPage blank = new PDPage(new PDRectangle(mediaBox.getWidth(), mediaBox.getHeight()));
        insertPageAt(pdDocument.getPages(), blank, clampedIndex);
        shiftAnnotationsOnInsert(clampedIndex, 1);
        setModified(true);
        notifyChanged();
    }

    /**
     * Imports all pages from an external PDF file and inserts them at {@code insertIndex}.
     *
     * @return the number of pages inserted
     */
    public int insertPagesFromPdf(File pdfFile, int insertIndex) throws IOException {
        if (pdfFile == null || !pdfFile.exists()) {
            throw new IOException("PDF file does not exist.");
        }
        int clampedIndex = Math.max(0, Math.min(getPageCount(), insertIndex));
        int inserted;
        try (PDDocument srcDoc = Loader.loadPDF(pdfFile, IOUtils.createTempFileOnlyStreamCache())) {
            inserted = mergePagesAt(srcDoc, clampedIndex);
        }
        if (inserted > 0) {
            shiftAnnotationsOnInsert(clampedIndex, inserted);
            setModified(true);
            notifyChanged();
        }
        return inserted;
    }

    private static void insertPageAt(PDPageTree pages, PDPage page, int index) {
        int count = pages.getCount();
        if (count == 0 || index >= count) {
            pages.add(page);
        } else if (index <= 0) {
            pages.insertBefore(page, pages.get(0));
        } else {
            pages.insertBefore(page, pages.get(index));
        }
    }

    private void shiftAnnotationsOnInsert(int insertIndex, int delta) {
        for (PdfAnnotation a : annotations) {
            if (a.getPageIndex() >= insertIndex) {
                a.setPageIndex(a.getPageIndex() + delta);
            }
        }
    }

    private void extractMetadata() {
        PDDocumentInformation info = pdDocument.getDocumentInformation();
        if (info != null) {
            if (info.getTitle() != null && !info.getTitle().isBlank()) {
                getMetadata().setTitle(info.getTitle());
            }
            if (info.getAuthor() != null) {
                getMetadata().setAuthor(info.getAuthor());
            }
            if (info.getSubject() != null) {
                getMetadata().setSubject(info.getSubject());
            }
            if (info.getKeywords() != null) {
                getMetadata().setKeywords(info.getKeywords());
            }
        }
    }

    private void extractBookmarks() {
        try {
            PDDocumentOutline outline = pdDocument.getDocumentCatalog().getDocumentOutline();
            if (outline != null) {
                rootBookmark = new PdfBookmarkNode("Root", 0);
                extractOutlineItems(outline.children(), rootBookmark);
            }
        } catch (Exception ignored) {
        }
    }

    private void extractOutlineItems(Iterable<PDOutlineItem> items, PdfBookmarkNode parentNode) {
        for (PDOutlineItem item : items) {
            try {
                int pageIndex = 0;
                PDPage page = item.findDestinationPage(pdDocument);
                if (page != null) {
                    pageIndex = pdDocument.getPages().indexOf(page);
                }
                PdfBookmarkNode node = new PdfBookmarkNode(item.getTitle(), Math.max(0, pageIndex));
                parentNode.addChild(node);
                if (item.hasChildren()) {
                    extractOutlineItems(item.children(), node);
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void extractSignatures() {
        File file = getFile();
        if (file != null && file.exists()) {
            signatures.addAll(PdfSignatureVerifier.verifySignatures(file, pdDocument));
        }
    }

    @Override
    public void close() throws IOException {
        if (pdDocument != null) {
            org.apache.pdfbox.pdmodel.ResourceCache rc = pdDocument.getResourceCache();
            if (rc instanceof BoundedResourceCache brc) {
                brc.clear();
            }
            pdDocument.close();
        }
    }
}
