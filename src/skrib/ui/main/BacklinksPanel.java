package skrib.ui.main;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import skrib.links.LinkIndex;
import skrib.links.LinkRef;
import skrib.links.NoteKey;
import skrib.links.Resolution;

/**
 * Side panel for the current note: notes linking here (backlinks), this note's own links with their
 * status, and its tags. Lists are keyboard-operable (Enter opens) and gesture-addressable (context
 * "Backlinks" uses the same list navigation). Queries are cheap index reads on the FX thread.
 */
public final class BacklinksPanel {

  /** A row: either a note to open, or a link of the current note (possibly unresolved). */
  public record Row(String text, String detail, NoteKey target, LinkRef ref, boolean problem) {
    @Override public String toString() { return text; }
  }

  public interface Actions {
    void openNote(NoteKey key);

    /** Follow a link of the current note (same path as Ctrl+click in the editor, incl. "create?"). */
    void followLink(LinkRef ref);

    void tagSelected(String tag);

    void showProblems();
  }

  private final VBox root = new VBox(6);
  private final Label title = new Label("Backlinks");
  private final Label inHeader = new Label("Linked from");
  private final ListView<Row> incoming = new ListView<>();
  private final Label outHeader = new Label("Links in this note");
  private final ListView<Row> outgoing = new ListView<>();
  private final Label tagHeader = new Label("Tags");
  private final FlowPane tags = new FlowPane(4, 4);
  private final Button problems = new Button();
  private final Actions actions;
  private NoteKey shown;

  public BacklinksPanel(Actions actions) {
    this.actions = actions;
    root.setId("backlinksPanel");
    root.getStyleClass().add("backlinks-panel");
    root.setPadding(new Insets(8));
    root.setMinWidth(200);
    title.getStyleClass().add("sidebar-header");
    for (Label l : new Label[] {inHeader, outHeader, tagHeader}) l.getStyleClass().add("panel-subheader");
    incoming.setId("backlinksList");
    outgoing.setId("outgoingLinksList");
    incoming.setAccessibleText("Notes linking to this note");
    outgoing.setAccessibleText("Links in this note");
    incoming.setPlaceholder(new Label("No other note links here."));
    outgoing.setPlaceholder(new Label("This note has no [[links]]."));
    for (ListView<Row> l : List.of(incoming, outgoing)) {
      l.setCellFactory(v -> new RowCell());
      l.setPrefHeight(160);
      l.setOnMouseClicked(e -> {
        if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() >= 1) activate(l);
      });
      l.setOnKeyPressed(e -> {
        if (e.getCode() == KeyCode.ENTER) {
          activate(l);
          e.consume();
        }
      });
    }
    problems.getStyleClass().add("link-button");
    problems.setOnAction(e -> actions.showProblems());
    problems.setVisible(false);
    problems.managedProperty().bind(problems.visibleProperty());
    VBox.setVgrow(incoming, Priority.ALWAYS);
    VBox.setVgrow(outgoing, Priority.SOMETIMES);
    root.getChildren().addAll(title, inHeader, incoming, outHeader, outgoing, tagHeader, tags, problems);
  }

  public Node node() { return root; }

  public ListView<Row> incomingList() { return incoming; }

  public ListView<Row> outgoingList() { return outgoing; }

  public NoteKey shownNote() { return shown; }

  /** Activate the selected row of the focused list (Enter / click / gesture select). */
  public boolean activateFocused() {
    if (outgoing.isFocused()) return activate(outgoing);
    return activate(incoming);
  }

  /** Move the selection of the focused list (gesture swipe / context navigation). */
  public void moveFocused(int d) {
    ListView<Row> l = outgoing.isFocused() ? outgoing : incoming;
    int n = l.getItems().size();
    if (n == 0) return;
    int i = l.getSelectionModel().getSelectedIndex();
    l.getSelectionModel().select(Math.max(0, Math.min(n - 1, i < 0 ? 0 : i + d)));
    l.scrollTo(Math.max(0, l.getSelectionModel().getSelectedIndex() - 2));
  }

  public boolean contains(Node n) {
    for (Node x = n; x != null; x = x.getParent()) if (x == root) return true;
    return false;
  }

  private boolean activate(ListView<Row> l) {
    Row r = l.getSelectionModel().getSelectedItem();
    if (r == null) return false;
    if (r.ref() != null) actions.followLink(r.ref());
    else if (r.target() != null) actions.openNote(r.target());
    return true;
  }

  /**
   * Show the panel for a note (null: nothing open).
   *
   * @param label   display label for a note (title, plus vault name when it is another vault)
   * @param indexed false while the vault's first index is still running
   */
  public void show(NoteKey note, LinkIndex index, Function<NoteKey, String> label, boolean indexed) {
    shown = note;
    if (note == null) {
      title.setText("Backlinks");
      incoming.getItems().clear();
      outgoing.getItems().clear();
      tags.getChildren().clear();
      problems.setVisible(false);
      return;
    }
    title.setText("Backlinks — " + note.title());
    if (!indexed) {
      incoming.getItems().clear();
      outgoing.getItems().clear();
      incoming.setPlaceholder(new Label("Indexing links…"));
      tags.getChildren().clear();
      problems.setVisible(false);
      return;
    }
    incoming.setPlaceholder(new Label("No other note links here."));
    Map<NoteKey, Integer> sources = new LinkedHashMap<>();
    for (LinkIndex.Link l : index.backlinks(note)) {
      if (!l.from().equals(note)) sources.merge(l.from(), 1, Integer::sum);
    }
    List<Row> in = new ArrayList<>();
    sources.entrySet().stream().sorted(Map.Entry.comparingByKey())
        .forEach(e -> in.add(new Row(label.apply(e.getKey()), e.getValue() > 1 ? e.getValue() + " links" : "", e.getKey(), null, false)));
    keepSelection(incoming, in);
    inHeader.setText("Linked from (" + in.size() + ")");

    List<Row> out = new ArrayList<>();
    for (LinkIndex.Link l : index.outgoing(note)) {
      String shownText = l.ref().raw();
      Row r = switch (l.resolution()) {
        case Resolution.Resolved res -> new Row(shownText, "→ " + label.apply(res.target())
            + (res.alternatives().isEmpty() ? "" : " (" + (res.alternatives().size() + 1) + " notes share this title)"), res.target(), l.ref(), false);
        case Resolution.Ambiguous a -> new Row(shownText, "⚠ ambiguous: " + a.candidates().size() + " notes match", null, l.ref(), true);
        case Resolution.AmbiguousVault a -> new Row(shownText, "⚠ more than one vault is named \"" + a.vaultName() + "\"", null, l.ref(), true);
        case Resolution.Unresolved u -> new Row(shownText, "⚠ no such note (open to create)", null, l.ref(), true);
        case Resolution.VaultNotOpen vno -> new Row(shownText, "vault \"" + vno.vaultName() + "\" is not open", null, l.ref(), false);
      };
      out.add(r);
    }
    keepSelection(outgoing, out);
    outHeader.setText("Links in this note (" + out.size() + ")");

    tags.getChildren().clear();
    List<String> ts = new ArrayList<>(index.tags(note));
    ts.sort(null);
    for (String t : ts) {
      Button b = new Button("#" + t);
      b.getStyleClass().add("tag-chip");
      b.setOnAction(e -> actions.tagSelected(t));
      tags.getChildren().add(b);
    }
    if (ts.isEmpty()) tags.getChildren().add(new Label("No #tags in this note."));

    long broken = index.problems().stream().filter(p -> p.isBroken() && p.from().vaultId().equalsIgnoreCase(note.vaultId())).count();
    problems.setText(broken == 0 ? "" : "⚠ " + broken + " broken link" + (broken == 1 ? "" : "s") + " in this vault…");
    problems.setVisible(broken > 0);
  }

  private static void keepSelection(ListView<Row> l, List<Row> rows) {
    Row sel = l.getSelectionModel().getSelectedItem();
    l.getItems().setAll(rows);
    if (sel != null) {
      for (int i = 0; i < rows.size(); i++) {
        if (rows.get(i).text().equals(sel.text())) {
          l.getSelectionModel().select(i);
          break;
        }
      }
    }
  }

  private static final class RowCell extends ListCell<Row> {
    @Override
    protected void updateItem(Row r, boolean empty) {
      super.updateItem(r, empty);
      getStyleClass().remove("link-problem");
      if (empty || r == null) {
        setText(null);
        setAccessibleText(null);
        return;
      }
      setText(r.detail().isEmpty() ? r.text() : r.text() + "\n   " + r.detail());
      setAccessibleText(r.text() + ". " + r.detail());
      if (r.problem()) getStyleClass().add("link-problem");
    }
  }

  /** Factory for a label function: title, plus "Vault: " when the note is in another vault. */
  public static Function<NoteKey, String> labels(LinkIndex index, NoteKey current) {
    return k -> {
      if (current != null && k.vaultId().equalsIgnoreCase(current.vaultId())) {
        return k.folder().isEmpty() ? k.title() : k.title() + "  (" + k.folder() + ")";
      }
      String vn = index.vault(k.vaultId()).map(LinkIndex.Vault::name).orElse("?");
      return vn + ": " + k.title();
    };
  }

  /** Convenience for tests: a consumer adapter. */
  public static Actions actions(Consumer<NoteKey> open, Consumer<LinkRef> follow, Consumer<String> tag, Runnable problems) {
    return new Actions() {
      @Override public void openNote(NoteKey key) { open.accept(key); }
      @Override public void followLink(LinkRef ref) { follow.accept(ref); }
      @Override public void tagSelected(String t) { tag.accept(t); }
      @Override public void showProblems() { problems.run(); }
    };
  }
}
