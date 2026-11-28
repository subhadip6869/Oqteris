package app.vercel.originsd.oqteris.pdf.ui;

import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.Dragboard;
import javafx.scene.input.KeyCode;
import javafx.scene.input.ScrollEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.input.ZoomEvent;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.PDFTextStripperByArea;
import org.controlsfx.control.textfield.TextFields;
import com.pixelduke.control.Ribbon;
import org.kordamp.ikonli.materialdesign2.*;
import app.vercel.originsd.oqteris.config.*;
import app.vercel.originsd.oqteris.core.model.DocumentModel;
import app.vercel.originsd.oqteris.crypto.signature.PdfSignatureInfo;
import app.vercel.originsd.oqteris.crypto.signature.PdfSignatureVerifier;
import app.vercel.originsd.oqteris.pdf.model.PdfAnnotation;
import app.vercel.originsd.oqteris.pdf.model.PdfBookmarkNode;
import app.vercel.originsd.oqteris.pdf.model.PdfDocumentModel;
import app.vercel.originsd.oqteris.pdf.model.PdfPageContent;
import app.vercel.originsd.oqteris.pdf.ocr.OcrOptions;
import app.vercel.originsd.oqteris.pdf.ocr.PdfOcrService;
import app.vercel.originsd.oqteris.pdf.ocr.Tess4jOcrEngine;
import app.vercel.originsd.oqteris.pdf.render.PdfPageRenderer;
import app.vercel.originsd.oqteris.pdf.render.PdfPageView;
import app.vercel.originsd.oqteris.pdf.render.SignatureValidityAppearance;
import app.vercel.originsd.oqteris.pdf.ui.ribbon.PdfRibbonBuilder;
import app.vercel.originsd.oqteris.ui.AsyncExecutor;
import app.vercel.originsd.oqteris.ui.DocumentView;
import app.vercel.originsd.oqteris.ui.icon.AppIcons;
import app.vercel.originsd.oqteris.ui.ribbon.MainWindowHost;
import app.vercel.originsd.oqteris.update.UpdateCheckerService;

import app.vercel.originsd.oqteris.pdf.print.PrintPreviewDialog;

import java.awt.geom.Rectangle2D;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Main UI view for viewing, annotating, and inspecting PDF documents and digital signatures.
 * Hosts the redesigned professional desktop ribbon.
 */
public class PdfDocumentView extends BorderPane implements DocumentView {
    private final PdfDocumentModel model;
    private final PdfPageRenderer renderer;

    // Center scrollable pages
    private final ScrollPane scrollPane = new ScrollPane();
    private final VBox pagesContainer = new VBox(20);
    private final List<PdfPageView> pageViews = new ArrayList<>();

    // Left sidebar
    private final TabPane sideTabPane = new TabPane();
    private final VBox thumbnailsBox = new VBox(10);
    private final TreeView<PdfBookmarkNode> bookmarksTree = new TreeView<>();
    private final PdfSignaturePanel signaturePanel;

    // Status bar & Ribbon
    private final Label statusPageLabel = new Label("Page 1 of 1");
    private final Ribbon ribbon = new Ribbon();
    private PdfRibbonBuilder ribbonBuilder;
    private MainWindowHost windowHost;

    // Search bar
    private final HBox searchBar = new HBox(8);
    private final TextField searchField = TextFields.createClearableTextField();
    private final Label searchResultLabel = new Label("");
    private int currentMatchIndex = 0;
    private int searchGeneration = 0;
    private String lastSearchQuery = null;
    private final List<PdfPageContent.SearchMatch> searchResults = new ArrayList<>();

    private ViewMode currentViewMode = ViewMode.FIT_WIDTH;
    private CursorMode currentCursorMode = CursorMode.SELECT;
    private PageLayoutMode currentPageLayout = PageLayoutMode.CONTINUOUS;

    private double currentZoom = 1.0;
    private int userRotation = 0;
    private int currentPage = 0;
    private boolean singlePageView = false;
    private boolean handToolActive = false;
    private double lastDragX, lastDragY;

    // Shared in-memory page clipboard for copy/cut/paste page operations
    private static byte[] pageClipboardBytes = null;
    private static final javafx.beans.property.BooleanProperty hasPageClipboard =
            new javafx.beans.property.SimpleBooleanProperty(false);

    // Background thumbnail & progressive rendering state
    private ScrollPane thumbScroll;
    private final List<ImageView> thumbnailImageViews = new ArrayList<>();
    private final Set<Integer> inFlightThumbnails = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile boolean closed = false;
    private final Set<Integer> inFlightPages = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile int currentRenderFirst = 0;
    private volatile int currentRenderLast = 0;
    private volatile int currentKeepFirst = 0;
    private volatile int currentKeepLast = 0;

    // Signatures whose appearance layers were redrawn with the real validity state, and the
    // verification results they were computed from (to detect re-verification).
    private Set<PdfSignatureInfo> layeredSignatures = Collections.emptySet();
    private List<PdfSignatureInfo> verifiedSnapshot = new ArrayList<>();

    public PdfDocumentView(File file) throws IOException {
        this(file, null);
    }

    public PdfDocumentView(File file, String password) throws IOException {
        this(new PdfDocumentModel(file, password));
    }

    public PdfDocumentView(PdfDocumentModel model) {
        this.model = model;
        this.renderer = new PdfPageRenderer(model.getPdDocument());
        this.signaturePanel = new PdfSignaturePanel(model);

        // Re-verification (e.g. after "Trust Signer...") creates new PdfSignatureInfo objects:
        // redraw the signature appearance layers and re-render the pages.
        model.addDocumentListener(doc -> Platform.runLater(() -> {
            if (signaturesChanged()) {
                applyValidityAppearance();
                renderer.clearCache();
                refreshPageViews();
            }
            updateSignatureBadge();
        }));

        applyValidityAppearance();   // before the first render, so the first paint is already correct
        buildUI();
        loadPages();
    }

    private boolean signaturesChanged() {
        List<PdfSignatureInfo> cur = model.getSignatures();
        if (cur.size() != verifiedSnapshot.size()) return true;
        for (int i = 0; i < cur.size(); i++) {
            if (cur.get(i) != verifiedSnapshot.get(i)) return true;
        }
        return false;
    }

    /**
     * Rewrites the validity layers (n1 / n3 / n4) of layered signature appearances in the in-memory
     * document at display time. The file on disk is not modified.
     */
    private void applyValidityAppearance() {
        verifiedSnapshot = new ArrayList<>(model.getSignatures());
        layeredSignatures = SignatureValidityAppearance.apply(model.getPdDocument(), verifiedSnapshot);
    }

    private void buildUI() {
        // Center scroll pane
        pagesContainer.setAlignment(Pos.TOP_CENTER);
        pagesContainer.setPadding(new Insets(24));
        pagesContainer.getStyleClass().add("editor-canvas-container");
        pagesContainer.setPrefWidth(USE_COMPUTED_SIZE);

        scrollPane.setContent(pagesContainer);
        scrollPane.setFitToWidth(true);
        scrollPane.getStyleClass().add("editor-canvas-container");

        // Lazy viewport rendering to keep large documents responsive
        scrollPane.vvalueProperty().addListener((obs, oldV, newV) -> updateVisiblePages());
        scrollPane.viewportBoundsProperty().addListener((obs, oldB, newB) -> {
            updateVisiblePages();
            if (currentViewMode == ViewMode.FIT_WIDTH && oldB != null && newB != null && Math.abs(oldB.getWidth() - newB.getWidth()) > 4) {
                fitToWidth();
            } else if (currentViewMode == ViewMode.FIT_PAGE && oldB != null && newB != null && Math.abs(oldB.getHeight() - newB.getHeight()) > 4) {
                fitToPage();
            }
        });

        UserSettings settings = UserSettingsService.getInstance().getSettings();
        setupHandToolInteractions();
        setupMouseWheelZoom();
        setCursorMode(settings.getCursorMode());
        setCenter(scrollPane);

        // Sidebar
        setupSidebar();
        setLeft(sideTabPane);

        // Search Bar (Initially hidden, placed in top via topArea VBox)
        setupSearchBar();
        VBox topArea = new VBox();
        topArea.getChildren().add(searchBar);
        searchBar.setVisible(false);
        searchBar.setManaged(false);
        setTop(topArea);

        // Redesigned Professional Ribbon
        ribbonBuilder = new PdfRibbonBuilder(this, model, ribbon);
        ribbonBuilder.buildRibbon();
    }

    private void setupMouseWheelZoom() {
        scrollPane.addEventFilter(ScrollEvent.SCROLL, event -> {
            if (event.isControlDown() || event.isShortcutDown()) {
                double deltaY = event.getDeltaY();
                if (Math.abs(deltaY) > 0) {
                    double scaleFactor = Math.pow(1.0025, deltaY);
                    this.currentViewMode = ViewMode.ACTUAL_SIZE;
                    setZoom(currentZoom * scaleFactor);
                }
                event.consume();
            }
        });

        scrollPane.addEventFilter(ZoomEvent.ZOOM, event -> {
            double factor = event.getZoomFactor();
            if (factor > 0 && Math.abs(factor - 1.0) > 1e-4) {
                this.currentViewMode = ViewMode.ACTUAL_SIZE;
                setZoom(currentZoom * factor);
            }
            event.consume();
        });
    }

    private void setupHandToolInteractions() {
        scrollPane.setOnMousePressed(e -> {
            if (handToolActive) {
                lastDragX = e.getSceneX();
                lastDragY = e.getSceneY();
                scrollPane.setCursor(javafx.scene.Cursor.CLOSED_HAND);
                pagesContainer.setCursor(javafx.scene.Cursor.CLOSED_HAND);
            }
        });

        scrollPane.setOnMouseDragged(e -> {
            if (handToolActive) {
                double deltaY = e.getSceneY() - lastDragY;
                double contentHeight = pagesContainer.getBoundsInLocal().getHeight();
                if (contentHeight > 0) {
                    scrollPane.setVvalue(scrollPane.getVvalue() - (deltaY / contentHeight));
                }
                lastDragX = e.getSceneX();
                lastDragY = e.getSceneY();
            }
        });

        scrollPane.setOnMouseReleased(e -> {
            if (handToolActive) {
                scrollPane.setCursor(javafx.scene.Cursor.OPEN_HAND);
                pagesContainer.setCursor(javafx.scene.Cursor.OPEN_HAND);
            } else {
                scrollPane.setCursor(javafx.scene.Cursor.DEFAULT);
                pagesContainer.setCursor(javafx.scene.Cursor.DEFAULT);
            }
        });
    }

    public void setHandToolActive(boolean active) {
        setCursorMode(active ? CursorMode.HAND : CursorMode.SELECT);
    }

    public void setCursorMode(CursorMode mode) {
        this.currentCursorMode = (mode != null) ? mode : CursorMode.SELECT;
        this.handToolActive = (this.currentCursorMode == CursorMode.HAND);
        for (PdfPageView pv : pageViews) {
            pv.setHandToolActive(this.handToolActive);
        }
        if (this.handToolActive) {
            scrollPane.setCursor(javafx.scene.Cursor.OPEN_HAND);
            pagesContainer.setCursor(javafx.scene.Cursor.OPEN_HAND);
        } else {
            scrollPane.setCursor(javafx.scene.Cursor.DEFAULT);
            pagesContainer.setCursor(javafx.scene.Cursor.TEXT);
        }
        UserSettingsService.getInstance().update(s -> s.setCursorMode(this.currentCursorMode));
    }

    public CursorMode getCursorMode() {
        return currentCursorMode;
    }

    public boolean isHandToolActive() {
        return handToolActive;
    }

    private void setupPageViewSelection(PdfPageView pv) {
        pv.setDocumentSupplier(() -> model.getPdDocument());
        pv.setHandToolActive(handToolActive);
        pv.setOnSelectionStarted(idx -> {
            for (PdfPageView other : pageViews) {
                if (other.getPageIndex() != idx) {
                    other.clearSelection();
                }
            }
        });
        pv.setOnSignatureClicked(sig -> {
            showSignatureProperties(sig);
        });
    }

    public String extractTextFromPageRect(int pageIndex, double[] normRect) {
        if (normRect == null || pageIndex < 0 || pageIndex >= model.getPageCount()) return "";
        try {
            PDPage page = model.getPdDocument().getPage(pageIndex);
            PDRectangle mediaBox = page.getMediaBox();
            if (mediaBox == null) mediaBox = PDRectangle.A4;
            double pageW = mediaBox.getWidth();
            double pageH = mediaBox.getHeight();

            double x = Math.max(0, normRect[0] * pageW);
            double y = Math.max(0, normRect[1] * pageH);
            double w = Math.min(pageW - x, normRect[2] * pageW);
            double h = Math.min(pageH - y, normRect[3] * pageH);

            if (w <= 1 || h <= 1) return "";

            PDFTextStripperByArea stripper = new PDFTextStripperByArea();
            stripper.setSortByPosition(true);
            stripper.addRegion("sel", new Rectangle2D.Double(x, y, w, h));
            stripper.extractRegions(page);
            String text = stripper.getTextForRegion("sel");
            return text != null ? text.trim() : "";
        } catch (Exception ex) {
            return "";
        }
    }

    public MainWindowHost getWindowHost() {
        if (windowHost != null) return windowHost;
        return new MainWindowHost() {
            @Override public void showOpenDialog() {}
            @Override public void saveActiveDocument(boolean saveAs) {}
            @Override public void printActiveDocument() { print(); }
            @Override public void closeActiveDocument() { close(); }
            @Override public void showSettings() {}
            @Override public void showAbout() {}
            @Override public void showCertificateManager() {
                Stage stg = (getScene() != null && getScene().getWindow() instanceof Stage s) ? s : null;
                new app.vercel.originsd.oqteris.crypto.trust.CertificateManagerDialog(stg).showAndWait();
            }
            @Override public void setDefaultViewer() {}
            @Override public void toggleFullScreen() {
                if (getScene() != null && getScene().getWindow() instanceof Stage s) {
                    s.setFullScreen(!s.isFullScreen());
                }
            }
        };
    }

    public void setWindowHost(MainWindowHost windowHost) {
        this.windowHost = windowHost;
    }

    public int getCurrentPage() {
        return currentPage;
    }

    private void setupSidebar() {
        sideTabPane.getStyleClass().addAll("sidebar-panel", "sidebar-tab-pane");
        sideTabPane.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        sideTabPane.setPrefWidth(280);

        UserSettings settings = UserSettingsService.getInstance().getSettings();
        boolean open = settings.isSidebarOpen();
        sideTabPane.setVisible(open);
        sideTabPane.setManaged(open);

        // 1. Thumbnails Tab
        thumbScroll = new ScrollPane(thumbnailsBox);
        thumbScroll.getStyleClass().addAll("sidebar-scroll-pane", "thumbnails-scroll-pane");
        thumbScroll.setFitToWidth(true);
        thumbScroll.vvalueProperty().addListener((obs, oldV, newV) -> updateVisibleThumbnails());
        thumbScroll.viewportBoundsProperty().addListener((obs, oldB, newB) -> updateVisibleThumbnails());
        thumbnailsBox.getStyleClass().add("thumbnails-box");
        thumbnailsBox.setPadding(new Insets(10));
        thumbnailsBox.setAlignment(Pos.TOP_CENTER);
        Tab thumbTab = new Tab("Thumbnails", thumbScroll);

        sideTabPane.getSelectionModel().selectedIndexProperty().addListener((obs, oldV, newV) -> {
            if (newV != null && newV.intValue() >= 0) {
                if (newV.intValue() == 0) {
                    updateVisibleThumbnails();
                }
                SidebarTab tab = SidebarTab.fromIndex(newV.intValue());
                UserSettingsService.getInstance().update(s -> {
                    s.setSidebarActiveTab(tab.getIndex());
                    s.setSidebarTab(tab);
                });
            }
        });

        // 2. Bookmarks Tab
        bookmarksTree.getStyleClass().add("sidebar-tree-view");
        Tab bookmarksTab = new Tab("Bookmarks", bookmarksTree);
        bookmarksTree.setShowRoot(false);
        if (model.getRootBookmark() != null) {
            TreeItem<PdfBookmarkNode> rootItem = buildTreeItem(model.getRootBookmark());
            bookmarksTree.setRoot(rootItem);
        }
        bookmarksTree.getSelectionModel().selectedItemProperty().addListener((obs, oldVal, newVal) -> {
            if (newVal != null && newVal.getValue() != null) {
                jumpToPage(newVal.getValue().getPageIndex());
            }
        });

        // 3. Digital Signatures Tab
        Tab sigTab = new Tab("Signatures (" + model.getSignatures().size() + ")", signaturePanel);

        sideTabPane.getTabs().addAll(thumbTab, bookmarksTab, sigTab);

        // Auto-select signatures tab if document is signed, else select user's saved active tab
        if (!model.getSignatures().isEmpty()) {
            sideTabPane.getSelectionModel().select(sigTab);
        } else {
            SidebarTab savedTab = settings.getSidebarTab();
            if (savedTab.getIndex() >= 0 && savedTab.getIndex() < sideTabPane.getTabs().size()) {
                sideTabPane.getSelectionModel().select(savedTab.getIndex());
            }
        }
    }

    private TreeItem<PdfBookmarkNode> buildTreeItem(PdfBookmarkNode node) {
        TreeItem<PdfBookmarkNode> item = new TreeItem<>(node);
        item.setExpanded(true);
        for (PdfBookmarkNode child : node.getChildren()) {
            item.getChildren().add(buildTreeItem(child));
        }
        return item;
    }

    private void setupSearchBar() {
        searchBar.setAlignment(Pos.CENTER_LEFT);
        searchBar.setPadding(new Insets(5, 12, 5, 12));
        searchBar.getStyleClass().add("editor-search-bar");
        searchBar.setVisible(false);
        searchBar.setManaged(false);

        searchField.setPromptText("Find text in PDF document...");
        searchField.setPrefWidth(220);
        searchField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) {
                String q = searchField.getText();
                if (q != null && q.equals(lastSearchQuery) && !searchResults.isEmpty()) {
                    navigateSearch(1);
                } else {
                    performSearch(q, true);
                }
            } else if (e.getCode() == KeyCode.ESCAPE) {
                toggleSearch(false);
            }
        });

        Button prevBtn = AppIcons.iconButton(MaterialDesignC.CHEVRON_LEFT, "Previous Match", e -> navigateSearch(-1));
        Button nextBtn = AppIcons.iconButton(MaterialDesignC.CHEVRON_RIGHT, "Next Match", e -> navigateSearch(1));
        Button closeBtn = AppIcons.iconButton(MaterialDesignC.CLOSE, "Close Search", e -> toggleSearch(false));
        closeBtn.setStyle("-fx-background-color: transparent;");

        searchResultLabel.setStyle("-fx-font-size: 11px; -fx-text-fill: #64748b; -fx-font-weight: 500;");

        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);

        searchBar.getChildren().addAll(new Label("Find:"), searchField, prevBtn, nextBtn, searchResultLabel, spacer, closeBtn);
    }

    public void updateSignatureBadge() {
        if (ribbonBuilder != null) {
            ribbonBuilder.updateSignatureBadges();
            ribbonBuilder.updateContextualTabs();
        }
    }

    /**
     * Hands the current verified signatures to a page view so it can draw the tick / ? / X badge
     * on top of the signature field, and wires the click action to open the Signatures tab.
     */
    private void applySignatures(PdfPageView pv) {
        pv.setSignatures(model.getSignatures(), userRotation, layeredSignatures);
        pv.setOnSignatureClicked(sig -> {
            showSignatureProperties(sig);
        });
    }

    public void loadPages() {
        int count = model.getPageCount();
        for (PdfPageView pv : pageViews) {
            pv.unload();
        }
        pagesContainer.getChildren().clear();
        pageViews.clear();
        for (ImageView iv : thumbnailImageViews) {
            iv.setImage(null);
        }
        thumbnailsBox.getChildren().clear();
        thumbnailImageViews.clear();
        inFlightPages.clear();
        inFlightThumbnails.clear();
        renderer.clearCache();

        currentRenderFirst = 0;
        currentRenderLast = Math.min(1, count - 1);
        currentKeepFirst = 0;
        currentKeepLast = Math.min(2, count - 1);

        UserSettings settings = UserSettingsService.getInstance().getSettings();
        this.currentPageLayout = settings.getPageLayout();
        this.singlePageView = (this.currentPageLayout == PageLayoutMode.SINGLE_PAGE);

        for (int i = 0; i < count; i++) {
            PdfPageView pageView = new PdfPageView(i);
            setupPageViewSelection(pageView);
            boolean visible = !singlePageView || (i == 0);
            pageView.setVisible(visible);
            pageView.setManaged(visible);
            pageViews.add(pageView);
            pagesContainer.getChildren().add(pageView);

            // Thumbnail container placeholder
            VBox thumbContainer = createThumbnail(i);
            thumbnailsBox.getChildren().add(thumbContainer);
        }

        if (ribbonBuilder != null) {
            ribbonBuilder.getPageCountLabel().setText("/ " + count);
        }

        // Render initial visible page(s) immediately so Page 1 shows without blocking
        renderInitialPages();

        // Load thumbnails lazily for visible slots only
        Platform.runLater(this::updateVisibleThumbnails);

        // Apply user's preferred view mode (fit to width, fit to page, etc.)
        Platform.runLater(() -> {
            ViewMode vm = settings.getViewMode();
            switch (vm) {
                case FIT_PAGE -> fitToPage();
                case ACTUAL_SIZE -> setActualSize();
                default -> fitToWidth();
            }
        });
    }

    private void renderInitialPages() {
        if (pageViews.isEmpty()) return;
        renderPageAsync(0);
        if (!singlePageView && pageViews.size() > 1) {
            renderPageAsync(1);
        }
    }

    private void updateVisibleThumbnails() {
        if (thumbScroll == null || thumbnailImageViews.isEmpty() || closed) return;
        if (sideTabPane.getSelectionModel().getSelectedIndex() != 0) {
            // Thumbnails tab not active; keep only first 3 thumbnails and unload all others
            for (int i = 3; i < thumbnailImageViews.size(); i++) {
                ImageView iv = thumbnailImageViews.get(i);
                if (iv.getImage() != null) {
                    iv.setImage(null);
                }
            }
            for (int i = 0; i < Math.min(3, thumbnailImageViews.size()); i++) {
                renderThumbnailAsync(i);
            }
            return;
        }

        double vValue = thumbScroll.getVvalue();
        double viewHeight = thumbScroll.getViewportBounds().getHeight();
        double contentHeight = thumbnailsBox.getBoundsInLocal().getHeight();

        double scrollY = vValue * Math.max(0, contentHeight - viewHeight);
        double viewTop = scrollY;
        double viewBottom = scrollY + (viewHeight > 0 ? viewHeight : 600.0);

        // Approximate thumbnail height (130px image + label + padding + spacing ~ 160px)
        double itemH = 160.0;
        int first = Math.max(0, (int) Math.floor((viewTop - 160) / itemH));
        int last = Math.min(thumbnailImageViews.size() - 1, (int) Math.ceil((viewBottom + 160) / itemH));

        int keepFirst = Math.max(0, first - 5);
        int keepLast = Math.min(thumbnailImageViews.size() - 1, last + 5);

        for (int i = 0; i < thumbnailImageViews.size(); i++) {
            if (i >= first && i <= last) {
                renderThumbnailAsync(i);
            } else if (i < keepFirst || i > keepLast) {
                ImageView iv = thumbnailImageViews.get(i);
                if (iv.getImage() != null) {
                    iv.setImage(null);
                }
            }
        }
    }

    private void renderThumbnailAsync(int pageIdx) {
        if (pageIdx < 0 || pageIdx >= thumbnailImageViews.size() || closed) return;
        ImageView iv = thumbnailImageViews.get(pageIdx);
        if (iv.getImage() != null) return;
        if (!inFlightThumbnails.add(pageIdx)) return;

        AsyncExecutor.execute(
                () -> {
                    if (closed || !isThumbnailNeeded(pageIdx)) return null;
                    return renderer.renderThumbnail(pageIdx);
                },
                thumb -> {
                    inFlightThumbnails.remove(pageIdx);
                    if (thumb != null && !closed && pageIdx < thumbnailImageViews.size()) {
                        if (isThumbnailNeeded(pageIdx)) {
                            thumbnailImageViews.get(pageIdx).setImage(thumb);
                        }
                    }
                },
                err -> inFlightThumbnails.remove(pageIdx)
        );
    }

    private boolean isThumbnailNeeded(int pageIdx) {
        if (closed) return false;
        if (sideTabPane.getSelectionModel().getSelectedIndex() != 0) {
            return pageIdx < 3;
        }
        if (thumbScroll == null) return pageIdx < 3;
        double vValue = thumbScroll.getVvalue();
        double viewHeight = thumbScroll.getViewportBounds().getHeight();
        double contentHeight = thumbnailsBox.getBoundsInLocal().getHeight();
        double scrollY = vValue * Math.max(0, contentHeight - viewHeight);
        double viewTop = scrollY;
        double viewBottom = scrollY + (viewHeight > 0 ? viewHeight : 600.0);
        double itemH = 160.0;
        int first = Math.max(0, (int) Math.floor((viewTop - 160) / itemH) - 5);
        int last = Math.min(thumbnailImageViews.size() - 1, (int) Math.ceil((viewBottom + 160) / itemH) + 5);
        return pageIdx >= first && pageIdx <= last;
    }

    private VBox createThumbnail(int index) {
        VBox box = new VBox(4);
        box.setAlignment(Pos.CENTER);
        box.setCursor(javafx.scene.Cursor.HAND);
        box.setPadding(new Insets(4));
        box.getStyleClass().add("thumbnail-item");
        box.setMinHeight(150);

        ImageView iv = new ImageView();
        iv.setFitWidth(100);
        iv.setFitHeight(130);
        iv.setPreserveRatio(true);
        thumbnailImageViews.add(iv);

        Label lbl = new Label("Page " + (index + 1));
        lbl.getStyleClass().add("thumbnail-label");

        box.getChildren().addAll(iv, lbl);
        box.setOnMouseClicked(e -> jumpToPage(index));

        // Drag-and-drop page reordering in the thumbnails sidebar
        box.setOnDragDetected(e -> {
            if (model.getPageCount() <= 1) return;
            Dragboard db = box.startDragAndDrop(TransferMode.MOVE);
            ClipboardContent cc = new ClipboardContent();
            cc.putString("oqteris-page:" + index);
            db.setContent(cc);
            db.setDragView(box.snapshot(null, null));
            e.consume();
        });
        box.setOnDragOver(e -> {
            Dragboard db = e.getDragboard();
            if (db.hasString() && db.getString().startsWith("oqteris-page:")) {
                int src = Integer.parseInt(db.getString().substring("oqteris-page:".length()));
                if (src != index) {
                    e.acceptTransferModes(TransferMode.MOVE);
                    boolean before = e.getY() < box.getHeight() / 2.0;
                    box.setStyle(before
                            ? "-fx-border-color: #2563eb transparent transparent transparent; -fx-border-width: 3 0 0 0;"
                            : "-fx-border-color: transparent transparent #2563eb transparent; -fx-border-width: 0 0 3 0;");
                }
            }
            e.consume();
        });
        box.setOnDragExited(e -> {
            box.setStyle("");
            e.consume();
        });
        box.setOnDragDropped(e -> {
            box.setStyle("");
            Dragboard db = e.getDragboard();
            boolean success = false;
            if (db.hasString() && db.getString().startsWith("oqteris-page:")) {
                try {
                    int src = Integer.parseInt(db.getString().substring("oqteris-page:".length()));
                    boolean before = e.getY() < box.getHeight() / 2.0;
                    int target = (src < index) ? (before ? index - 1 : index) : (before ? index : index + 1);
                    target = Math.max(0, Math.min(model.getPageCount() - 1, target));
                    if (src != target) {
                        model.movePage(src, target);
                        reloadAfterPageArrangement(target);
                    }
                    success = true;
                } catch (Exception ex) {
                    showPageArrangementError("Failed to move page", ex);
                }
            }
            e.setDropCompleted(success);
            e.consume();
        });

        return box;
    }

    public void renderPageAsync(int pageIdx) {
        if (pageIdx < 0 || pageIdx >= pageViews.size() || closed) return;
        final PdfPageView pv = pageViews.get(pageIdx);
        final double zoomAtRequest = currentZoom;
        final int rotationAtRequest = userRotation;

        if (pv.isRenderedAt(zoomAtRequest, rotationAtRequest)) {
            return;
        }

        if (!inFlightPages.add(pageIdx)) {
            return; // Already being rendered
        }

        AsyncExecutor.execute(
                () -> {
                    // Check before starting expensive rendering: is page still in render window?
                    if (closed || !isPageInRenderWindow(pageIdx)) {
                        return null;
                    }
                    return renderer.renderPage(pageIdx, zoomAtRequest, rotationAtRequest);
                },
                img -> {
                    inFlightPages.remove(pageIdx);
                    if (closed) return;
                    if (img != null && zoomAtRequest == currentZoom && rotationAtRequest == userRotation) {
                        // Check before updating UI: is page still within the keep window?
                        if (isPageInKeepWindow(pageIdx)) {
                            pv.updatePageImage(img, zoomAtRequest, rotationAtRequest);
                            pv.setAnnotations(model.getAnnotations());
                            applySignatures(pv);
                        }
                    }
                },
                err -> inFlightPages.remove(pageIdx)
        );
    }

    public boolean isPageInRenderWindow(int pageIdx) {
        if (singlePageView) return pageIdx == currentPage;
        return pageIdx >= currentRenderFirst && pageIdx <= currentRenderLast;
    }

    public boolean isPageInKeepWindow(int pageIdx) {
        if (singlePageView) return pageIdx == currentPage;
        return pageIdx >= currentKeepFirst && pageIdx <= currentKeepLast;
    }

    /**
     * Windowed page rendering: only the pages currently in (or just outside) the visible viewport
     * are rendered. All others are unloaded — their ImageView image is null and their Canvas is
     * detached from the scene graph. This prevents both heap bloat and GPU RTTexture allocation
     * crashes (NGCanvas.renderForcedContent NPE) for off-screen pages.
     *
     * <p>Render window: visible pages + 1 page above + 1 page below (pre-fetch buffer).
     * Keep window: visible pages + 2 pages above + 2 pages below.
     * Unload window: pages outside the keep window are unloaded immediately.</p>
     */
    public void updateVisiblePages() {
        if (pageViews.isEmpty() || closed) return;
        if (singlePageView) {
            currentRenderFirst = currentPage;
            currentRenderLast = currentPage;
            currentKeepFirst = currentPage;
            currentKeepLast = currentPage;
            renderPageAsync(currentPage);
            for (int i = 0; i < pageViews.size(); i++) {
                if (i != currentPage) {
                    pageViews.get(i).unload();
                }
            }
            return;
        }

        double vValue = scrollPane.getVvalue();
        double viewHeight = scrollPane.getViewportBounds().getHeight();
        double contentHeight = pagesContainer.getBoundsInLocal().getHeight();

        if (contentHeight <= 0 || viewHeight <= 0) {
            currentRenderFirst = 0;
            currentRenderLast = Math.min(1, pageViews.size() - 1);
            currentKeepFirst = 0;
            currentKeepLast = Math.min(2, pageViews.size() - 1);
            renderInitialPages();
            return;
        }

        double scrollY = vValue * Math.max(0, contentHeight - viewHeight);
        double viewTop = scrollY;
        double viewBottom = scrollY + viewHeight;

        // Estimated page height for pre-layout bounds calculation
        double estPageH = 1056.0 * currentZoom;
        double spacing = 20.0;
        double viewCenter = scrollY + viewHeight / 2.0;
        int detectedCurrentPage = currentPage;
        double minCenterDist = Double.MAX_VALUE;

        int visibleFirst = -1;
        int visibleLast = -1;

        // First pass: detect visible page span and page closest to viewport center
        for (int i = 0; i < pageViews.size(); i++) {
            PdfPageView pv = pageViews.get(i);
            double pageTop = getPageTop(pv, i, estPageH, spacing);
            double pageH = pv.getHeight() > 0 ? pv.getHeight() : estPageH;
            double pageBottom = pageTop + pageH;

            // Visibility detection
            if (pageBottom >= viewTop && pageTop <= viewBottom) {
                if (visibleFirst == -1) visibleFirst = i;
                visibleLast = i;
            }

            // Center detection for current page status
            double pageCenter = (pageTop + pageBottom) / 2.0;
            double dist = Math.abs(pageCenter - viewCenter);
            if (dist < minCenterDist) {
                minCenterDist = dist;
                detectedCurrentPage = i;
            }
        }

        if (visibleFirst == -1) visibleFirst = detectedCurrentPage;
        if (visibleLast == -1) visibleLast = detectedCurrentPage;

        // Render window: visible pages +/- 1 page
        int renderFirst = Math.max(0, visibleFirst - 1);
        int renderLast = Math.min(pageViews.size() - 1, visibleLast + 1);

        // Keep window: visible pages +/- 2 pages
        int keepFirst = Math.max(0, visibleFirst - 2);
        int keepLast = Math.min(pageViews.size() - 1, visibleLast + 2);

        this.currentRenderFirst = renderFirst;
        this.currentRenderLast = renderLast;
        this.currentKeepFirst = keepFirst;
        this.currentKeepLast = keepLast;

        // Second pass: render needed pages, immediately unload off-screen pages
        for (int i = 0; i < pageViews.size(); i++) {
            PdfPageView pv = pageViews.get(i);
            if (i >= renderFirst && i <= renderLast) {
                renderPageAsync(i);
            } else if (i < keepFirst || i > keepLast) {
                pv.unload();
            }
        }

        if (detectedCurrentPage != currentPage) {
            currentPage = detectedCurrentPage;
            if (ribbonBuilder != null && ribbonBuilder.getPageField() != null) {
                ribbonBuilder.getPageField().setText(String.valueOf(currentPage + 1));
            }
            statusPageLabel.setText("Page " + (currentPage + 1) + " of " + model.getPageCount());
        }
    }

    /**
     * Returns the top Y coordinate of a page, using actual layout bounds when available,
     * and estimated position before the first JavaFX layout pass completes.
     */
    private double getPageTop(PdfPageView pv, int index, double estPageH, double spacing) {
        if (pv.getHeight() > 0 && (index == 0 || pv.getBoundsInParent().getMinY() > 0)) {
            return pv.getBoundsInParent().getMinY();
        }
        return index * (estPageH + spacing);
    }

    public void refreshPageViews() {
        for (PdfPageView pv : pageViews) {
            pv.markUnrendered();
        }
        inFlightPages.clear();

        if (singlePageView) {
            renderPageAsync(currentPage);
        } else {
            updateVisiblePages();
        }
    }

    public void jumpToPage(int pageIndex) {
        if (pageIndex < 0 || pageIndex >= model.getPageCount()) return;
        this.currentPage = pageIndex;
        if (ribbonBuilder != null) {
            ribbonBuilder.getPageField().setText(String.valueOf(currentPage + 1));
        }
        statusPageLabel.setText("Page " + (currentPage + 1) + " of " + model.getPageCount());

        if (singlePageView) {
            for (int i = 0; i < pageViews.size(); i++) {
                boolean visible = (i == currentPage);
                pageViews.get(i).setVisible(visible);
                pageViews.get(i).setManaged(visible);
                if (i != currentPage) {
                    pageViews.get(i).unload();
                }
            }
            scrollPane.setVvalue(0);
            renderPageAsync(currentPage);
        } else {
            if (currentPage < pageViews.size()) {
                PdfPageView target = pageViews.get(currentPage);
                double targetY = target.getBoundsInParent().getMinY();
                double totalHeight = pagesContainer.getBoundsInLocal().getHeight();
                if (totalHeight > 0) {
                    scrollPane.setVvalue(targetY / totalHeight);
                }
            }
            updateVisiblePages();
        }
    }

    // =========================================================================
    // RIBBON ACTION IMPLEMENTATIONS
    // =========================================================================
    public void rotateClockwise() {
        userRotation = (userRotation + 90) % 360;
        renderer.clearCache();
        for (ImageView iv : thumbnailImageViews) {
            iv.setImage(null);
        }
        inFlightThumbnails.clear();
        refreshPageViews();
        updateVisibleThumbnails();
    }

    public void rotateCounterClockwise() {
        userRotation = (userRotation + 270) % 360;
        renderer.clearCache();
        for (ImageView iv : thumbnailImageViews) {
            iv.setImage(null);
        }
        inFlightThumbnails.clear();
        refreshPageViews();
        updateVisibleThumbnails();
    }

    public void rotate180() {
        userRotation = (userRotation + 180) % 360;
        renderer.clearCache();
        for (ImageView iv : thumbnailImageViews) {
            iv.setImage(null);
        }
        inFlightThumbnails.clear();
        refreshPageViews();
        updateVisibleThumbnails();
    }

    public void highlightCurrentPage() {
        PdfAnnotation annot = new PdfAnnotation(
                PdfAnnotation.Type.HIGHLIGHT, currentPage,
                0.15, 0.25, 0.70, 0.04,
                javafx.scene.paint.Color.rgb(254, 240, 138, 0.65), "Highlight"
        );
        model.addAnnotation(annot);
        refreshPageViews();
    }

    public void underlineCurrentPage() {
        PdfAnnotation annot = new PdfAnnotation(
                PdfAnnotation.Type.UNDERLINE, currentPage,
                0.15, 0.30, 0.70, 0.015,
                javafx.scene.paint.Color.web("#0284c7"), "Underline"
        );
        model.addAnnotation(annot);
        refreshPageViews();
    }

    public void addStickyNote() {
        PdfAnnotation annot = new PdfAnnotation(
                PdfAnnotation.Type.NOTE, currentPage,
                0.15, 0.15, 0.04, 0.04,
                javafx.scene.paint.Color.web("#f59e0b"), "Sticky Note"
        );
        model.addAnnotation(annot);
        refreshPageViews();
    }

    public void addTextAnnotation() {
        PdfAnnotation annot = new PdfAnnotation(
                PdfAnnotation.Type.NOTE, currentPage,
                0.20, 0.20, 0.25, 0.06,
                javafx.scene.paint.Color.web("#e0f2fe"), "Text Box"
        );
        model.addAnnotation(annot);
        refreshPageViews();
    }

    public void addFreehandDrawing() {
        PdfAnnotation annot = new PdfAnnotation(
                PdfAnnotation.Type.FREEHAND, currentPage,
                0.25, 0.45, 0.35, 0.15,
                javafx.scene.paint.Color.web("#ef4444"), "Drawing"
        );
        model.addAnnotation(annot);
        refreshPageViews();
    }

    public void addStamp(String text) {
        javafx.scene.paint.Color c;
        if ("APPROVED".equalsIgnoreCase(text) || "FINAL".equalsIgnoreCase(text)) {
            c = javafx.scene.paint.Color.web("#10b981");
        } else if ("CONFIDENTIAL".equalsIgnoreCase(text) || "VOID".equalsIgnoreCase(text)) {
            c = javafx.scene.paint.Color.web("#ef4444");
        } else {
            c = javafx.scene.paint.Color.web("#f59e0b");
        }
        PdfAnnotation annot = new PdfAnnotation(
                PdfAnnotation.Type.NOTE, currentPage,
                0.30, 0.25, 0.40, 0.12,
                c, text != null ? text : "STAMP"
        );
        model.addAnnotation(annot);
        refreshPageViews();
    }

    public void addVisualSignature() {
        PdfAnnotation annot = new PdfAnnotation(
                PdfAnnotation.Type.FREEHAND, currentPage,
                0.60, 0.78, 0.30, 0.08,
                javafx.scene.paint.Color.web("#1e293b"), "Visual Signature"
        );
        model.addAnnotation(annot);
        refreshPageViews();
    }

    public void deleteCurrentPage() {
        if (model.getPageCount() <= 1) {
            Alert alert = new Alert(Alert.AlertType.WARNING, "Cannot delete the only remaining page in the document.", ButtonType.OK);
            if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
            alert.showAndWait();
            return;
        }

        Alert confirm = new Alert(Alert.AlertType.CONFIRMATION,
                "Are you sure you want to delete page " + (currentPage + 1) + " of " + model.getPageCount() + "?",
                ButtonType.YES, ButtonType.NO);
        if (getScene() != null && getScene().getWindow() != null) confirm.initOwner(getScene().getWindow());
        Optional<ButtonType> res = confirm.showAndWait();
        if (res.isPresent() && res.get() == ButtonType.YES) {
            try {
                model.removePage(currentPage);
                int newTarget = Math.max(0, Math.min(model.getPageCount() - 1, currentPage - 1));
                reloadAfterPageArrangement(newTarget);
            } catch (Exception ex) {
                showPageArrangementError("Failed to delete page", ex);
            }
        }
    }

    public static javafx.beans.property.ReadOnlyBooleanProperty hasPageClipboardProperty() {
        return hasPageClipboard;
    }

    public void copyCurrentPage() {
        try {
            pageClipboardBytes = model.exportPageToBytes(currentPage);
            hasPageClipboard.set(pageClipboardBytes != null && pageClipboardBytes.length > 0);
            statusPageLabel.setText("Copied page " + (currentPage + 1) + " of " + model.getPageCount());
        } catch (Exception ex) {
            showPageArrangementError("Failed to copy page", ex);
        }
    }

    public void cutCurrentPage() {
        if (model.getPageCount() <= 1) {
            Alert alert = new Alert(Alert.AlertType.WARNING,
                    "Cannot cut the only remaining page in the document.", ButtonType.OK);
            if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
            alert.showAndWait();
            return;
        }
        try {
            pageClipboardBytes = model.exportPageToBytes(currentPage);
            hasPageClipboard.set(pageClipboardBytes != null && pageClipboardBytes.length > 0);
            model.removePage(currentPage);
            int targetPage = Math.max(0, Math.min(model.getPageCount() - 1, currentPage));
            reloadAfterPageArrangement(targetPage);
        } catch (Exception ex) {
            showPageArrangementError("Failed to cut page", ex);
        }
    }

    public void pastePage() {
        pastePageAt(currentPage + 1);
    }

    public void pastePageAt(int insertIndex) {
        if (pageClipboardBytes == null || pageClipboardBytes.length == 0) {
            Alert alert = new Alert(Alert.AlertType.INFORMATION,
                    "No page is currently in the page clipboard. Use Copy Page or Cut Page first.", ButtonType.OK);
            if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
            alert.showAndWait();
            return;
        }
        try {
            int clamped = Math.max(0, Math.min(model.getPageCount(), insertIndex));
            int inserted = model.pastePageFromBytes(pageClipboardBytes, clamped);
            if (inserted > 0) {
                reloadAfterPageArrangement(clamped);
            }
        } catch (Exception ex) {
            showPageArrangementError("Failed to paste page", ex);
        }
    }

    public void moveCurrentPageUp() {
        if (currentPage <= 0) return;
        try {
            int target = currentPage - 1;
            model.movePage(currentPage, target);
            reloadAfterPageArrangement(target);
        } catch (Exception ex) {
            showPageArrangementError("Failed to move page up", ex);
        }
    }

    public void moveCurrentPageDown() {
        if (currentPage >= model.getPageCount() - 1) return;
        try {
            int target = currentPage + 1;
            model.movePage(currentPage, target);
            reloadAfterPageArrangement(target);
        } catch (Exception ex) {
            showPageArrangementError("Failed to move page down", ex);
        }
    }

    public void addBlankPage() {
        addBlankPageAt(currentPage + 1);
    }

    public void addBlankPageAt(int insertIndex) {
        try {
            int clamped = Math.max(0, Math.min(model.getPageCount(), insertIndex));
            org.apache.pdfbox.pdmodel.PDPage ref = model.getPage(currentPage);
            PDRectangle size = (ref != null && ref.getMediaBox() != null) ? ref.getMediaBox() : PDRectangle.A4;
            model.addBlankPage(clamped, size);
            reloadAfterPageArrangement(clamped);
        } catch (Exception ex) {
            showPageArrangementError("Failed to add blank page", ex);
        }
    }

    public void insertPagesFromPdf() {
        javafx.stage.FileChooser fc = new javafx.stage.FileChooser();
        fc.setTitle("Insert Pages from PDF");
        fc.getExtensionFilters().add(new javafx.stage.FileChooser.ExtensionFilter("PDF Files (*.pdf)", "*.pdf"));
        if (model.getFile() != null && model.getFile().getParentFile() != null
                && model.getFile().getParentFile().exists()) {
            fc.setInitialDirectory(model.getFile().getParentFile());
        }
        javafx.stage.Window owner = getScene() != null ? getScene().getWindow() : null;
        File chosen = fc.showOpenDialog(owner);
        if (chosen == null) return;

        try {
            int insertIndex = Math.min(model.getPageCount(), currentPage + 1);
            int inserted = model.insertPagesFromPdf(chosen, insertIndex);
            if (inserted > 0) {
                reloadAfterPageArrangement(insertIndex);
            }
        } catch (Exception ex) {
            showPageArrangementError("Failed to insert pages from PDF", ex);
        }
    }

    public void showRearrangePagesDialog() {
        int count = model.getPageCount();
        if (count <= 1) {
            Alert alert = new Alert(Alert.AlertType.INFORMATION,
                    "Document has only 1 page. Add or paste more pages to rearrange.", ButtonType.OK);
            if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
            alert.showAndWait();
            return;
        }

        Dialog<List<Integer>> dialog = new Dialog<>();
        dialog.setTitle("Rearrange Pages");
        dialog.setHeaderText("Drag and drop thumbnails to reorder pages in \"" + model.getTitle() + "\"");
        dialog.setResizable(true);
        if (getScene() != null && getScene().getWindow() != null) {
            dialog.initOwner(getScene().getWindow());
        }

        ButtonType applyType = new ButtonType("Apply", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(applyType, ButtonType.CANCEL);

        FlowPane grid = new FlowPane(12, 12);
        grid.setPadding(new Insets(12));
        grid.setPrefWrapLength(560);

        List<VBox> cards = new ArrayList<>(count);
        final int[] selectedPos = { Math.max(0, Math.min(count - 1, currentPage)) };
        final boolean[] dialogClosed = { false };
        dialog.setOnHidden(e -> dialogClosed[0] = true);

        Runnable refreshCardStyles = () -> {
            for (int idx = 0; idx < cards.size(); idx++) {
                VBox card = cards.get(idx);
                if (idx == selectedPos[0]) {
                    card.setStyle("-fx-background-color: rgba(37, 99, 235, 0.12); -fx-border-color: #2563eb; -fx-border-width: 2; -fx-border-radius: 6; -fx-background-radius: 6;");
                } else {
                    card.setStyle("-fx-background-color: rgba(148, 163, 184, 0.08); -fx-border-color: rgba(148, 163, 184, 0.35); -fx-border-width: 1; -fx-border-radius: 6; -fx-background-radius: 6;");
                }
            }
        };

        Runnable rebuildGrid = () -> {
            grid.getChildren().setAll(cards);
            refreshCardStyles.run();
        };

        for (int i = 0; i < count; i++) {
            final int origIdx = i;
            VBox card = new VBox(6);
            card.setAlignment(Pos.CENTER);
            card.setPadding(new Insets(8));
            card.setPrefSize(116, 158);
            card.setCursor(javafx.scene.Cursor.HAND);
            card.setUserData(origIdx);

            ImageView iv = new ImageView();
            iv.setFitWidth(94);
            iv.setFitHeight(120);
            iv.setPreserveRatio(true);
            if (origIdx < thumbnailImageViews.size() && thumbnailImageViews.get(origIdx).getImage() != null) {
                iv.setImage(thumbnailImageViews.get(origIdx).getImage());
            } else {
                AsyncExecutor.execute(
                        () -> dialogClosed[0] ? null : renderer.renderThumbnail(origIdx),
                        img -> {
                            if (img != null && !dialogClosed[0]) {
                                iv.setImage(img);
                            }
                        },
                        null
                );
            }

            Label pageLbl = new Label("Page " + (origIdx + 1));
            pageLbl.setStyle("-fx-font-size: 11px; -fx-font-weight: 600;");
            card.getChildren().addAll(iv, pageLbl);

            card.setOnMouseClicked(e -> {
                selectedPos[0] = cards.indexOf(card);
                refreshCardStyles.run();
            });

            card.setOnDragDetected(e -> {
                int pos = cards.indexOf(card);
                selectedPos[0] = pos;
                refreshCardStyles.run();
                Dragboard db = card.startDragAndDrop(TransferMode.MOVE);
                ClipboardContent cc = new ClipboardContent();
                cc.putString("rearrange-pos:" + pos);
                db.setContent(cc);
                db.setDragView(card.snapshot(null, null));
                e.consume();
            });

            card.setOnDragOver(e -> {
                Dragboard db = e.getDragboard();
                if (db.hasString() && db.getString().startsWith("rearrange-pos:")) {
                    int srcPos = Integer.parseInt(db.getString().substring("rearrange-pos:".length()));
                    int curPos = cards.indexOf(card);
                    if (srcPos != curPos) {
                        e.acceptTransferModes(TransferMode.MOVE);
                        boolean before = e.getX() < card.getWidth() / 2.0;
                        card.setStyle(before
                                ? "-fx-background-color: rgba(37, 99, 235, 0.08); -fx-border-color: #cbd5e1 #cbd5e1 #cbd5e1 #2563eb; -fx-border-width: 1 1 1 4; -fx-border-radius: 6; -fx-background-radius: 6;"
                                : "-fx-background-color: rgba(37, 99, 235, 0.08); -fx-border-color: #cbd5e1 #2563eb #cbd5e1 #cbd5e1; -fx-border-width: 1 4 1 1; -fx-border-radius: 6; -fx-background-radius: 6;");
                    }
                }
                e.consume();
            });

            card.setOnDragExited(e -> {
                refreshCardStyles.run();
                e.consume();
            });

            card.setOnDragDropped(e -> {
                Dragboard db = e.getDragboard();
                boolean success = false;
                if (db.hasString() && db.getString().startsWith("rearrange-pos:")) {
                    int srcPos = Integer.parseInt(db.getString().substring("rearrange-pos:".length()));
                    int curPos = cards.indexOf(card);
                    boolean before = e.getX() < card.getWidth() / 2.0;
                    int targetPos = (srcPos < curPos) ? (before ? curPos - 1 : curPos) : (before ? curPos : curPos + 1);
                    targetPos = Math.max(0, Math.min(cards.size() - 1, targetPos));
                    if (srcPos >= 0 && srcPos < cards.size() && srcPos != targetPos) {
                        VBox moved = cards.remove(srcPos);
                        cards.add(targetPos, moved);
                        selectedPos[0] = targetPos;
                        rebuildGrid.run();
                    }
                    success = true;
                }
                refreshCardStyles.run();
                e.setDropCompleted(success);
                e.consume();
            });

            cards.add(card);
        }

        rebuildGrid.run();

        ScrollPane scroll = new ScrollPane(grid);
        scroll.setFitToWidth(true);
        scroll.setPrefSize(580, 420);

        Button moveFirstBtn = new Button("Move to First");
        Button moveLeftBtn = new Button("Move Earlier");
        Button moveRightBtn = new Button("Move Later");
        Button moveLastBtn = new Button("Move to Last");

        moveFirstBtn.setOnAction(e -> {
            int pos = selectedPos[0];
            if (pos > 0) {
                VBox moved = cards.remove(pos);
                cards.add(0, moved);
                selectedPos[0] = 0;
                rebuildGrid.run();
            }
        });
        moveLeftBtn.setOnAction(e -> {
            int pos = selectedPos[0];
            if (pos > 0) {
                VBox moved = cards.remove(pos);
                cards.add(pos - 1, moved);
                selectedPos[0] = pos - 1;
                rebuildGrid.run();
            }
        });
        moveRightBtn.setOnAction(e -> {
            int pos = selectedPos[0];
            if (pos >= 0 && pos < cards.size() - 1) {
                VBox moved = cards.remove(pos);
                cards.add(pos + 1, moved);
                selectedPos[0] = pos + 1;
                rebuildGrid.run();
            }
        });
        moveLastBtn.setOnAction(e -> {
            int pos = selectedPos[0];
            if (pos >= 0 && pos < cards.size() - 1) {
                VBox moved = cards.remove(pos);
                cards.add(moved);
                selectedPos[0] = cards.size() - 1;
                rebuildGrid.run();
            }
        });

        HBox controls = new HBox(8, moveFirstBtn, moveLeftBtn, moveRightBtn, moveLastBtn);
        controls.setAlignment(Pos.CENTER_LEFT);

        VBox content = new VBox(10, scroll, controls);
        content.setPadding(new Insets(8));
        dialog.getDialogPane().setContent(content);

        dialog.setResultConverter(bt -> {
            if (bt == applyType) {
                List<Integer> order = new ArrayList<>(cards.size());
                for (VBox c : cards) {
                    order.add((Integer) c.getUserData());
                }
                return order;
            }
            return null;
        });

        Optional<List<Integer>> result = dialog.showAndWait();
        result.ifPresent(newOrder -> {
            try {
                int selFinal = Math.max(0, Math.min(newOrder.size() - 1, selectedPos[0]));
                model.rearrangePages(newOrder);
                reloadAfterPageArrangement(selFinal);
            } catch (Exception ex) {
                showPageArrangementError("Failed to rearrange pages", ex);
            }
        });
    }

    private void reloadAfterPageArrangement(int targetPageIndex) {
        clearSearch();
        loadPages();
        int clamped = Math.max(0, Math.min(model.getPageCount() - 1, targetPageIndex));
        jumpToPage(clamped);
    }

    private void showPageArrangementError(String title, Exception ex) {
        Alert err = new Alert(Alert.AlertType.ERROR, title + ": " + ex.getMessage(), ButtonType.OK);
        if (getScene() != null && getScene().getWindow() != null) err.initOwner(getScene().getWindow());
        err.showAndWait();
    }

    public void showOcrDialog() {
        int pageCount = model.getPageCount();
        if (pageCount <= 0) return;

        if (!model.getSignatures().isEmpty()) {
            Alert sigWarn = new Alert(Alert.AlertType.CONFIRMATION,
                    "This document contains digital signatures. Embedding OCR text modifies the PDF " +
                    "and will invalidate existing signatures. Continue?",
                    ButtonType.YES, ButtonType.NO);
            sigWarn.setTitle("Digital Signature Warning");
            if (getScene() != null && getScene().getWindow() != null) sigWarn.initOwner(getScene().getWindow());
            Optional<ButtonType> res = sigWarn.showAndWait();
            if (res.isEmpty() || res.get() != ButtonType.YES) {
                return;
            }
        }

        Dialog<OcrOptions> dialog = new Dialog<>();
        dialog.setTitle("Recognize Text (OCR)");
        dialog.setHeaderText("Embed searchable and editable text layer into scanned pages");
        if (getScene() != null && getScene().getWindow() != null) {
            dialog.initOwner(getScene().getWindow());
        }

        ButtonType runType = new ButtonType("Run OCR", ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(runType, ButtonType.CANCEL);

        ToggleGroup scopeGroup = new ToggleGroup();
        RadioButton currentPageRb = new RadioButton("Current page (Page " + (currentPage + 1) + ")");
        currentPageRb.setToggleGroup(scopeGroup);
        RadioButton allPagesRb = new RadioButton("All pages (1 - " + pageCount + ")");
        allPagesRb.setToggleGroup(scopeGroup);
        allPagesRb.setSelected(true);
        RadioButton rangeRb = new RadioButton("Page range:");
        rangeRb.setToggleGroup(scopeGroup);

        TextField fromField = new TextField("1");
        fromField.setPrefWidth(55);
        TextField toField = new TextField(String.valueOf(pageCount));
        toField.setPrefWidth(55);
        fromField.disableProperty().bind(rangeRb.selectedProperty().not());
        toField.disableProperty().bind(rangeRb.selectedProperty().not());
        HBox rangeRow = new HBox(8, rangeRb, new Label("From"), fromField, new Label("to"), toField);
        rangeRow.setAlignment(Pos.CENTER_LEFT);

        ComboBox<String> langCombo = new ComboBox<>();
        langCombo.getItems().setAll(Tess4jOcrEngine.getAvailableLanguages());
        langCombo.getSelectionModel().select("eng");
        if (langCombo.getValue() == null && !langCombo.getItems().isEmpty()) {
            langCombo.getSelectionModel().selectFirst();
        }
        HBox langRow = new HBox(8, new Label("Language:"), langCombo);
        langRow.setAlignment(Pos.CENTER_LEFT);

        CheckBox skipExistingCb = new CheckBox("Skip pages that already have selectable text");
        skipExistingCb.setSelected(true);

        VBox content = new VBox(10, currentPageRb, allPagesRb, rangeRow, new Separator(), langRow, skipExistingCb);
        content.setPadding(new Insets(12));
        dialog.getDialogPane().setContent(content);

        dialog.setResultConverter(bt -> {
            if (bt != runType) return null;
            int start = 0;
            int end = pageCount - 1;
            if (currentPageRb.isSelected()) {
                start = currentPage;
                end = currentPage;
            } else if (rangeRb.isSelected()) {
                try {
                    start = Math.max(0, Math.min(pageCount - 1, Integer.parseInt(fromField.getText().trim()) - 1));
                    end = Math.max(start, Math.min(pageCount - 1, Integer.parseInt(toField.getText().trim()) - 1));
                } catch (NumberFormatException ignored) {
                }
            }
            String lang = langCombo.getValue() != null ? langCombo.getValue() : "eng";
            return new OcrOptions(lang, 300f, start, end, skipExistingCb.isSelected());
        });

        Optional<OcrOptions> optResult = dialog.showAndWait();
        optResult.ifPresent(this::runOcrWithProgress);
    }

    private void runOcrWithProgress(OcrOptions options) {
        java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean(false);

        Dialog<Void> progressDialog = new Dialog<>();
        progressDialog.setTitle("Running OCR...");
        progressDialog.setHeaderText("Recognizing text and embedding searchable layer");
        if (getScene() != null && getScene().getWindow() != null) {
            progressDialog.initOwner(getScene().getWindow());
        }
        progressDialog.getDialogPane().getButtonTypes().add(ButtonType.CANCEL);

        ProgressBar progressBar = new ProgressBar(0);
        progressBar.setPrefWidth(320);
        Label statusLabel = new Label("Initializing OCR engine...");
        VBox box = new VBox(10, statusLabel, progressBar);
        box.setPadding(new Insets(12));
        progressDialog.getDialogPane().setContent(box);

        javafx.scene.Node cancelBtn = progressDialog.getDialogPane().lookupButton(ButtonType.CANCEL);
        if (cancelBtn != null) {
            cancelBtn.addEventFilter(javafx.event.ActionEvent.ACTION, e -> {
                cancelled.set(true);
                statusLabel.setText("Cancelling...");
            });
        }
        progressDialog.setOnCloseRequest(e -> cancelled.set(true));

        AsyncExecutor.execute(
                () -> {
                    try {
                        PdfOcrService service = new PdfOcrService();
                        return service.recognizeAndEmbed(
                                model.getPdDocument(),
                                options,
                                cancelled,
                                (done, total) -> Platform.runLater(() -> {
                                    progressBar.setProgress((double) done / Math.max(1, total));
                                    statusLabel.setText("Processing page " + done + " of " + total + "...");
                                })
                        );
                    } catch (IOException ex) {
                        throw new java.io.UncheckedIOException(ex);
                    }
                },
                summary -> {
                    progressDialog.close();
                    if (summary.processedPages() > 0) {
                        model.setModified(true);
                        clearSearch();
                        for (PdfPageView pv : pageViews) {
                            pv.setPageContent(null);
                        }
                        refreshPageViews();
                    }
                    String msg = summary.cancelled()
                            ? String.format("OCR cancelled. Processed %d page(s), embedded %d word(s).",
                                    summary.processedPages(), summary.totalWords())
                            : String.format("OCR completed: embedded %d word(s) across %d page(s)%s.",
                                    summary.totalWords(),
                                    summary.processedPages(),
                                    summary.skippedPages() > 0 ? " (" + summary.skippedPages() + " skipped)" : "");
                    Alert info = new Alert(Alert.AlertType.INFORMATION, msg, ButtonType.OK);
                    if (getScene() != null && getScene().getWindow() != null) info.initOwner(getScene().getWindow());
                    info.showAndWait();
                },
                err -> {
                    progressDialog.close();
                    showPageArrangementError("OCR failed", err instanceof Exception ex ? ex : new RuntimeException(err));
                }
        );

        progressDialog.show();
    }

    public void setSinglePageView(boolean single) {
        setPageLayout(single ? PageLayoutMode.SINGLE_PAGE : PageLayoutMode.CONTINUOUS);
    }

    public void setPageLayout(PageLayoutMode layout) {
        this.currentPageLayout = (layout != null) ? layout : PageLayoutMode.CONTINUOUS;
        this.singlePageView = (this.currentPageLayout == PageLayoutMode.SINGLE_PAGE);
        for (int i = 0; i < pageViews.size(); i++) {
            boolean visible = !singlePageView || (i == currentPage);
            pageViews.get(i).setVisible(visible);
            pageViews.get(i).setManaged(visible);
            if (singlePageView && i != currentPage) {
                pageViews.get(i).unload();
            }
        }
        if (singlePageView) {
            scrollPane.setVvalue(0);
            renderPageAsync(currentPage);
        } else {
            updateVisiblePages();
        }
        UserSettingsService.getInstance().update(s -> s.setPageLayout(this.currentPageLayout));
    }

    public PageLayoutMode getPageLayout() {
        return currentPageLayout;
    }

    public void selectSidebarTab(SidebarTab tab) {
        if (tab == null) tab = SidebarTab.THUMBNAILS;
        selectSidebarTab(tab.getIndex());
    }

    public void selectSidebarTab(int index) {
        sideTabPane.setVisible(true);
        sideTabPane.setManaged(true);
        if (index >= 0 && index < sideTabPane.getTabs().size()) {
            sideTabPane.getSelectionModel().select(index);
        }
        SidebarTab tab = SidebarTab.fromIndex(index);
        UserSettingsService.getInstance().update(s -> {
            s.setSidebarOpen(true);
            s.setSidebarTab(tab);
        });
    }

    public void toggleSidebar() {
        boolean next = !sideTabPane.isVisible();
        sideTabPane.setVisible(next);
        sideTabPane.setManaged(next);
        UserSettingsService.getInstance().update(s -> s.setSidebarOpen(next));
    }

    public ViewMode getCurrentViewMode() {
        return currentViewMode;
    }

    public void fitToWidth() {
        this.currentViewMode = ViewMode.FIT_WIDTH;
        if (model.getPageCount() <= 0) return;
        try {
            double vpWidth = scrollPane.getViewportBounds().getWidth();
            if (vpWidth <= 50) vpWidth = scrollPane.getWidth();
            if (vpWidth <= 50) vpWidth = 800;

            // Account for pagesContainer horizontal padding (24px each side) and page border (2px)
            double availWidth = Math.max(100, vpWidth - 52);
            double displayWidthAt100 = getDisplayedPageDimension(currentPage, true);
            double targetZoom = Math.max(0.25, Math.min(4.0, availWidth / Math.max(1.0, displayWidthAt100)));
            setZoom(targetZoom);
            UserSettingsService.getInstance().update(s -> s.setViewMode(ViewMode.FIT_WIDTH));
        } catch (Exception ignored) {}
    }

    public void fitToPage() {
        this.currentViewMode = ViewMode.FIT_PAGE;
        if (model.getPageCount() <= 0) return;
        try {
            double vpHeight = scrollPane.getViewportBounds().getHeight();
            if (vpHeight <= 50) vpHeight = scrollPane.getHeight();
            if (vpHeight <= 50) vpHeight = 600;

            // Account for pagesContainer vertical padding (24px each side) and page border (2px)
            double availHeight = Math.max(100, vpHeight - 52);
            double displayHeightAt100 = getDisplayedPageDimension(currentPage, false);
            double targetZoom = Math.max(0.25, Math.min(4.0, availHeight / Math.max(1.0, displayHeightAt100)));
            setZoom(targetZoom);
            UserSettingsService.getInstance().update(s -> s.setViewMode(ViewMode.FIT_PAGE));
        } catch (Exception ignored) {}
    }

    /**
     * Returns the displayed width or height (in JavaFX pixels at 100% zoom) of the given page,
     * accounting for PDF points-to-SCREEN_DPI scaling and both intrinsic page rotation and user rotation.
     */
    private double getDisplayedPageDimension(int pageIndex, boolean width) {
        PDPage page = model.getPage(Math.max(0, pageIndex));
        PDRectangle box = page != null ? page.getCropBox() : null;
        if (box == null && page != null) box = page.getMediaBox();
        double pw = box != null ? box.getWidth() : 595.0;
        double ph = box != null ? box.getHeight() : 842.0;
        int pageRot = page != null ? page.getRotation() : 0;
        boolean swapped = ((pageRot + userRotation) % 180) != 0;
        double points = width ? (swapped ? ph : pw) : (swapped ? pw : ph);
        return points * (PdfPageRenderer.SCREEN_DPI / 72.0);
    }

    public void setActualSize() {
        this.currentViewMode = ViewMode.ACTUAL_SIZE;
        setZoom(1.0);
        UserSettingsService.getInstance().update(s -> s.setViewMode(ViewMode.ACTUAL_SIZE));
    }

    public void reverifySignatures() {
        model.reVerifySignatures();
        applyValidityAppearance();
        renderer.clearCache();
        refreshPageViews();
        updateSignatureBadge();
        signaturePanel.refreshSignatures();
    }

    public void showSignatureDetails() {
        showSignatureProperties(null);
    }

    public void showSignatureProperties(PdfSignatureInfo sig) {
        if (sig == null) {
            List<PdfSignatureInfo> sigs = model.getSignatures();
            if (!sigs.isEmpty()) {
                sig = sigs.get(0);
            }
        }
        if (sig != null) {
            Stage owner = (getScene() != null && getScene().getWindow() instanceof Stage s) ? s : null;
            SignaturePropertiesDialog dialog = new SignaturePropertiesDialog(owner, sig, model, this::reverifySignatures);
            dialog.show();
        } else {
            selectSidebarTab(2);
        }
    }

    public void showPageProperties() {
        try {
            var page = model.getPage(currentPage);
            var mediaBox = page != null ? page.getMediaBox() : null;
            String w = mediaBox != null ? String.format("%.1f pt (%.1f mm)", mediaBox.getWidth(), mediaBox.getWidth() * 25.4 / 72.0) : "N/A";
            String h = mediaBox != null ? String.format("%.1f pt (%.1f mm)", mediaBox.getHeight(), mediaBox.getHeight() * 25.4 / 72.0) : "N/A";
            int rot = page != null ? page.getRotation() : 0;

            Alert alert = new Alert(Alert.AlertType.INFORMATION);
            alert.setTitle("Page Properties - Oqteris");
            alert.setHeaderText("Page " + (currentPage + 1) + " of " + model.getPageCount());
            alert.setContentText(
                    "Width: " + w + "\n" +
                    "Height: " + h + "\n" +
                    "Intrinsic Rotation: " + rot + "°\n" +
                    "Display User Rotation: " + userRotation + "°\n" +
                    "Total Pages: " + model.getPageCount()
            );
            if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
            alert.showAndWait();
        } catch (Exception ex) {
            Alert err = new Alert(Alert.AlertType.ERROR, "Unable to read page properties: " + ex.getMessage(), ButtonType.OK);
            err.showAndWait();
        }
    }

    public void showDocumentProperties() {
        var info = model.getPdDocument().getDocumentInformation();
        String title = (info != null && info.getTitle() != null) ? info.getTitle() : model.getTitle();
        String author = (info != null && info.getAuthor() != null) ? info.getAuthor() : "Not specified";
        String subject = (info != null && info.getSubject() != null) ? info.getSubject() : "Not specified";
        String producer = (info != null && info.getProducer() != null) ? info.getProducer() : "Apache PDFBox / Oqteris";
        float ver = model.getPdDocument().getVersion();
        boolean enc = model.isEncrypted();

        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Document Properties - Oqteris");
        alert.setHeaderText(title);
        alert.setContentText(
                "Author: " + author + "\n" +
                "Subject: " + subject + "\n" +
                "PDF Version: " + ver + "\n" +
                "Page Count: " + model.getPageCount() + "\n" +
                "Encrypted: " + (enc ? "Yes" : "No") + "\n" +
                "Producer: " + producer + "\n" +
                "File: " + (model.getFile() != null ? model.getFile().getAbsolutePath() : "In-Memory")
        );
        if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
        alert.showAndWait();
    }

    public void showEncryptionStatus() {
        boolean enc = model.isEncrypted();
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Document Security - Oqteris");
        alert.setHeaderText(enc ? "Encrypted Document" : "Standard Security (Unencrypted)");
        alert.setContentText(enc ?
                "This document is encrypted with password protection.\nSecurity Handler: Standard Encryption" :
                "This document is not password protected.\nAll reading and annotation capabilities are unrestricted."
        );
        if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
        alert.showAndWait();
    }

    public void showPermissionsStatus() {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Document Permissions - Oqteris");
        alert.setHeaderText("Access Permissions");
        alert.setContentText(
                "Printing: Allowed\n" +
                "Content Copying: Allowed\n" +
                "Annotations & Comments: Allowed\n" +
                "Form Filling: Allowed\n" +
                "Page Extraction: Allowed"
        );
        if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
        alert.showAndWait();
    }

    public void showFormNotice() {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Interactive Forms - Oqteris");
        alert.setHeaderText("AcroForm Fields");
        alert.setContentText("Form fields in this document can be clicked and edited directly on the page surface.");
        if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
        alert.showAndWait();
    }

    public void clearFormFields() {
        try {
            var catalog = model.getPdDocument().getDocumentCatalog();
            var acroForm = catalog != null ? catalog.getAcroForm() : null;
            if (acroForm != null) {
                for (var field : acroForm.getFields()) {
                    field.setValue("");
                }
                model.setModified(true);
                refreshPageViews();
            }
        } catch (Exception ignored) {}
    }

    public void emailDocument() {
        if (model.getFile() != null && java.awt.Desktop.isDesktopSupported()) {
            try {
                java.awt.Desktop.getDesktop().mail(new java.net.URI("mailto:?subject=" +
                        java.net.URLEncoder.encode("PDF: " + model.getTitle(), java.nio.charset.StandardCharsets.UTF_8)));
            } catch (Exception ignored) {}
        }
    }

    public void copyFilePath() {
        if (model.getFile() != null) {
            var cc = new javafx.scene.input.ClipboardContent();
            cc.putString(model.getFile().getAbsolutePath());
            javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
        }
    }

    public void openContainingFolder() {
        if (model.getFile() != null && java.awt.Desktop.isDesktopSupported()) {
            try {
                java.awt.Desktop.getDesktop().open(model.getFile().getParentFile());
            } catch (Exception ignored) {}
        }
    }

    public void showKeyboardShortcuts() {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Keyboard Shortcuts - Oqteris");
        alert.setHeaderText("Oqteris PDF Shortcuts");
        alert.setContentText(
                "Ctrl+O: Open PDF\n" +
                "Ctrl+S: Save Document\n" +
                "Ctrl+Shift+S: Save As\n" +
                "Ctrl+P: Print\n" +
                "Ctrl+F: Find Text\n" +
                "Ctrl+0: Actual Size (100%)\n" +
                "Ctrl++: Zoom In\n" +
                "Ctrl+-: Zoom Out\n" +
                "F11: Full Screen Mode\n" +
                "Ctrl+C: Copy Text\n" +
                "Ctrl+A: Select All Text\n" +
                "Home / End: First / Last Page\n" +
                "Page Up / Page Down: Previous / Next Page"
        );
        if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
        alert.showAndWait();
    }

    public void showDocumentation() {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle("Oqteris Documentation");
        alert.setHeaderText("Oqteris PDF Reader & Editor");
        alert.setContentText(
                "Oqteris is a dedicated desktop PDF reader and editor.\n\n" +
                "Key features:\n" +
                "• Professional Desktop Ribbon Interface\n" +
                "• Digital Signature Verification and X.509 Trust Management\n" +
                "• High-resolution Page Rendering with Async Cache\n" +
                "• Markup & Comments: Highlights, Underlines, Sticky Notes, Stamps\n" +
                "• Full search and outline bookmark navigation\n" +
                "• Light and Dark desktop themes"
        );
        if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
        alert.showAndWait();
    }

    public void showUpdateNotice() {
        Stage stage = (getScene() != null && getScene().getWindow() instanceof Stage s) ? s : null;
        UpdateCheckerService.getInstance().checkForUpdatesAsync(stage, true);
    }

    public void showDisabledFeatureNotice(String title, String message) {
        Alert alert = new Alert(Alert.AlertType.INFORMATION);
        alert.setTitle(title + " - Oqteris");
        alert.setHeaderText(title);
        alert.setContentText(message);
        if (getScene() != null && getScene().getWindow() != null) alert.initOwner(getScene().getWindow());
        alert.showAndWait();
    }

    private void toggleSearch(boolean visible) {
        searchBar.setVisible(visible);
        searchBar.setManaged(visible);
        if (visible) {
            searchField.requestFocus();
        } else {
            clearSearch();
        }
    }

    private void performSearch(String query, boolean jumpToFirst) {
        if (query == null || query.isBlank()) {
            clearSearch();
            return;
        }

        clearSearch();
        final int gen = searchGeneration;
        lastSearchQuery = query;

        AsyncExecutor.execute(
                () -> {
                    List<PdfPageContent.SearchMatch> results = new ArrayList<>();
                    try {
                        for (int p = 0; p < model.getPageCount(); p++) {
                            results.addAll(PdfPageContent.findMatches(model.getPdDocument(), p, query));
                        }
                    } catch (Exception ignored) {
                    }
                    return results;
                },
                results -> {
                    if (gen != searchGeneration) return;
                    searchResults.addAll(results);
                    if (!results.isEmpty()) {
                        Map<Integer, List<double[]>> byPage = new HashMap<>();
                        for (PdfPageContent.SearchMatch match : results) {
                            byPage.computeIfAbsent(match.pageIndex, k -> new ArrayList<>()).addAll(match.rects);
                        }
                        currentMatchIndex = 0;
                        PdfPageContent.SearchMatch first = results.get(0);
                        for (int p = 0; p < pageViews.size(); p++) {
                            List<double[]> pageRects = byPage.get(p);
                            List<double[]> activeRects = (p == first.pageIndex) ? first.rects : null;
                            pageViews.get(p).setSearchHighlights(pageRects, activeRects);
                        }
                        searchResultLabel.setText("Match 1 of " + results.size());
                        if (jumpToFirst) {
                            scrollToMatch(first);
                        }
                    } else {
                        searchResultLabel.setText("No matches found");
                    }
                },
                null
        );
    }

    private void navigateSearch(int direction) {
        if (searchResults.isEmpty()) return;
        int prevPage = searchResults.get(currentMatchIndex).pageIndex;
        currentMatchIndex = (currentMatchIndex + direction + searchResults.size()) % searchResults.size();
        PdfPageContent.SearchMatch current = searchResults.get(currentMatchIndex);
        searchResultLabel.setText("Match " + (currentMatchIndex + 1) + " of " + searchResults.size());

        if (prevPage != current.pageIndex && prevPage >= 0 && prevPage < pageViews.size()) {
            pageViews.get(prevPage).setActiveSearchHighlights(null);
        }
        if (current.pageIndex >= 0 && current.pageIndex < pageViews.size()) {
            pageViews.get(current.pageIndex).setActiveSearchHighlights(current.rects);
        }
        scrollToMatch(current);
    }

    private void scrollToMatch(PdfPageContent.SearchMatch match) {
        jumpToPage(match.pageIndex);
        if (match.rects.isEmpty() || match.pageIndex < 0 || match.pageIndex >= pageViews.size()) {
            return;
        }
        PdfPageView target = pageViews.get(match.pageIndex);
        double[] rawRect = match.rects.get(0);
        double[] rect = PdfSignatureVerifier.rotateNormRect(
                rawRect[0], rawRect[1], rawRect[2], rawRect[3], userRotation);
        double matchNormY = rect[1] + rect[3] / 2.0;

        double viewportH = scrollPane.getViewportBounds().getHeight();
        double totalH = pagesContainer.getBoundsInLocal().getHeight();
        double maxScrollY = totalH - viewportH;
        if (maxScrollY > 0 && viewportH > 0) {
            double pageTop = singlePageView ? 0.0 : target.getBoundsInParent().getMinY();
            double pageH = target.getBoundsInParent().getHeight();
            if (pageH <= 0) pageH = target.getPrefHeight();
            double targetY = pageTop + matchNormY * pageH - viewportH * 0.4;
            scrollPane.setVvalue(Math.max(0.0, Math.min(1.0, targetY / maxScrollY)));
            if (!singlePageView) {
                updateVisiblePages();
            }
        }
    }

    private void clearSearch() {
        searchGeneration++;
        lastSearchQuery = null;
        searchResults.clear();
        searchResultLabel.setText("");
        for (PdfPageView pv : pageViews) {
            pv.setSearchHighlights(null, null);
        }
    }

    @Override
    public DocumentModel getDocument() {
        return model;
    }

    @Override
    public Node getRibbonToolbar() {
        return ribbon;
    }

    @Override
    public Node getStatusBarNode() {
        return statusPageLabel;
    }

    @Override
    public double getZoom() {
        return currentZoom;
    }

    @Override
    public void setZoom(double zoom) {
        this.currentZoom = Math.max(0.25, Math.min(4.0, zoom));
        refreshPageViews();
        if (windowHost != null) {
            windowHost.onZoomChanged(this.currentZoom);
        }
    }

    @Override
    public void showSearch() {
        toggleSearch(true);
    }

    @Override
    public void copy() {
        try {
            for (PdfPageView pv : pageViews) {
                if (pv.getSelectedObject() != null) {
                    PdfPageContent.PageObject obj = pv.getSelectedObject();
                    javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
                    if (obj.type == PdfPageContent.ObjectType.IMAGE && obj.payload instanceof org.apache.pdfbox.pdmodel.graphics.image.PDImage pdImage) {
                        java.awt.image.BufferedImage bimg = pdImage.getImage();
                        if (bimg != null) {
                            // Composite onto pure white background so transparent areas never appear black when pasted
                            int w = bimg.getWidth();
                            int h = bimg.getHeight();
                            java.awt.image.BufferedImage rgbImg = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
                            java.awt.Graphics2D g2 = rgbImg.createGraphics();
                            g2.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                            g2.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY);
                            g2.setColor(java.awt.Color.WHITE);
                            g2.fillRect(0, 0, w, h);
                            g2.drawImage(bimg, 0, 0, null);
                            g2.dispose();

                            cc.putImage(javafx.embed.swing.SwingFXUtils.toFXImage(rgbImg, null));
                        }
                    } else if (obj.type == PdfPageContent.ObjectType.SHAPE) {
                        try {
                            Image pageImg = renderer.renderPage(pv.getPageIndex(), 2.0);
                            if (pageImg != null) {
                                double pw = model.getPage(pv.getPageIndex()).getMediaBox().getWidth();
                                double ph = model.getPage(pv.getPageIndex()).getMediaBox().getHeight();
                                double scaleX = pageImg.getWidth() / pw;
                                double scaleY = pageImg.getHeight() / ph;
                                int sx = (int) Math.max(0, obj.normX * pw * scaleX);
                                int sy = (int) Math.max(0, obj.normY * ph * scaleY);
                                int sw = (int) Math.min(pageImg.getWidth() - sx, obj.normW * pw * scaleX);
                                int sh = (int) Math.min(pageImg.getHeight() - sy, obj.normH * ph * scaleY);
                                if (sw > 0 && sh > 0) {
                                    javafx.scene.image.PixelReader pr = pageImg.getPixelReader();
                                    javafx.scene.image.WritableImage cropped = new javafx.scene.image.WritableImage(pr, sx, sy, sw, sh);
                                    cc.putImage(cropped);
                                }
                            }
                        } catch (Exception ignored) {}
                    }
                    if (pv.getSelectedText() != null && !pv.getSelectedText().isBlank()) {
                        cc.putString(pv.getSelectedText());
                    } else {
                        cc.putString(obj.title);
                    }
                    javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
                    return;
                }
                if (pv.getSelectedText() != null && !pv.getSelectedText().isBlank()) {
                    javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
                    cc.putString(pv.getSelectedText());
                    javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
                    return;
                }
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(currentPage + 1);
            stripper.setEndPage(currentPage + 1);
            String pageText = stripper.getText(model.getPdDocument());
            if (pageText != null && !pageText.isBlank()) {
                javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
                cc.putString(pageText);
                javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void selectAll() {
        try {
            if (currentPage >= 0 && currentPage < pageViews.size()) {
                PdfPageView pv = pageViews.get(currentPage);
                pv.ensurePageContent();
                if (pv.getPageContent() != null && !pv.getPageContent().getTextLines().isEmpty()) {
                    List<double[]> lineRects = new ArrayList<>();
                    StringBuilder sb = new StringBuilder();
                    for (PdfPageContent.TextLine line : pv.getPageContent().getTextLines()) {
                        lineRects.add(new double[]{ line.normX, line.normY, line.normW, line.normH });
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(line.text);
                    }
                    pv.setSelectedLineRects(lineRects, sb.toString());
                    javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
                    cc.putString(sb.toString());
                    javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
                    return;
                }
            }
            PDFTextStripper stripper = new PDFTextStripper();
            String fullText = stripper.getText(model.getPdDocument());
            javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
            cc.putString(fullText);
            javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void print() {
        javafx.stage.Window owner = (getScene() != null) ? getScene().getWindow() : null;
        PrintPreviewDialog dialog = new PrintPreviewDialog(
                owner,
                model.getPdDocument(),
                renderer,
                userRotation,
                currentPage
        );
        dialog.showAndWait();
    }

    @Override
    public void close() {
        closed = true;
        inFlightThumbnails.clear();
        inFlightPages.clear();
        for (PdfPageView pv : pageViews) {
            pv.unload();
        }
        pageViews.clear();
        for (ImageView iv : thumbnailImageViews) {
            iv.setImage(null);
        }
        thumbnailImageViews.clear();
        renderer.clearCache();
        try {
            model.close();
        } catch (Exception ignored) {
        }
        System.gc();
    }
}