package skrib.ui.main;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Logger;
import javafx.animation.AnimationTimer;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;
import skrib.actions.ActionRegistry;
import skrib.app.AppPaths;
import skrib.app.Log;
import skrib.gesture.ActionHandler;
import skrib.gesture.GestureAction;
import skrib.gesture.GestureService;
import skrib.settings.Settings;
import skrib.worker.WorkerManager;

/**
 * Bridges the gesture engine to the UI: routes gesture intents to registered actions according to
 * the ACTIVE CONTEXT (the focused part of the window, always shown in the status bar), drives
 * continuous scrolling for that context only, and reports clearly distinct states.
 *
 * <p>Safety: gestures only reach gesture-safe actions through {@link ActionRegistry} (destructive
 * actions are refused there); nothing runs while a modal dialog is open; continuous actions stop on
 * context change, focus loss, pause, hand loss and worker failure.
 */
public final class GestureController implements ActionHandler {
  private static final Logger LOG = Log.get(GestureController.class);

  /** Where gestures act. */
  public enum UiContext {
    EDITOR("Editor"), NOTES("Notes list"), VAULTS("Vaults"), SEARCH("Search results"), BACKLINKS("Backlinks"), GRAPH("Graph"),
    HELP("Help"), NONE("Nothing");

    public final String label;

    UiContext(String label) { this.label = label; }
  }

  /** Context-specific behaviour implemented by the window. */
  public interface Targets {
    UiContext currentContext();

    /** Continuous scroll of the context's main scrollable area (px, positive = down). */
    void scroll(UiContext ctx, double px);

    /** Pan the context's view by pixels (+x right, +y down). Returns false if the context cannot pan. */
    default boolean pan(UiContext ctx, double dxPx, double dyPx) { return false; }
  }

  /** Pixels per hand unit (wrist to middle knuckle) for pinch-and-drag panning. */
  public static final double PAN_PX_PER_HAND_UNIT = 450.0;

  /** What the status bar shows (text is always present - no colour-only signalling). */
  public enum State { OFF, STARTING, UNAVAILABLE, PAUSED, WAITING_FOR_HAND, HAND_TRACKED, RECOGNIZED, DISPATCHED }

  public record View(State state, String text, String detail, UiContext context) {}

  private final GestureService service;
  private final ActionRegistry registry;
  private final Targets targets;
  private final Stage stage;
  private final Map<UiContext, Map<GestureAction, String>> routes = new EnumMap<>(UiContext.class);
  private final PauseTransition transient2s = new PauseTransition(Duration.seconds(1.6));
  private final AnimationTimer scrollTimer;
  private Consumer<View> viewListener = v -> { };
  private UiContext lastContext = UiContext.NONE;
  private String transientText;
  private State transientState;
  private long lastDispatchNanos;
  private String lastDispatchLabel = "";

  public GestureController(AppPaths paths, Settings settings, ActionRegistry registry, Targets targets, Stage stage) {
    this.registry = registry;
    this.targets = targets;
    this.stage = stage;
    this.service = new GestureService(paths, settings, this, Platform::runLater);
    defaultRoutes();
    service.addStatusListener(s -> Platform.runLater(this::publish));
    service.addMessageListener(m -> {
      if ("gesture".equals(m.type()) && "trigger".equals(m.str("phase", ""))) {
        String g = m.str("gesture", "?").replace('_', ' ');
        Platform.runLater(() -> flash(State.RECOGNIZED, "Recognized: " + g));
      }
    });
    transient2s.setOnFinished(e -> {
      transientText = null;
      transientState = null;
      publish();
    });
    scrollTimer = new AnimationTimer() {
      @Override public void handle(long now) {
        frame(now);
      }
    };
    scrollTimer.start();
    stage.focusedProperty().addListener((o, a, focused) -> {
      if (!focused) stopContinuous("window lost focus");
    });
  }

  /** Once per rendered frame: continuous scroll/pan for the active context, plus latency probes. */
  private void frame(long now) {
    var d = service.dispatcher();
    var stats = d.stats();
    long visible = pendingVisible;
    if (visible != 0) {
      pendingVisible = 0;
      stats.recordNanos("app.event_to_frame_ms", visible, now);
    }
    long stopArrival = d.takeScrollStopArrival();
    if (stopArrival != 0) stats.recordNanos("app.scroll_stop_to_frame_ms", stopArrival, now);

    double px = service.scroll().step(now);
    double[] pan = d.pan().drain(now);
    if (px == 0 && pan == null) return;
    UiContext ctx = targets.currentContext();
    if (ctx != lastContext) {
      contextChanged();
      return;
    }
    if (px != 0) {
      targets.scroll(ctx, -px);
      long start = d.takeScrollStartArrival();
      if (start != 0) stats.recordNanos("app.scroll_start_to_frame_ms", start, now);
    }
    if (pan != null) {
      long start = d.takePanStartArrival();
      boolean used = targets.pan(ctx, pan[0] * PAN_PX_PER_HAND_UNIT, pan[1] * PAN_PX_PER_HAND_UNIT);
      if (used && start != 0) stats.recordNanos("app.pan_start_to_frame_ms", start, now);
      if (!used && start != 0) flash(State.RECOGNIZED, "Recognized: pinch and drag — no action in " + ctx.label);
    }
  }

  private volatile long pendingVisible;

  // ------------------------------------------------------------------ routing
  private void defaultRoutes() {
    for (UiContext c : UiContext.values()) routes.put(c, new EnumMap<>(GestureAction.class));
    Map<GestureAction, String> editor = routes.get(UiContext.EDITOR);
    editor.put(GestureAction.NEXT_NOTE, "note.next");
    editor.put(GestureAction.PREV_NOTE, "note.prev");
    editor.put(GestureAction.ZOOM_IN, "view.zoomIn");
    editor.put(GestureAction.ZOOM_OUT, "view.zoomOut");
    editor.put(GestureAction.SCROLL_UP_STEP, "editor.scrollUp");
    editor.put(GestureAction.SCROLL_DOWN_STEP, "editor.scrollDown");
    editor.put(GestureAction.TOGGLE_NOTES_LIST, "view.toggleSidebar");
    editor.put(GestureAction.SAVE_NOTE, "note.save");
    editor.put(GestureAction.NEXT_TAB, "tab.next");
    editor.put(GestureAction.SELECT, "editor.acceptSuggestion");
    for (UiContext c : new UiContext[] {UiContext.NOTES, UiContext.SEARCH, UiContext.VAULTS, UiContext.BACKLINKS, UiContext.GRAPH, UiContext.HELP}) {
      Map<GestureAction, String> m = routes.get(c);
      m.put(GestureAction.NEXT_NOTE, "context.next");
      m.put(GestureAction.PREV_NOTE, "context.prev");
      m.put(GestureAction.TOGGLE_NOTES_LIST, "view.toggleSidebar");
    }
    // Select activates the highlighted item, or accepts an active editor suggestion.
    for (UiContext c : new UiContext[] {UiContext.NOTES, UiContext.SEARCH, UiContext.VAULTS, UiContext.BACKLINKS, UiContext.GRAPH}) {
      routes.get(c).put(GestureAction.SELECT, "context.open");
    }
    routes.get(UiContext.GRAPH).put(GestureAction.ZOOM_IN, "graph.zoomIn");
    routes.get(UiContext.GRAPH).put(GestureAction.ZOOM_OUT, "graph.zoomOut");
    routes.get(UiContext.GRAPH).put(GestureAction.GRAPH_FIT, "graph.reset");
    routes.get(UiContext.GRAPH).put(GestureAction.GRAPH_TOGGLE_MODE, "graph.toggleMode");
    routes.get(UiContext.GRAPH).put(GestureAction.GRAPH_CENTER, "graph.center");
    routes.get(UiContext.GRAPH).put(GestureAction.SELECT, "graph.openAtPointer");
  }

  /** Action id a gesture intent maps to in a context (null = not routed there). */
  public String route(UiContext ctx, GestureAction intent) {
    Map<GestureAction, String> m = routes.get(ctx);
    return m == null ? null : m.get(intent);
  }

  public void setRoute(UiContext ctx, GestureAction intent, String actionId) {
    routes.get(ctx).put(intent, actionId);
  }

  @Override
  public void perform(GestureAction action, String sourceGesture) {
    UiContext ctx = targets.currentContext();
    if (ctx != lastContext) contextChanged();
    String id = route(ctx, action);
    if (id == null) {
      LOG.info("gesture " + sourceGesture + " (" + action + ") not used in context " + ctx);
      flash(State.RECOGNIZED, "Recognized: " + sourceGesture.replace('_', ' ') + " — no action in " + ctx.label);
      return;
    }
    boolean ran = registry.run(id, ActionRegistry.Source.GESTURE);
    String label = registry.get(id).map(a -> a.label()).orElse(id);
    LOG.info("gesture action " + label + " (from " + sourceGesture + ", context " + ctx + ", ran=" + ran + ")");
    if (ran) {
      lastDispatchNanos = System.nanoTime();
      lastDispatchLabel = label;
      flash(State.DISPATCHED, label + " (" + ctx.label + ")");
    } else {
      flash(State.RECOGNIZED, "Recognized: " + sourceGesture.replace('_', ' ') + " — " + label + " not available");
    }
  }

  @Override
  public void performed(GestureAction action, skrib.gesture.GestureEvent event) {
    long now = System.nanoTime();
    if (event.arrivalNanos() > 0) {
      service.dispatcher().stats().recordNanos("app.event_to_action_ms", event.arrivalNanos(), now);
      pendingVisible = event.arrivalNanos();
    }
  }

  /** pause_toggle gesture: same path as F8 / Hands Free › Pause gesture control. */
  @Override
  public void togglePause(String sourceGesture) {
    boolean ran = registry.run("gestures.pause", ActionRegistry.Source.GESTURE);
    LOG.info("gesture pause toggle (from " + sourceGesture + ", ran=" + ran + ")");
  }

  /** Never act while a modal dialog (unsaved-changes prompt, settings, setup...) is open. */
  @Override
  public boolean isBlocked() {
    for (Window w : Window.getWindows()) {
      if (w != stage && w.isShowing() && w instanceof Stage s && s.getModality() != Modality.NONE) return true;
    }
    return !stage.isFocused() && !Boolean.getBoolean("skrib.gestures.allowUnfocused");
  }

  /** Called when keyboard focus moves to another part of the window. */
  public void contextChanged() {
    UiContext now = targets.currentContext();
    if (now != lastContext) {
      stopContinuous("context changed to " + now);
      lastContext = now;
      publish();
    }
  }

  public void stopContinuous(String reason) {
    if (service.scroll().isActive()) LOG.fine("continuous gesture stopped: " + reason);
    service.dispatcher().stopContinuous();
  }

  // ------------------------------------------------------------------ status
  private void flash(State st, String text) {
    lastFeedback = text;
    transientState = st;
    transientText = text;
    transient2s.playFromStart();
    publish();
  }

  public void setViewListener(Consumer<View> l) {
    viewListener = l;
    publish();
  }

  public View view() {
    GestureService.Status st = service.status();
    UiContext ctx = targets.currentContext();
    String detail = st.detail() == null ? "" : st.detail();
    return switch (st.workerState()) {
      case STOPPED -> new View(State.OFF, "Gestures off", "Turn on with Hands Free › Detect Hand Gestures (Ctrl+Shift+G)", ctx);
      case STARTING, RESTARTING -> new View(State.STARTING, st.workerState() == WorkerManager.State.STARTING ? "Gestures starting…" : "Gestures recovering…", detail, ctx);
      case STOPPING -> new View(State.OFF, "Gestures stopping…", detail, ctx);
      case FAILED -> new View(State.UNAVAILABLE, "Gestures unavailable", detail, ctx);
      case RUNNING -> {
        if (st.paused()) yield new View(State.PAUSED, "Gestures paused (F8)", "Paused: no gesture acts until resumed", ctx);
        if (transientText != null) yield new View(transientState, transientText, detail, ctx);
        if (st.handPresent()) yield new View(State.HAND_TRACKED, "Hand tracked → " + ctx.label, "A hand is tracked. Actions happen only when a gesture is recognized.", ctx);
        yield new View(State.WAITING_FOR_HAND, "Ready — show your hand", "No hand is tracked right now", ctx);
      }
    };
  }

  private void publish() {
    viewListener.accept(view());
  }

  /** The most recent transient feedback text (also shown in the status bar while the worker runs). */
  public String lastFeedback() { return lastFeedback; }

  private String lastFeedback = "";

  public long lastDispatchNanos() { return lastDispatchNanos; }

  public String lastDispatchLabel() { return lastDispatchLabel; }

  // ------------------------------------------------------------------ lifecycle
  public GestureService service() { return service; }

  public void close() {
    scrollTimer.stop();
    service.close();
  }
}
