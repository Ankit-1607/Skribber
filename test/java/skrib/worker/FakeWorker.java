package skrib.worker;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * Stand-in for the Python worker, launched as a separate JVM by WorkerManagerTest.
 * Modes: normal | crash | fatal | silent | hang | badproto | noisy | ignore-shutdown | spawn-child
 */
public final class FakeWorker {
  private static long seq;

  private static synchronized void emit(String type, String extra) {
    seq++;
    System.out.println("{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"" + type + "\",\"seq\":" + seq + ",\"t\":" + System.currentTimeMillis()
        + (extra.isEmpty() ? "" : "," + extra) + "}");
    System.out.flush();
  }

  public static void main(String[] args) throws Exception {
    String mode = args.length > 0 ? args[0] : "normal";
    System.err.println("fake worker starting in mode " + mode);
    if (mode.equals("silent")) {
      Thread.sleep(60_000);
      return;
    }
    if (mode.equals("fatal")) {
      emit("error", "\"code\":\"model_error\",\"message\":\"model missing\",\"fatal\":true");
      System.exit(3);
    }
    if (mode.equals("spawn-child")) {
      new ProcessBuilder(ProcessHandle.current().info().command().orElse("java"), "-cp", System.getProperty("java.class.path"),
          FakeWorker.class.getName(), "silent").start();
    }
    if (mode.equals("noisy")) {
      System.out.println("this is not json");
      System.out.println("{\"proto\":\"other\",\"v\":1,\"type\":\"hello\",\"seq\":1}");
    }
    int version = mode.equals("badproto") ? 99 : 1;
    emit("hello", "\"protocol\":\"skrib-ipc\",\"protocol_version\":" + version + ",\"worker_version\":\"fake\",\"pid\":" + ProcessHandle.current().pid());
    emit("status", "\"state\":\"ready\",\"detail\":\"\"");
    if (mode.equals("noisy")) {
      long dup = seq;
      emit("gesture", "\"gesture\":\"swipe_left\",\"phase\":\"trigger\",\"value\":0,\"confidence\":0.9");
      // duplicate + out-of-order seq must be dropped by the app
      System.out.println("{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":" + (dup + 1)
          + ",\"t\":0,\"gesture\":\"swipe_left\",\"phase\":\"trigger\",\"value\":0,\"confidence\":0.9}");
      System.out.println("{\"proto\":\"skrib-ipc\",\"v\":1,\"type\":\"gesture\",\"seq\":1,\"t\":0,\"gesture\":\"swipe_right\",\"phase\":\"trigger\",\"value\":0,\"confidence\":0.9}");
      System.out.flush();
    } else {
      emit("gesture", "\"gesture\":\"swipe_left\",\"phase\":\"trigger\",\"value\":0,\"confidence\":0.9");
    }
    if (mode.equals("crash")) {
      Thread.sleep(200);
      System.exit(1);
    }
    if (mode.equals("hang")) {
      Thread.sleep(60_000);
      return;
    }
    BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    String line;
    while ((line = in.readLine()) != null) {
      if (line.contains("\"shutdown\"")) {
        if (mode.equals("ignore-shutdown")) continue;
        emit("bye", "\"reason\":\"shutdown\"");
        return;
      }
      if (line.contains("\"ping\"")) emit("pong", "\"id\":1");
    }
    if (mode.equals("ignore-shutdown")) Thread.sleep(60_000);
  }
}
