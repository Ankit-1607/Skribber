package application;

import java.lang.management.ManagementFactory;
import java.util.logging.Level;
import java.util.logging.Logger;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.image.Image;
import javafx.stage.Stage;
import skrib.app.AppContext;
import skrib.app.AppPaths;
import skrib.app.Log;
import skrib.ui.main.ThemeManager;

public class NoteApplication extends Application {
  /** The main window of the running instance (UI tests drive the app through it). */
  public static volatile MainWindow current;
  private static final Logger LOG = Log.get(NoteApplication.class);
  private AppContext context;
  private MainWindow window;

  @Override
  public void start(Stage primaryStage) {
    Thread.setDefaultUncaughtExceptionHandler((t, e) ->
        LOG.log(Level.SEVERE, "uncaught exception on " + t.getName(), e));
    try {
      context = new AppContext(AppPaths.fromEnvironment());

      ThemeManager theme = new ThemeManager();
      theme.initSystemThemeBlocking();
      theme.setPreference(context.settings().theme);
      window = new MainWindow(context, primaryStage, theme);
      current = window;
      Parent root = window.build();
      Scene scene = new Scene(root, 1100, 720);
      theme.style(scene);

      primaryStage.getIcons().add(new Image(getClass().getResource("/images/icon.png").toExternalForm()));
      primaryStage.setTitle("Skrib");
      primaryStage.setScene(scene);
      window.attach(scene);
      primaryStage.setOnCloseRequest(event -> {
        if (!window.confirmExit()) event.consume();
      });
      primaryStage.show();
      long startupMs = System.currentTimeMillis() - ManagementFactory.getRuntimeMXBean().getStartTime();
      LOG.info("startup: main window shown " + startupMs + " ms after JVM start");
    } catch (Exception e) {
      LOG.log(Level.SEVERE, "failed to start", e);
      Alert a = new Alert(Alert.AlertType.ERROR, "Skrib could not start: " + e.getMessage());
      a.showAndWait();
      Platform.exit();
    }
  }

  @Override
  public void stop() {
    if (window != null) window.shutdown();
    if (context != null) context.shutdown();
    LOG.info("Skrib stopped");
    Log.shutdown();
  }

  public static void main(String[] args) {
    launch(args);
  }
}
