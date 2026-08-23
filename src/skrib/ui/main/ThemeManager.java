package skrib.ui.main;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Logger;
import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.scene.Scene;
import javafx.stage.Window;
import skrib.app.Log;

/**
 * Applies the light or dark theme to EVERY window (main window, dialogs, popups' owners, help,
 * diagnostics) live, without restart. "system" follows the Windows app theme
 * (HKCU\...\Themes\Personalize\AppsUseLightTheme), re-checked when the main window regains focus.
 * JavaFX 21 has no platform colour-scheme API; native window title bars are not themed.
 */
public final class ThemeManager {
  private static final Logger LOG = Log.get(ThemeManager.class);
  public static final String BASE_CSS = "/styles/skrib.css";
  public static final String LIGHT_CSS = "/styles/theme-light.css";
  public static final String DARK_CSS = "/styles/theme-dark.css";

  private String preference = "system";
  private boolean systemDark;
  private boolean dark;
  private final List<Consumer<Boolean>> listeners = new ArrayList<>();

  public ThemeManager() {
    Window.getWindows().addListener((ListChangeListener<Window>) c -> {
      while (c.next()) {
        for (Window w : c.getAddedSubList()) style(w);
      }
    });
  }

  /** @param pref light | dark | system */
  public void setPreference(String pref) {
    preference = pref == null ? "system" : pref;
    applyAll();
  }

  public String preference() { return preference; }

  public boolean isDark() { return dark; }

  public void addListener(Consumer<Boolean> darkListener) {
    listeners.add(darkListener);
  }

  /** Re-read the OS setting off the FX thread; re-apply if it changed. */
  public void refreshSystemTheme() {
    CompletableFuture.supplyAsync(ThemeManager::readWindowsDark).thenAccept(d -> Platform.runLater(() -> {
      if (d != systemDark) {
        systemDark = d;
        if ("system".equals(preference)) applyAll();
      }
    }));
  }

  /** Synchronous variant for startup (avoids a light flash before a dark system theme applies). */
  public void initSystemThemeBlocking() {
    systemDark = readWindowsDark();
  }

  private void applyAll() {
    boolean d = "dark".equals(preference) || ("system".equals(preference) && systemDark);
    dark = d;
    for (Window w : new ArrayList<>(Window.getWindows())) style(w);
    listeners.forEach(l -> l.accept(d));
  }

  private void style(Window w) {
    if (w.getScene() != null) style(w.getScene());
    w.sceneProperty().addListener((o, a, s) -> {
      if (s != null) style(s);
    });
  }

  public void style(Scene scene) {
    String base = css(BASE_CSS);
    String light = css(LIGHT_CSS);
    String darkCss = css(DARK_CSS);
    var sheets = scene.getStylesheets();
    sheets.removeAll(light, darkCss);
    if (!sheets.contains(base)) sheets.add(0, base);
    sheets.add(dark ? darkCss : light);
    scene.getRoot().getStyleClass().removeAll("theme-light", "theme-dark");
    scene.getRoot().getStyleClass().add(dark ? "theme-dark" : "theme-light");
  }

  private static String css(String res) {
    var url = ThemeManager.class.getResource(res);
    return url == null ? res : url.toExternalForm();
  }

  static boolean readWindowsDark() {
    if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) return false;
    try {
      Process p = new ProcessBuilder("reg", "query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
          "/v", "AppsUseLightTheme").redirectErrorStream(true).start();
      try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        while ((line = r.readLine()) != null) {
          if (line.contains("AppsUseLightTheme")) return line.trim().endsWith("0x0");
        }
      } finally {
        p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
      }
    } catch (Exception e) {
      LOG.fine("system theme unavailable: " + e.getClass().getSimpleName());
    }
    return false;
  }
}
