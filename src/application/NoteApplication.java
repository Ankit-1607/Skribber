package application;

import java.lang.management.ManagementFactory;
import java.util.logging.Level;
import java.util.logging.Logger;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.image.Image;
import javafx.stage.Stage;
import skrib.app.AppContext;
import skrib.app.AppPaths;
import skrib.app.Log;

public class NoteApplication extends Application {
  private static final Logger LOG = Log.get(NoteApplication.class);
  private AppContext context;
  private Scene1Controller controller;

  @Override
  public void start(Stage primaryStage) {
    Thread.setDefaultUncaughtExceptionHandler((t, e) ->
        LOG.log(Level.SEVERE, "uncaught exception on " + t.getName(), e));
    try {
      context = new AppContext(AppPaths.fromEnvironment());

      FXMLLoader loader = new FXMLLoader(getClass().getResource("scene1.fxml"));
      Parent root = loader.load();
      Scene scene = new Scene(root, 1000, 680);

      primaryStage.getIcons().add(new Image(getClass().getResource("/images/icon.png").toExternalForm()));
      scene.getStylesheets().add(getClass().getResource("/styles/lightmode.css").toExternalForm());

      controller = loader.getController();
      controller.init(context, primaryStage, scene);

      primaryStage.setTitle("Skrib");
      primaryStage.setScene(scene);
      primaryStage.setOnCloseRequest(event -> {
        if (!controller.confirmExit()) event.consume();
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
    if (controller != null) controller.shutdown();
    if (context != null) context.shutdown();
    LOG.info("Skrib stopped");
    Log.shutdown();
  }

  public static void main(String[] args) {
    launch(args);
  }
}
