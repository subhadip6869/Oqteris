package app.vercel.originsd.oqteris.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

public class AppConfigTest {

    @Test
    public void testAppDataDirectoryResolution() {
        Path appDataDir = AppConfig.getAppDataDirectory();
        assertNotNull(appDataDir);
        assertTrue(Files.exists(appDataDir));
        assertEquals(AppConfig.APP_DIR_NAME, appDataDir.getFileName().toString());
        assertEquals(AppConfig.PUBLISHER, appDataDir.getParent().getFileName().toString());
    }

    @Test
    public void testLinuxAppDataDirectoryExactCase(@TempDir Path tempHome) {
        String originalOs = System.getProperty("os.name");
        String originalHome = System.getProperty("user.home");
        String originalCustomDir = System.getProperty("oqteris.config.dir");
        try {
            System.clearProperty("oqteris.config.dir");
            System.setProperty("os.name", "Linux");
            System.setProperty("user.home", tempHome.toString());

            Path appDataDir = AppConfig.getAppDataDirectory();
            assertEquals("Oqteris", appDataDir.getFileName().toString());
            assertEquals("OriginSD", appDataDir.getParent().getFileName().toString());

            String xdgData = System.getenv("XDG_DATA_HOME");
            if (xdgData == null || xdgData.isBlank()) {
                assertEquals(tempHome.resolve(Path.of(".local", "share", "OriginSD", "Oqteris")), appDataDir);
            }
        } finally {
            if (originalOs != null) System.setProperty("os.name", originalOs);
            if (originalHome != null) System.setProperty("user.home", originalHome);
            if (originalCustomDir != null) System.setProperty("oqteris.config.dir", originalCustomDir);
        }
    }

    @Test
    public void testSettingsPersistence(@TempDir Path tempDir) {
        Path customSettingsPath = tempDir.resolve("test-settings.json");
        UserSettingsService service = new UserSettingsService(customSettingsPath);

        // 1. Initial settings should be created with defaults
        UserSettings settings = service.getSettings();
        assertNotNull(settings);
        assertEquals("SYSTEM", settings.getTheme());
        assertEquals(0, settings.getFontSizeDelta());
        assertTrue(settings.isAutosaveEnabled());
        assertEquals(2, settings.getAutosaveIntervalMinutes());
        assertFalse(settings.isWindowMaximized());
        assertEquals(1200.0, settings.getWindowWidth());
        assertEquals(720.0, settings.getWindowHeight());
        assertTrue(settings.isSidebarOpen());
        assertEquals(0, settings.getSidebarActiveTab());
        assertEquals(SidebarTab.THUMBNAILS, settings.getSidebarTab());
        assertEquals(ViewMode.FIT_WIDTH, settings.getViewMode());
        assertEquals(PageLayoutMode.CONTINUOUS, settings.getPageLayout());
        assertEquals(CursorMode.SELECT, settings.getCursorMode());
        assertTrue(Files.exists(customSettingsPath));

        // 2. Modify settings and persist
        settings.setTheme("DARK");
        settings.setFontSizeDelta(2);
        settings.setDefaultAuthor("Test Author");
        settings.setWindowMaximized(true);
        settings.setWindowWidth(1440);
        settings.setWindowHeight(900);
        settings.setSidebarOpen(false);
        settings.setSidebarTab(SidebarTab.SIGNATURES);
        settings.setViewMode(ViewMode.FIT_PAGE);
        settings.setPageLayout(PageLayoutMode.SINGLE_PAGE);
        settings.setCursorMode(CursorMode.HAND);
        service.save(settings);

        // 3. Reload in a new service instance to verify persistence
        UserSettingsService reloadedService = new UserSettingsService(customSettingsPath);
        UserSettings reloaded = reloadedService.getSettings();
        assertEquals("DARK", reloaded.getTheme());
        assertEquals(2, reloaded.getFontSizeDelta());
        assertEquals("Test Author", reloaded.getDefaultAuthor());
        assertTrue(reloaded.isWindowMaximized());
        assertEquals(1440.0, reloaded.getWindowWidth());
        assertEquals(900.0, reloaded.getWindowHeight());
        assertFalse(reloaded.isSidebarOpen());
        assertEquals(2, reloaded.getSidebarActiveTab());
        assertEquals(SidebarTab.SIGNATURES, reloaded.getSidebarTab());
        assertEquals(ViewMode.FIT_PAGE, reloaded.getViewMode());
        assertEquals(PageLayoutMode.SINGLE_PAGE, reloaded.getPageLayout());
        assertEquals(CursorMode.HAND, reloaded.getCursorMode());

        // 4. Test string overload compatibility and case-insensitivity
        reloaded.setViewMode("actual_size");
        assertEquals(ViewMode.ACTUAL_SIZE, reloaded.getViewMode());
        reloaded.setCursorMode("select");
        assertEquals(CursorMode.SELECT, reloaded.getCursorMode());
        reloaded.setPageLayout("continuous");
        assertEquals(PageLayoutMode.CONTINUOUS, reloaded.getPageLayout());
    }

    @Test
    public void testPublisherIdentityConstants() {
        assertEquals("OriginSD", AppConfig.PUBLISHER);
        assertEquals("Subhadip Dutta", AppConfig.DEVELOPER);
        assertEquals("Bankura, West Bengal, India", AppConfig.LOCATION);
        assertEquals("https://originsd.vercel.app", AppConfig.WEBSITE_URL);
        assertEquals("https://github.com/subhadip6869", AppConfig.GITHUB_PROFILE);
        assertEquals("https://github.com/subhadip6869/Oqteris.git", AppConfig.REPO_URL);
    }
}
