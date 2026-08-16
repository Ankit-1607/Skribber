package skrib.app;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.logging.ConsoleHandler;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * Structured logging on java.util.logging (no extra dependency).
 *
 * <p>Every line carries a level, logger name and the session correlation id that is also passed
 * to the gesture worker, so app and worker logs can be joined. Policy: never log note contents,
 * note titles, raw landmarks or secrets; log sizes, counts and states instead.
 */
public final class Log {
  public static final String SESSION_ID = UUID.randomUUID().toString().substring(0, 8);
  private static final DateTimeFormatter TS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneId.systemDefault());
  private static volatile boolean configured;

  private Log() {}

  public static Logger get(Class<?> type) {
    return Logger.getLogger(type.getName());
  }

  static final class LineFormatter extends Formatter {
    @Override
    public String format(LogRecord r) {
      StringBuilder sb = new StringBuilder(160)
          .append(TS.format(r.getInstant())).append(' ')
          .append(r.getLevel().getName()).append(" [")
          .append(shortName(r.getLoggerName())).append("] [session=")
          .append(SESSION_ID).append("] ")
          .append(formatMessage(r));
      if (r.getThrown() != null) {
        Throwable t = r.getThrown();
        sb.append(" | ").append(t.getClass().getName()).append(": ").append(t.getMessage());
        for (StackTraceElement e : t.getStackTrace()) {
          sb.append(System.lineSeparator()).append("    at ").append(e);
        }
      }
      return sb.append(System.lineSeparator()).toString();
    }

    private static String shortName(String n) {
      if (n == null) return "-";
      int i = n.lastIndexOf('.');
      return i >= 0 ? n.substring(i + 1) : n;
    }
  }

  /** Configure console + rotating file logging. Safe to call more than once. */
  public static synchronized void configure(AppPaths paths, int retentionDays) {
    if (configured) return;
    Logger root = Logger.getLogger("");
    for (Handler h : root.getHandlers()) root.removeHandler(h);
    LineFormatter fmt = new LineFormatter();
    ConsoleHandler console = new ConsoleHandler();
    console.setFormatter(fmt);
    console.setLevel(Level.INFO);
    root.addHandler(console);
    try {
      Files.createDirectories(paths.logsDir());
      purgeOldLogs(paths.logsDir(), retentionDays);
      FileHandler file = new FileHandler(paths.logsDir().resolve("skrib-%g.log").toString(), 1_000_000, 5, true);
      file.setFormatter(fmt);
      file.setLevel(Level.INFO);
      file.setEncoding("UTF-8");
      root.addHandler(file);
    } catch (IOException e) {
      root.log(Level.WARNING, "file logging unavailable: " + e.getMessage());
    }
    root.setLevel(Level.INFO);
    configured = true;
  }

  /** Close the log file (releases the file lock) - called when the application stops. */
  public static synchronized void shutdown() {
    Logger root = Logger.getLogger("");
    for (Handler h : root.getHandlers()) {
      if (h instanceof FileHandler) {
        root.removeHandler(h);
        h.close();
      }
    }
    configured = false;
  }

  /** Delete log files older than the configured retention period (privacy control). */
  public static int purgeOldLogs(Path dir, int retentionDays) {
    if (retentionDays <= 0 || !Files.isDirectory(dir)) return 0;
    Instant cutoff = Instant.now().minus(Duration.ofDays(retentionDays));
    int[] deleted = {0};
    try (Stream<Path> files = Files.list(dir)) {
      files.filter(p -> p.getFileName().toString().endsWith(".log")).forEach(p -> {
        try {
          if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff)) {
            Files.deleteIfExists(p);
            deleted[0]++;
          }
        } catch (IOException ignored) {
          // locked by another instance; retry next start
        }
      });
    } catch (IOException ignored) {
      // directory vanished
    }
    return deleted[0];
  }
}
