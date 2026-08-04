package skrib.worker;

import java.io.File;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Resolves how to start the gesture worker - no hard-coded interpreter paths.
 *
 * <p>Resolution order:
 * <ol>
 *   <li>{@code SKRIB_WORKER_EXE} environment variable / {@code -Dskrib.worker.exe} (explicit).</li>
 *   <li>Packaged: {@code <install>/skrib-worker/skrib-worker(.exe)} (or {@code <install>/app/skrib-worker/})
 *       (frozen with PyInstaller; contains its own Python runtime and the hand model).</li>
 *   <li>Development: {@code python -m skrib_worker} in the {@code gesture-worker} folder,
 *       using (a) the interpreter from settings, (b) {@code SKRIB_PYTHON}, (c) the project venv
 *       {@code gesture-worker/.venv}, (d) {@code py -3.12} / {@code python} on PATH.</li>
 * </ol>
 */
public final class WorkerLaunch {
  public static final String EXE_NAME = isWindows() ? "skrib-worker.exe" : "skrib-worker";

  /** A concrete command line plus working directory. */
  public record Spec(List<String> command, Path workDir, String description) {}

  private WorkerLaunch() {}

  public static Optional<Spec> resolve(String settingsPython) {
    String explicit = firstNonBlank(System.getProperty("skrib.worker.exe"), System.getenv("SKRIB_WORKER_EXE"));
    if (explicit != null && Files.isRegularFile(Paths.get(explicit))) {
      Path exe = Paths.get(explicit);
      return Optional.of(new Spec(List.of(exe.toString()), exe.getParent(), "explicit worker " + exe));
    }
    Path packaged = findPackagedWorker(appDirectory());
    if (packaged != null) {
      return Optional.of(new Spec(List.of(packaged.toString()), packaged.getParent(), "packaged worker " + packaged));
    }
    Path workerDir = findWorkerSourceDir();
    if (workerDir == null) return Optional.empty();
    List<String> python = findPython(settingsPython, workerDir);
    if (python.isEmpty()) return Optional.empty();
    List<String> cmd = new ArrayList<>(python);
    cmd.add("-m");
    cmd.add("skrib_worker");
    return Optional.of(new Spec(cmd, workerDir, "development worker (" + String.join(" ", python) + ")"));
  }

  /**
   * Packaged worker next to the jar: {@code <app>/skrib-worker/} or, as jpackage
   * {@code --app-content} lays it out on Windows, {@code <app>/../skrib-worker/}.
   */
  static Path findPackagedWorker(Path appDir) {
    if (appDir == null) return null;
    List<Path> candidates = new ArrayList<>();
    candidates.add(appDir.resolve("skrib-worker").resolve(EXE_NAME));
    if (appDir.getParent() != null) candidates.add(appDir.getParent().resolve("skrib-worker").resolve(EXE_NAME));
    for (Path exe : candidates) {
      if (Files.isRegularFile(exe)) return exe;
    }
    return null;
  }

  /** Directory containing the running application jar (jpackage: {@code <install>/app}). */
  static Path appDirectory() {
    try {
      var src = WorkerLaunch.class.getProtectionDomain().getCodeSource();
      if (src == null) return null;
      Path p = Paths.get(src.getLocation().toURI());
      return Files.isRegularFile(p) ? p.getParent() : null; // only when running from a jar
    } catch (URISyntaxException | SecurityException | IllegalArgumentException e) {
      return null;
    }
  }

  /** Locate gesture-worker/ by walking up from the working directory or the class location. */
  public static Path findWorkerSourceDir() {
    String prop = System.getProperty("skrib.workerDir");
    if (prop != null && isWorkerDir(Paths.get(prop))) return Paths.get(prop).toAbsolutePath();
    List<Path> starts = new ArrayList<>();
    starts.add(Paths.get("").toAbsolutePath());
    try {
      var src = WorkerLaunch.class.getProtectionDomain().getCodeSource();
      if (src != null) starts.add(Paths.get(src.getLocation().toURI()).toAbsolutePath());
    } catch (URISyntaxException | SecurityException | IllegalArgumentException ignored) {
      // fall back to cwd only
    }
    for (Path start : starts) {
      for (Path p = start; p != null; p = p.getParent()) {
        Path candidate = p.resolve("gesture-worker");
        if (isWorkerDir(candidate)) return candidate;
      }
    }
    return null;
  }

  private static boolean isWorkerDir(Path p) {
    return Files.isRegularFile(p.resolve("skrib_worker").resolve("__main__.py"));
  }

  static List<String> findPython(String settingsPython, Path workerDir) {
    String configured = firstNonBlank(settingsPython, System.getenv("SKRIB_PYTHON"));
    if (configured != null) {
      return Files.isRegularFile(Paths.get(configured)) ? List.of(configured) : List.of();
    }
    Path venv = workerDir.resolve(".venv").resolve(isWindows() ? "Scripts/python.exe" : "bin/python");
    if (Files.isRegularFile(venv)) return List.of(venv.toString());
    if (isWindows() && onPath("py.exe")) return List.of("py", "-3.12");
    for (String exe : isWindows() ? new String[] {"python.exe"} : new String[] {"python3", "python"}) {
      if (onPath(exe)) return List.of(exe.replace(".exe", ""));
    }
    return List.of();
  }

  private static boolean onPath(String exe) {
    String path = System.getenv("PATH");
    if (path == null) return false;
    for (String dir : path.split(File.pathSeparator)) {
      if (!dir.isBlank() && Files.isRegularFile(Paths.get(dir.trim(), exe))) return true;
    }
    return false;
  }

  static boolean isWindows() {
    return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
  }

  private static String firstNonBlank(String... values) {
    for (String v : values) if (v != null && !v.isBlank()) return v;
    return null;
  }
}
