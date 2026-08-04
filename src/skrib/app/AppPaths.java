package skrib.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Per-user application directories. Nothing here lives inside the user's note vault, so the
 * vault stays clean and portable.
 *
 * <pre>
 *   Windows : %APPDATA%\Skrib\           (settings.json, logs\, backups\, worker\)
 *   other   : ~/.skrib/
 *   override: -Dskrib.home=DIR or SKRIB_HOME env var (tests, portable installs)
 * </pre>
 */
public final class AppPaths {
  private final Path home;

  public AppPaths(Path home) {
    this.home = home;
  }

  public static AppPaths fromEnvironment() {
    String override = System.getProperty("skrib.home");
    if (override == null || override.isBlank()) override = System.getenv("SKRIB_HOME");
    if (override != null && !override.isBlank()) {
      return new AppPaths(Paths.get(override));
    }
    String appData = System.getenv("APPDATA");
    if (appData != null && !appData.isBlank()) {
      return new AppPaths(Paths.get(appData, AppInfo.NAME));
    }
    return new AppPaths(Paths.get(System.getProperty("user.home"), ".skrib"));
  }

  public Path home() { return home; }
  public Path settingsFile() { return home.resolve("settings.json"); }
  public Path logsDir() { return home.resolve("logs"); }
  public Path backupsDir() { return home.resolve("backups"); }
  public Path workerDir() { return home.resolve("worker"); }

  public void ensureDirectories() throws IOException {
    Files.createDirectories(home);
    Files.createDirectories(logsDir());
    Files.createDirectories(backupsDir());
    Files.createDirectories(workerDir());
  }
}
