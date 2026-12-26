package application;

/**
 * Plain main class so the packaged app can start with JavaFX on the class path
 * (a main class that extends Application requires JavaFX on the module path).
 */
public final class Launcher {
  private Launcher() {}

  public static void main(String[] args) {
    NoteApplication.main(args);
  }
}
