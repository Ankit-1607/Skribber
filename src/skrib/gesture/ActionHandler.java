package skrib.gesture;

/**
 * Extension point: performs application actions. The UI implements this; tests use fakes.
 * {@link #perform} is always invoked on the UI thread (the dispatcher marshals it).
 */
public interface ActionHandler {
  void perform(GestureAction action, String sourceGesture);

  /** True while the UI cannot safely accept gesture actions (e.g. a modal dialog is open). */
  default boolean isBlocked() { return false; }

  /** The pause_toggle gesture: pause when active, resume when paused (UI thread). */
  default void togglePause(String sourceGesture) { }

  /** Timing hook: called on the UI thread right after {@link #perform} for latency measurement. */
  default void performed(GestureAction action, GestureEvent event) { }
}
