package skrib.ui.main;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.logging.Logger;
import javafx.beans.value.ChangeListener;
import javafx.concurrent.Worker;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.Stage;
import javafx.stage.Window;
import skrib.help.HelpContent;

/**
 * Offline, searchable Help window. Non-modal so it can stay open beside notes (and so it never blocks
 * gestures as a modal dialog would). Content comes from {@link HelpContent}; the page has no network
 * access and its only script is the click/anchor helper below.
 */
public final class HelpWindow {

  private static final Logger LOG = Logger.getLogger(HelpWindow.class.getName());

  /** One row in the left list: a whole topic, or a search hit inside a topic section. */
  public record Entry(HelpContent.Topic topic, String anchor, String label, String detail) {}

  private final Stage stage = new Stage();
  private final Supplier<Map<String, String>> shortcuts;
  private final ThemeManager theme;
  private final TextField search = new TextField();
  private final ListView<Entry> list = new ListView<>();
  private final WebView web = new WebView();
  private final WebEngine engine = web.getEngine();
  private HelpContent content;
  private HelpContent.Topic shown;
  private String pendingAnchor;
  private String highlight = "";

  public HelpWindow(Window owner, ThemeManager theme, Supplier<Map<String, String>> shortcuts) {
    this.theme = theme;
    this.shortcuts = shortcuts;
    stage.initOwner(owner);
    stage.setTitle("Skrib Help");

    search.setPromptText("Search help");
    search.setId("help-search");
    search.textProperty().addListener((o, a, q) -> refreshList());
    search.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
      if (e.getCode() == KeyCode.DOWN && !list.getItems().isEmpty()) {
        list.requestFocus();
        list.getSelectionModel().selectFirst();
        e.consume();
      } else if (e.getCode() == KeyCode.ENTER && !list.getItems().isEmpty()) {
        open(list.getItems().get(0));
        e.consume();
      }
    });
    list.setId("help-topics");
    list.setCellFactory(v -> new ListCell<>() {
      @Override
      protected void updateItem(Entry item, boolean empty) {
        super.updateItem(item, empty);
        if (empty || item == null) {
          setText(null);
          setGraphic(null);
          return;
        }
        if (item.detail() == null) {
          setText(item.label());
          setGraphic(null);
        } else {
          Label title = new Label(item.label());
          title.getStyleClass().add("help-hit-title");
          Label detail = new Label(item.detail());
          detail.getStyleClass().add("help-hit-detail");
          detail.setWrapText(true);
          detail.setMaxWidth(230);
          setText(null);
          setGraphic(new VBox(2, title, detail));
        }
      }
    });
    list.getSelectionModel().selectedItemProperty().addListener((o, a, e) -> {
      if (e != null) open(e);
    });

    web.setId("help-page");
    web.setContextMenuEnabled(false);
    engine.setOnStatusChanged(ev -> {
      String s = ev.getData();
      if (s != null && s.startsWith("help:")) {
        String target = s.substring(5);
        int hash = target.indexOf('#');
        String id = hash < 0 ? target : target.substring(0, hash);
        String anchor = hash < 0 ? "" : target.substring(hash + 1);
        content.topic(id).ifPresent(t -> show(t, anchor));
      }
    });
    engine.getLoadWorker().stateProperty().addListener((ChangeListener<Worker.State>) (o, a, st) -> {
      if (st == Worker.State.SUCCEEDED) afterLoad();
    });

    VBox left = new VBox(8, search, list);
    left.setPadding(new Insets(10));
    left.setMinWidth(220);
    VBox.setVgrow(list, Priority.ALWAYS);
    SplitPane split = new SplitPane(left, web);
    split.setDividerPositions(0.28);
    SplitPane.setResizableWithParent(left, false);
    Scene scene = new Scene(split, 980, 680);
    scene.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
      if (e.getCode() == KeyCode.ESCAPE) {
        if (!search.getText().isEmpty()) search.clear();
        else stage.hide();
        e.consume();
      } else if (e.isShortcutDown() && e.getCode() == KeyCode.F) {
        search.requestFocus();
        search.selectAll();
        e.consume();
      }
    });
    stage.setScene(scene);
    theme.style(scene);
    theme.addListener(d -> {
      if (shown != null) show(shown, "");
    });
  }

  /** Shows the window at a topic (null: keep the current one, or the first topic). */
  public void show(String topicId) {
    try {
      content = HelpContent.load(shortcuts.get()); // reload: shortcuts reflect the current settings
    } catch (IOException e) {
      LOG.warning("help content unavailable: " + e.getMessage());
      content = new HelpContent(List.of(new HelpContent.Topic("missing", "Help unavailable",
          "# Help unavailable\n\nThe help files are missing from this installation. They are also in the `docs` folder of the project.")));
    }
    HelpContent.Topic t = topicId == null ? null : content.topic(topicId).orElse(null);
    if (t == null && shown != null) t = content.topic(shown.id()).orElse(null);
    if (t == null) t = content.topics().get(0);
    refreshList();
    show(t, "");
    stage.show();
    stage.toFront();
    search.requestFocus();
  }

  public Stage stage() { return stage; }

  public HelpContent.Topic shownTopic() { return shown; }

  public ListView<Entry> list() { return list; }

  public TextField searchField() { return search; }

  public WebEngine engine() { return engine; }

  private void refreshList() {
    if (content == null) return;
    String q = search.getText().strip();
    highlight = q;
    if (q.isEmpty()) {
      list.getItems().setAll(content.topics().stream().map(t -> new Entry(t, "", t.title(), null)).toList());
    } else {
      List<HelpContent.Hit> hits = content.search(q);
      if (hits.isEmpty()) {
        list.getItems().clear();
        list.setPlaceholder(new Label("No help topics match \"" + q + "\"."));
      } else {
        list.getItems().setAll(hits.stream().limit(40).map(h -> new Entry(h.section().topic(), h.section().anchor(),
            h.section().topic().title() + (h.section().anchor().isEmpty() ? "" : " › " + h.section().heading()),
            h.snippet())).toList());
      }
    }
  }

  private void open(Entry e) {
    show(e.topic(), e.anchor());
  }

  private void show(HelpContent.Topic t, String anchor) {
    boolean same = shown != null && shown.id().equals(t.id()) && engine.getDocument() != null;
    shown = t;
    pendingAnchor = anchor;
    if (same && !anchor.isEmpty()) {
      afterLoad();
      return;
    }
    engine.loadContent(page(t));
  }

  private void afterLoad() {
    try {
      engine.executeScript("skribHelp.go(" + js(pendingAnchor == null ? "" : pendingAnchor) + "," + js(highlight) + ")");
    } catch (RuntimeException ex) {
      LOG.fine("help page script: " + ex.getClass().getSimpleName());
    }
  }

  private String page(HelpContent.Topic t) {
    boolean dark = theme.isDark();
    String bg = dark ? "#1e2027" : "#ffffff";
    String fg = dark ? "#e6e8ee" : "#1f2328";
    String muted = dark ? "#9aa3b2" : "#57606a";
    String border = dark ? "#3a3f4b" : "#d0d7de";
    String codeBg = dark ? "#2a2e37" : "#f3f4f6";
    String link = dark ? "#6ea2ff" : "#1f5fd1";
    String mark = dark ? "#6b5a12" : "#fff1a8";
    return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">"
        + "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'\">"
        + "<style>body{font-family:'Segoe UI',system-ui,sans-serif;font-size:14px;line-height:1.55;max-width:780px;"
        + "margin:0 auto;padding:18px 28px 60px;background:" + bg + ";color:" + fg + "}"
        + "h1{font-size:24px;margin:6px 0 14px}h2{font-size:18px;margin:26px 0 8px;padding-bottom:4px;border-bottom:1px solid " + border + "}"
        + "h3{font-size:15px;margin:18px 0 6px}code{font-family:Consolas,monospace;background:" + codeBg + ";padding:1px 4px;border-radius:4px}"
        + "pre{background:" + codeBg + ";padding:10px;border-radius:6px;overflow:auto}pre code{padding:0}"
        + "table{border-collapse:collapse;margin:10px 0}th,td{border:1px solid " + border + ";padding:5px 9px;text-align:left;vertical-align:top}"
        + "th{color:" + muted + ";font-weight:600}a{color:" + link + ";text-decoration:none}a:hover{text-decoration:underline}"
        + "mark{background:" + mark + ";color:inherit}li{margin:3px 0}</style></head><body>"
        + HelpContent.toHtml(t.markdown())
        + "<script>" + SCRIPT + "</script></body></html>";
  }

  private static final String SCRIPT = """
      document.addEventListener('click', function (e) {
        var a = e.target.closest ? e.target.closest('a') : null;
        if (!a) return;
        e.preventDefault();
        var h = a.getAttribute('href') || '';
        if (h.indexOf('help:') === 0) { window.status = ''; window.status = h; }
      });
      var skribHelp = {
        go: function (anchor, q) {
          var marks = document.querySelectorAll('mark');
          for (var i = 0; i < marks.length; i++) {
            var m = marks[i]; m.parentNode.replaceChild(document.createTextNode(m.textContent), m); }
          document.body.normalize();
          var first = null;
          var words = (q || '').toLowerCase().split(/\\s+/).filter(function (w) { return w.length > 1; });
          if (words.length) {
            var walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT, null, false);
            var nodes = []; var n;
            while ((n = walker.nextNode())) { if (n.parentNode.nodeName !== 'SCRIPT') nodes.push(n); }
            nodes.forEach(function (node) {
              var text = node.nodeValue, low = text.toLowerCase(), pos = [], i, w;
              for (i = 0; i < words.length; i++) { w = words[i]; var k = low.indexOf(w);
                while (k >= 0) { pos.push([k, k + w.length]); k = low.indexOf(w, k + w.length); } }
              if (!pos.length) return;
              pos.sort(function (a, b) { return a[0] - b[0]; });
              var frag = document.createDocumentFragment(), last = 0;
              pos.forEach(function (p) { if (p[0] < last) return;
                frag.appendChild(document.createTextNode(text.substring(last, p[0])));
                var mk = document.createElement('mark'); mk.textContent = text.substring(p[0], p[1]);
                frag.appendChild(mk); if (!first) first = mk; last = p[1]; });
              frag.appendChild(document.createTextNode(text.substring(last)));
              node.parentNode.replaceChild(frag, node);
            });
          }
          var target = anchor ? document.getElementById(anchor) : null;
          if (target) target.scrollIntoView(true);
          else if (first) first.scrollIntoView(false);
          else window.scrollTo(0, 0);
        }
      };
      """;

  private static String js(String s) {
    StringBuilder b = new StringBuilder("'");
    for (char c : s.toCharArray()) {
      if (c == '\'' || c == '\\') b.append('\\').append(c);
      else if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
      else b.append(c);
    }
    return b.append('\'').toString();
  }
}
