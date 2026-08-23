package skrib.ui;

import application.NoteApplication;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.stage.Stage;
import javax.imageio.ImageIO;
import org.testfx.api.FxToolkit;
import org.testfx.util.WaitForAsyncUtils;

/**
 * Starts the real Skrib application against an isolated temporary app home and vault(s). Never
 * touches %APPDATA%\Skrib or personal notes. Waits on observable conditions, never fixed sleeps.
 */
public final class SkribHarness implements AutoCloseable {
  public final Path home;
  public final Path root;
  private NoteApplication app;
  public Stage stage;

  private SkribHarness(Path root) {
    this.root = root;
    this.home = root.resolve("home");
  }

  /** @param settingsJson full settings.json content, or null for first-run defaults */
  public static SkribHarness start(Path tmp, String settingsJson) throws Exception {
    SkribHarness h = new SkribHarness(tmp);
    Files.createDirectories(h.home);
    if (settingsJson != null) Files.writeString(h.home.resolve("settings.json"), settingsJson, StandardCharsets.UTF_8);
    System.setProperty("skrib.home", h.home.toString());
    h.stage = FxToolkit.registerPrimaryStage();
    h.app = (NoteApplication) FxToolkit.setupApplication(NoteApplication.class);
    waitFor(10, () -> h.stage.isShowing() && h.stage.getScene() != null);
    return h;
  }

  /** Stop the app (like closing the window after confirmExit) and start it again on the same home. */
  public void restart() throws Exception {
    runFx(() -> {
      if (!application.NoteApplication.current.confirmExit()) throw new IllegalStateException("exit cancelled");
    });
    FxToolkit.cleanupApplication(app);
    FxToolkit.cleanupStages();
    System.setProperty("skrib.home", home.toString());
    stage = FxToolkit.registerPrimaryStage();
    app = (NoteApplication) FxToolkit.setupApplication(NoteApplication.class);
    waitFor(10, () -> stage.isShowing() && stage.getScene() != null);
  }

  public application.MainWindow window() {
    return application.NoteApplication.current;
  }

  public org.testfx.api.FxRobot robot() {
    return new org.testfx.api.FxRobot();
  }

  /** Bring the window to the front so robot input reaches it. */
  public void focus() {
    runFx(() -> {
      stage.toFront();
      stage.requestFocus();
    });
  }

  public Path vault(String name) throws IOException {
    return Files.createDirectories(root.resolve(name));
  }

  public static String json(String s) {
    return s.replace('\'', '"');
  }

  public static String path(Path p) {
    return p.toString().replace("\\", "/");
  }

  public Scene scene() {
    return stage.getScene();
  }

  @SuppressWarnings("unchecked")
  public <T extends Node> T lookup(String selector) {
    return (T) scene().lookup(selector);
  }

  public static void waitFor(int seconds, Callable<Boolean> condition) throws Exception {
    WaitForAsyncUtils.waitFor(seconds, TimeUnit.SECONDS, () -> onFx(() -> {
      try {
        return condition.call();
      } catch (Exception e) {
        return false;
      }
    }));
  }

  public static <T> T onFx(Supplier<T> s) {
    if (Platform.isFxApplicationThread()) return s.get();
    CompletableFuture<T> f = new CompletableFuture<>();
    Platform.runLater(() -> {
      try {
        f.complete(s.get());
      } catch (Throwable t) {
        f.completeExceptionally(t);
      }
    });
    try {
      return f.get(20, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  public static void runFx(Runnable r) {
    onFx(() -> {
      r.run();
      return null;
    });
    WaitForAsyncUtils.waitForFxEvents();
  }

  /** Save a PNG of the window into target/ui-shots (visual evidence for layout/themes). */
  public Path screenshot(String name) throws IOException {
    Path dir = Paths.get(System.getProperty("skrib.uiShots", "target/ui-shots"));
    Files.createDirectories(dir);
    Path out = dir.resolve(name + ".png");
    var img = onFx(() -> scene().snapshot(null));
    ImageIO.write(SwingFXUtils.fromFXImage(img, null), "png", out.toFile());
    return out;
  }

  @Override
  public void close() throws Exception {
    if (app != null) FxToolkit.cleanupApplication(app);
    FxToolkit.cleanupStages();
    System.clearProperty("skrib.home");
  }
}
