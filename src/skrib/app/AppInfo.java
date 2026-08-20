package skrib.app;

/** Application identity and version (version comes from the jar manifest when packaged). */
public final class AppInfo {
  public static final String NAME = "Skrib";
  public static final int SETTINGS_SCHEMA_VERSION = 2;

  private AppInfo() {}

  public static String version() {
    String v = AppInfo.class.getPackage() != null ? AppInfo.class.getPackage().getImplementationVersion() : null;
    return v != null ? v : "2.0.0-dev";
  }

  /** True when running from sources (IDE / mvn javafx:run) rather than an installed package. */
  public static boolean isDevMode() {
    return Boolean.getBoolean("skrib.dev") || AppInfo.class.getPackage() == null
        || AppInfo.class.getPackage().getImplementationVersion() == null;
  }
}
