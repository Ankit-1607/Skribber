package skrib.actions;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * One user-facing command. The same object backs the menu item, toolbar button, keyboard
 * shortcut, command-palette entry and (if {@link #gestureSafe}) gesture routing, so every way of
 * triggering it behaves identically.
 *
 * @param id          stable identifier, e.g. {@code note.new}
 * @param label       human-readable name shown in menus and the command palette
 * @param category    grouping in the palette and Help (e.g. "Note", "Vault", "View")
 * @param shortcutId  key into {@link skrib.settings.Shortcuts} (null = no configurable shortcut)
 * @param enabled     evaluated on the FX thread before running
 * @param run         the action (FX thread)
 * @param destructive deletes/discards data or converts formats - always needs normal confirmation and
 *                    is NEVER triggered by a gesture
 * @param gestureSafe may be triggered by a gesture (non-destructive, reversible or harmless)
 */
public record AppAction(String id, String label, String category, String shortcutId, BooleanSupplier enabled,
                        Runnable run, boolean destructive, boolean gestureSafe, String description) {

  public AppAction {
    Objects.requireNonNull(id);
    Objects.requireNonNull(label);
    Objects.requireNonNull(run);
    if (category == null) category = "General";
    if (enabled == null) enabled = () -> true;
    if (description == null) description = "";
    if (destructive && gestureSafe) throw new IllegalArgumentException("destructive action cannot be gesture-safe: " + id);
  }

  public static Builder of(String id, String label) {
    return new Builder(id, label);
  }

  public boolean isEnabled() {
    try {
      return enabled.getAsBoolean();
    } catch (RuntimeException e) {
      return false;
    }
  }

  public static final class Builder {
    private final String id;
    private final String label;
    private String category;
    private String shortcutId;
    private BooleanSupplier enabled;
    private boolean destructive;
    private boolean gestureSafe;
    private String description;

    private Builder(String id, String label) {
      this.id = id;
      this.label = label;
    }

    public Builder category(String c) { category = c; return this; }

    public Builder shortcut(String shortcutId) { this.shortcutId = shortcutId; return this; }

    public Builder enabledWhen(BooleanSupplier e) { enabled = e; return this; }

    public Builder destructive() { destructive = true; return this; }

    public Builder gestureSafe() { gestureSafe = true; return this; }

    public Builder description(String d) { description = d; return this; }

    public AppAction run(Runnable r) {
      return new AppAction(id, label, category, shortcutId, enabled, r, destructive, gestureSafe, description);
    }
  }
}
