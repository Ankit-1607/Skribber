package skrib.actions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;
import skrib.app.Log;

/** All application actions, looked up by id. FX-thread confined. */
public final class ActionRegistry {
  private static final Logger LOG = Log.get(ActionRegistry.class);

  /** Where a run request came from (logged; gestures get extra safety checks). */
  public enum Source { MENU, TOOLBAR, SHORTCUT, PALETTE, GESTURE, OTHER }

  private final Map<String, AppAction> actions = new LinkedHashMap<>();

  public AppAction register(AppAction a) {
    if (actions.putIfAbsent(a.id(), a) != null) throw new IllegalArgumentException("duplicate action id: " + a.id());
    return a;
  }

  public Optional<AppAction> get(String id) {
    return Optional.ofNullable(actions.get(id));
  }

  public AppAction require(String id) {
    AppAction a = actions.get(id);
    if (a == null) throw new IllegalArgumentException("unknown action: " + id);
    return a;
  }

  public Collection<AppAction> all() {
    return Collections.unmodifiableCollection(actions.values());
  }

  /**
   * Run an action if it exists and is enabled. Gestures may only run gesture-safe actions; a
   * destructive action is never run from a gesture, whatever the binding says.
   *
   * @return true if the action ran
   */
  public boolean run(String id, Source source) {
    AppAction a = actions.get(id);
    if (a == null) {
      LOG.warning("unknown action " + id);
      return false;
    }
    if (source == Source.GESTURE && (!a.gestureSafe() || a.destructive())) {
      LOG.warning("refused non-gesture-safe action " + id + " from a gesture");
      return false;
    }
    if (!a.isEnabled()) return false;
    a.run().run();
    return true;
  }

  /** Command-palette search: label/category/id, word-prefix and subsequence matching, ranked. */
  public List<AppAction> search(String query, boolean includeDisabled) {
    String q = query == null ? "" : query.strip().toLowerCase(Locale.ROOT);
    List<Scored> scored = new ArrayList<>();
    for (AppAction a : actions.values()) {
      if (!includeDisabled && !a.isEnabled()) continue;
      int s = score(q, a);
      if (s > 0) scored.add(new Scored(a, s));
    }
    scored.sort(Comparator.comparingInt(Scored::score).reversed().thenComparing(x -> x.action().label()));
    return scored.stream().map(Scored::action).toList();
  }

  private record Scored(AppAction action, int score) {}

  static int score(String q, AppAction a) {
    if (q.isEmpty()) return 1;
    String label = a.label().toLowerCase(Locale.ROOT);
    String hay = label + " " + a.category().toLowerCase(Locale.ROOT) + " " + a.id().toLowerCase(Locale.ROOT)
        + " " + a.description().toLowerCase(Locale.ROOT);
    if (label.equals(q)) return 1000;
    if (label.startsWith(q)) return 800;
    for (String w : label.split("[\\s/›()-]+")) {
      if (w.startsWith(q)) return 600;
    }
    if (label.contains(q)) return 400;
    if (hay.contains(q)) return 200;
    // all query words appear somewhere
    String[] words = q.split("\\s+");
    boolean allWords = words.length > 1;
    for (String w : words) allWords &= hay.contains(w);
    if (allWords) return 150;
    // subsequence on the label ("nn" -> "New Note")
    int i = 0;
    for (char c : label.toCharArray()) {
      if (i < q.length() && c == q.charAt(i)) i++;
    }
    return i == q.length() ? 50 : 0;
  }
}
