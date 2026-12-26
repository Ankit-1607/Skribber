package skrib.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkerLaunchTest {

  @Test
  void findsWorkerAtJpackageImageRoot(@TempDir Path image) throws Exception {
    Path app = Files.createDirectories(image.resolve("app"));
    Path exe = Files.createDirectories(image.resolve("skrib-worker")).resolve(WorkerLaunch.EXE_NAME);
    Files.writeString(exe, "");
    assertEquals(exe, WorkerLaunch.findPackagedWorker(app));
  }

  @Test
  void prefersWorkerInsideAppDir(@TempDir Path image) throws Exception {
    Path app = Files.createDirectories(image.resolve("app"));
    Path inner = Files.createDirectories(app.resolve("skrib-worker")).resolve(WorkerLaunch.EXE_NAME);
    Path outer = Files.createDirectories(image.resolve("skrib-worker")).resolve(WorkerLaunch.EXE_NAME);
    Files.writeString(inner, "");
    Files.writeString(outer, "");
    assertEquals(inner, WorkerLaunch.findPackagedWorker(app));
  }

  @Test
  void noPackagedWorker(@TempDir Path image) throws Exception {
    assertNull(WorkerLaunch.findPackagedWorker(Files.createDirectories(image.resolve("app"))));
    assertNull(WorkerLaunch.findPackagedWorker(null));
  }
}
