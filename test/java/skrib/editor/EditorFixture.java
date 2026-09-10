package skrib.editor;

import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javafx.scene.Scene;
import javafx.stage.Stage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.testfx.api.FxToolkit;

/** Hosts one NoteEditor in a real window against a temporary vault. */
abstract class EditorFixture {
  static final Gson GSON = new Gson();

  @TempDir Path tmp;
  Path vault;
  Path noteFile;
  NoteEditor ed;
  Stage stage;
  final FakeHost host = new FakeHost();

  static final class FakeHost implements EditorHost {
    final List<String> internal = new ArrayList<>();
    final List<String> external = new ArrayList<>();
    final List<String> queries = new ArrayList<>();
    List<String> titles = List.of("Alpha", "Alphabet", "Beta");
    int stored;

    @Override public String storeAttachment(Path note, Path root, byte[] data, String ext) throws IOException {
      Path dir = Files.createDirectories(root.resolve("attachments"));
      Path f = dir.resolve("img-" + (++stored) + "." + ext);
      Files.write(f, data);
      return note.getParent().relativize(f).toString().replace('\\', '/');
    }

    @Override public List<String> suggestLinks(String prefix, int limit) {
      queries.add(prefix);
      return titles.stream().filter(t -> t.toLowerCase().startsWith(prefix.toLowerCase())).limit(limit).toList();
    }

    @Override public void openInternalLink(String raw) { internal.add(raw); }

    @Override public void openExternalLink(String url) { external.add(url); }
  }

  @BeforeEach
  void openWindow() throws Exception {
    vault = Files.createDirectories(tmp.resolve("vault"));
    noteFile = Files.createDirectories(vault.resolve("notes")).resolve("note.html");
    stage = FxToolkit.registerPrimaryStage();
    AtomicReference<NoteEditor> ref = new AtomicReference<>();
    FxToolkit.setupStage(s -> {
      NoteEditor e = new NoteEditor(host);
      ref.set(e);
      s.setScene(new Scene(e, 900, 600));
      s.setWidth(900);
      s.setHeight(600);
      s.show();
      s.toFront();
    });
    ed = ref.get();
  }

  @AfterEach
  void closeWindow() throws Exception {
    FxToolkit.cleanupStages();
  }

  void load(String content, NoteEditor.Kind kind) throws Exception {
    runFx(() -> ed.load(content, kind, noteFile, vault));
    waitFor(15, () -> ed.readyProperty().get());
  }

  Object js(String script) {
    return onFx(() -> ed.js(script));
  }

  String serialize() {
    return onFx(() -> ed.serialize());
  }

  /** Type text at the caret through the editing engine (fires real input events). */
  void type(String s) throws Exception {
    long before = onFx(() -> ed.version());
    runFx(() -> {
      ed.focusEditor();
      ed.js("document.execCommand('insertText', false, " + GSON.toJson(s) + ")");
    });
    waitFor(5, () -> ed.version() > before);
  }

  /** Canonical DOM form (tags, sorted attributes, non-blank text) computed by the browser's own parser. */
  String canon(String html) {
    return (String) js("(function(h){var d=new DOMParser().parseFromString(h,'text/html');"
        + "function c(n){if(n.nodeType===3){var t=n.nodeValue.replace(/\\s+/g,' ');return t.trim()?'#'+t:'';}"
        + "if(n.nodeType!==1)return '';var a=Array.from(n.attributes).map(function(x){return x.name+'='+x.value}).sort().join(',');"
        + "return '<'+n.tagName+'['+a+']'+Array.from(n.childNodes).map(c).join('')+'>';}"
        + "return c(d.documentElement);})(" + GSON.toJson(html) + ")");
  }
}
