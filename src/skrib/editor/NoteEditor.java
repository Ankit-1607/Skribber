package skrib.editor;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyBooleanWrapper;
import javafx.beans.property.ReadOnlyIntegerProperty;
import javafx.beans.property.ReadOnlyIntegerWrapper;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.concurrent.Worker;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ColorPicker;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.image.Image;
import javafx.scene.input.Clipboard;
import javafx.scene.input.DragEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.scene.web.WebEngine;
import javafx.scene.web.WebView;
import javafx.stage.FileChooser;
import javax.imageio.ImageIO;

/**
 * Skrib's note editor: a JavaFX WebView hosting a local editor page ({@code editor.html/js/css}).
 *
 * <p>Notes stay in their own format: HTML notes are edited as HTML (unknown but safe markup is
 * preserved), plain-text notes are edited as plain text in a textarea and never interpreted as
 * markup. See docs/EDITOR.md for the security model and limitations.
 *
 * <p>All methods must be called on the JavaFX Application Thread.
 */
public final class NoteEditor extends StackPane {
  public enum Kind { HTML, TEXT }

  private static final Logger LOG = Logger.getLogger(NoteEditor.class.getName());
  private static final Gson GSON = new Gson();
  private static final long MAX_IMAGE_BYTES = 25L * 1024 * 1024;
  private static final Pattern IMG_SRC = Pattern.compile(
      "<img\\b[^>]*?\\bsrc\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", Pattern.CASE_INSENSITIVE);
  public static final String ACTIVE_CONTENT_BANNER =
      "This note contains active content (scripts/embedded objects) that Skrib does not run. Editing would remove it.";

  private final EditorHost host;
  private final WebView view = new WebView();
  private final WebEngine engine = view.getEngine();
  private final String pageUrl;
  private final ReadOnlyBooleanWrapper ready = new ReadOnlyBooleanWrapper(this, "ready", false);
  private final ReadOnlyBooleanWrapper dirty = new ReadOnlyBooleanWrapper(this, "dirty", false);
  private final ReadOnlyIntegerWrapper words = new ReadOnlyIntegerWrapper(this, "wordCount", 0);
  private final ReadOnlyStringWrapper banner = new ReadOnlyStringWrapper(this, "banner", "");
  private final HBox bannerBox = new HBox(8);
  private final Label bannerLabel = new Label();
  private final Button bannerButton = new Button("Edit anyway…");
  private final HBox findBar = new HBox(6);
  private final TextField findField = new TextField();
  private final TextField replaceField = new TextField();
  private final Label findCount = new Label();
  private final HBox replaceBox = new HBox(6);
  private final FlowPane toolbar = new FlowPane(2, 4);
  private final FlowPane formatting = new FlowPane(6, 4);
  private final FormatMenu styleMenu = new FormatMenu("Style", 170);
  private final FormatMenu fontMenu = new FormatMenu("Font", 128);
  private final FormatMenu sizeMenu = new FormatMenu("Size", 128);
  private final Button focusMode = new Button("Focus");

  private boolean pageLoaded;
  private String pageLocation; // the engine's own form of pageUrl, recorded on first successful load
  private Runnable pendingLoad;
  private Kind kind = Kind.HTML;
  private Path noteFile;
  private Path vaultRoot;
  private String original = "";
  private boolean crlf;
  private boolean activeContent;
  private boolean readOnly;
  private boolean acceptingSuggestionWithEnter;
  private boolean dark;
  private boolean focusedWriting;
  private long version;
  private long savedVersion;
  private Runnable onEnableEditingRequested;

  public NoteEditor(EditorHost host) {
    this.host = host;
    getStyleClass().add("note-editor");
    var res = NoteEditor.class.getResource("editor.html");
    if (res == null) throw new IllegalStateException("editor.html missing from resources");
    pageUrl = res.toExternalForm();

    engine.setJavaScriptEnabled(true);
    engine.setOnStatusChanged(e -> onMessage(e.getData()));
    engine.setCreatePopupHandler(f -> null); // no window.open
    engine.setOnAlert(e -> { });
    engine.setConfirmHandler(s -> false);
    engine.setPromptHandler(p -> null);
    engine.getLoadWorker().exceptionProperty().addListener((o, a, ex) -> {
      if (ex != null) LOG.warning("editor page failed to load: " + ex);
    });
    engine.getLoadWorker().stateProperty().addListener((o, a, s) -> {
      if (s == Worker.State.SUCCEEDED && (pageLocation == null || pageLocation.equals(engine.getLocation()))) {
        pageLocation = engine.getLocation();
        pageLoaded = true;
        js("Skrib.setDark(" + dark + ")");
        Runnable r = pendingLoad;
        pendingLoad = null;
        if (r != null) r.run();
      }
    });
    // the page blocks navigation itself; this is the last line of defence
    engine.locationProperty().addListener((o, a, loc) -> {
      if (pageLocation != null && loc != null && !loc.isEmpty() && !loc.equals(pageLocation)) {
        LOG.warning("editor navigation blocked");
        Platform.runLater(this::reloadPage);
      }
    });
    view.setContextMenuEnabled(true);
    view.setMinSize(0, 0);
    view.setPrefSize(100, 100); // small preference: the BorderPane centre gives it all remaining space
    view.setMaxSize(Double.MAX_VALUE, Double.MAX_VALUE);
    view.addEventFilter(KeyEvent.KEY_PRESSED, this::onKeyPressed);
    view.addEventFilter(KeyEvent.KEY_TYPED, e -> {
      // Glass can send a separate typed newline even when the press was consumed.
      if (acceptingSuggestionWithEnter && ("\r".equals(e.getCharacter()) || "\n".equals(e.getCharacter()))) e.consume();
    });
    view.addEventFilter(KeyEvent.KEY_RELEASED, e -> {
      if (e.getCode() == KeyCode.ENTER) acceptingSuggestionWithEnter = false;
    });
    view.focusedProperty().addListener((o, before, focused) -> {
      if (!focused) acceptingSuggestionWithEnter = false;
    });
    addEventHandler(KeyEvent.KEY_PRESSED, e -> {
      // The WebView has already had its turn. At a document boundary it can leave an
      // arrow unhandled; don't let the enclosing TabPane treat that as tab navigation.
      if (e.getTarget() == view && (e.getCode() == KeyCode.RIGHT || e.getCode() == KeyCode.LEFT)) e.consume();
    });
    view.addEventFilter(DragEvent.DRAG_OVER, this::onDragOver);
    view.addEventFilter(DragEvent.DRAG_DROPPED, this::onDragDropped);

    buildToolbar();
    buildBanner();
    buildFindBar();
    HBox viewTools = new HBox(4, button("Find", "Find and replace", () -> showFind(true)), focusMode);
    viewTools.setAlignment(Pos.CENTER_RIGHT);
    BorderPane toolbarRow = new BorderPane(toolbar, null, viewTools, null, null);
    toolbarRow.getStyleClass().add("editor-toolbar");
    toolbarRow.setPadding(new Insets(4, 6, 4, 6));
    VBox top = new VBox(toolbarRow, formatting, bannerBox, findBar);
    BorderPane layout = new BorderPane(view);
    layout.setTop(top);
    getChildren().add(layout);
    engine.load(pageUrl);
  }

  // ------------------------------------------------------------------ public API
  public void load(String content, Kind kind, Path noteFile, Path vaultRoot) {
    String c = content == null ? "" : content;
    this.kind = kind;
    this.noteFile = noteFile;
    this.vaultRoot = vaultRoot;
    this.original = c;
    this.version = 0;
    this.savedVersion = 0;
    this.activeContent = false;
    this.readOnly = false;
    dirty.set(false);
    ready.set(false);
    styleMenu.update("");
    fontMenu.update("");
    sizeMenu.update("");
    setBanner("");
    hideFind();
    Runnable run = () -> {
      String result;
      if (kind == Kind.TEXT) {
        crlf = dominantCrlf(c);
        Map<String, Object> p = Map.of("content", c.replace("\r\n", "\n").replace('\r', '\n'));
        result = (String) js("Skrib.loadText(" + GSON.toJson(p) + ")");
      } else {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("content", c);
        p.put("images", resolveImages(c, noteFile, vaultRoot));
        result = (String) js("Skrib.loadHtml(" + GSON.toJson(p) + ")");
      }
      activeContent = result != null && JsonParser.parseString(result).getAsJsonObject().get("active").getAsBoolean();
      if (activeContent) {
        readOnly = true;
        setBanner(ACTIVE_CONTENT_BANNER);
      }
      updateToolbar();
      ready.set(true);
    };
    if (pageLoaded) run.run();
    else pendingLoad = run;
  }

  public ReadOnlyBooleanProperty readyProperty() { return ready.getReadOnlyProperty(); }

  /**
   * The note content to save. Unedited notes return the exact original string (byte-exact round
   * trip); edited HTML is re-serialised with decorations removed; TEXT keeps the file's dominant
   * line ending.
   */
  public String getContent() {
    if (!ready.get() || version == 0) return original;
    return serialize();
  }

  /** Always serialises from the DOM (tests and diagnostics). */
  String serialize() {
    String s = (String) js("Skrib.serialize()");
    if (s == null) return original;
    return kind == Kind.TEXT && crlf ? s.replace("\n", "\r\n") : s;
  }

  public ReadOnlyBooleanProperty dirtyProperty() { return dirty.getReadOnlyProperty(); }

  public long version() { return version; }

  /** The loaded content came from a recovery draft: it is an unsaved edit of the file on disk. */
  public void markRecovered() {
    version = Math.max(version, 1);
    dirty.set(version != savedVersion);
  }

  public void markSaved(long savedAt) {
    savedVersion = Math.max(savedVersion, savedAt);
    dirty.set(version != savedVersion);
  }

  public ReadOnlyIntegerProperty wordCountProperty() { return words.getReadOnlyProperty(); }

  public void command(EditorCommand cmd) {
    command(cmd, null);
  }

  private void command(EditorCommand cmd, String value) {
    if (!ready.get()) return;
    if (cmd == EditorCommand.LINK) {
      promptLink();
      return;
    }
    if (value == null && (cmd == EditorCommand.TABLE || cmd == EditorCommand.CUSTOM_FONT_SIZE)) {
      promptFormatting(cmd);
      return;
    }
    Object feedback = js("Skrib.cmd(" + GSON.toJson(cmd.name()) + "," + GSON.toJson(value) + ")");
    if (feedback instanceof String message && !message.isBlank()) showError(message);
  }

  public void showFind(boolean replace) {
    findBar.setVisible(true);
    findBar.setManaged(true);
    replaceBox.setVisible(replace && !readOnly);
    replaceBox.setManaged(replace && !readOnly);
    findField.requestFocus();
    findField.selectAll();
    if (!findField.getText().isEmpty()) runFind(0);
  }

  public void setZoom(double z) { view.setZoom(Math.max(0.25, Math.min(5.0, z))); }

  public double getZoom() { return view.getZoom(); }

  public void scrollBy(double px) {
    if (ready.get()) js("Skrib.scrollBy(" + Math.round(px) + ")");
  }

  public double scrollFraction() {
    Object o = ready.get() ? js("Skrib.scrollFraction()") : null;
    return o instanceof Number n ? n.doubleValue() : 0;
  }

  public boolean isAtEnd() {
    return ready.get() && Boolean.TRUE.equals(js("Skrib.atEnd()"));
  }

  public void setDark(boolean dark) {
    this.dark = dark;
    if (pageLoaded) js("Skrib.setDark(" + dark + ")");
  }

  public void insertInternalLink(String target, String display) {
    if (!ready.get() || readOnly || target == null || target.isBlank()) return;
    String raw = "[[" + target.strip() + (display == null || display.isBlank() ? "" : "|" + display.strip()) + "]]";
    js("Skrib.insertInternalLink(" + GSON.toJson(raw) + ")");
  }

  public boolean appendInternalLink(String raw) {
    return ready.get() && !readOnly && Boolean.TRUE.equals(js("Skrib.appendInternalLink(" + GSON.toJson(raw) + ")"));
  }

  public boolean reveal(String kind, String value) {
    return ready.get() && Boolean.TRUE.equals(js("Skrib.reveal(" + GSON.toJson(kind) + "," + GSON.toJson(value) + ")"));
  }

  public boolean isReadOnly() { return readOnly; }

  public ReadOnlyStringProperty bannerProperty() { return banner.getReadOnlyProperty(); }

  public void focusEditor() {
    view.requestFocus();
    if (ready.get()) js("Skrib.focus()");
  }

  // ------------------------------------------------------------------ additional API
  public Kind kind() { return kind; }

  /** True if the loaded note contained scripts/embedded objects (shown read-only until enabled). */
  public boolean hasActiveContent() { return activeContent; }

  /** Host callback for the banner's "Edit anyway…" button (host should back up the note, then call enableEditingDespiteActiveContent). */
  public void setOnEnableEditingRequested(Runnable r) {
    onEnableEditingRequested = r;
    bannerButton.setVisible(r != null);
    bannerButton.setManaged(r != null);
  }

  /** Allow editing a note with active content; saving will drop the (never executed) active content. */
  public void enableEditingDespiteActiveContent() {
    if (!activeContent || !readOnly) return;
    readOnly = false;
    js("Skrib.setEditable(true)");
    updateToolbar();
    setBanner("");
  }

  /** Copy an image file into the vault attachments (via the host) and insert it at the caret. */
  public void insertImageFromFile(Path file) throws IOException {
    String ext = extension(file.getFileName().toString());
    if (!isImageExtension(ext)) throw new IOException("Not a supported image type: " + file.getFileName());
    insertImageBytes(Files.readAllBytes(file), ext);
  }

  /** The WebView (tests, accessibility tooling). */
  public WebView webView() { return view; }

  // ------------------------------------------------------------------ internals
  Object js(String script) {
    if (!pageLoaded) return null;
    return engine.executeScript(script);
  }

  private void reloadPage() {
    pageLoaded = false;
    ready.set(false);
    String content = original;
    Kind k = kind;
    Path n = noteFile;
    Path v = vaultRoot;
    engine.load(pageUrl);
    load(content, k, n, v);
  }

  private void onMessage(String data) {
    if (data == null || !data.startsWith("skrib:")) return;
    JsonObject m;
    try {
      m = JsonParser.parseString(data.substring(6)).getAsJsonObject();
    } catch (RuntimeException e) {
      return;
    }
    switch (m.get("t").getAsString()) {
      case "input" -> {
        version++;
        dirty.set(version != savedVersion);
      }
      case "words" -> words.set(m.get("n").getAsInt());
      case "format" -> {
        if (kind == Kind.HTML) {
          styleMenu.update(m.get("style").getAsString());
          fontMenu.update(m.get("font").getAsString());
          sizeMenu.update(m.get("size").getAsString());
        }
      }
      case "error" -> LOG.warning("editor script error: " + m.get("msg").getAsString() + " (line " + m.get("line").getAsInt() + ")");
      case "link" -> {
        String target = m.get("target").getAsString();
        Platform.runLater(() -> host.openInternalLink(target));
      }
      case "ext" -> {
        String url = m.get("url").getAsString().strip();
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:")) host.openExternalLink(url);
      }
      case "suggest" -> {
        int id = m.get("id").getAsInt();
        String query = m.get("q").getAsString();
        Platform.runLater(() -> {
          if (!ready.get() || !Boolean.TRUE.equals(js("Skrib.wantsSuggestions(" + id + ")"))) return;
          List<String> items;
          try {
            items = host.suggestLinks(query, 12);
          } catch (RuntimeException e) {
            items = List.of();
          }
          js("Skrib.suggestions(" + id + "," + GSON.toJson(items == null ? List.of() : items) + ")");
        });
      }
      case "cmd" -> {
        if ("LINK".equals(m.get("c").getAsString())) Platform.runLater(this::promptLink);
      }
      default -> { }
    }
  }

  private void setBanner(String text) {
    banner.set(text);
    bannerLabel.setText(text);
    boolean show = !text.isEmpty();
    bannerBox.setVisible(show);
    bannerBox.setManaged(show);
  }

  private void onKeyPressed(KeyEvent e) {
    if (acceptingSuggestionWithEnter && e.getCode() == KeyCode.ENTER) {
      e.consume();
      return;
    }
    host.onEditorKey(e);
    if (e.isConsumed()) return;
    if (!e.isControlDown() && !e.isMetaDown() && !e.isAltDown() && !e.isShiftDown()) {
      String key = switch (e.getCode()) {
        case UP -> "ArrowUp";
        case DOWN -> "ArrowDown";
        case ENTER -> "Enter";
        case TAB -> "Tab";
        default -> null;
      };
      if (key != null && suggestionKey(key)) {
        acceptingSuggestionWithEnter = e.getCode() == KeyCode.ENTER;
        e.consume();
        return;
      }
    }
    if (e.getCode() == KeyCode.V && e.isShortcutDown() && !e.isAltDown() && kind == Kind.HTML && !readOnly && pasteImage()) {
      e.consume();
    }
    if (e.getCode() == KeyCode.ESCAPE) {
      if (ready.get() && Boolean.TRUE.equals(js("Skrib.dismissSuggestions()"))) e.consume();
      else if (findBar.isVisible()) {
        hideFind();
        e.consume();
      }
    }
  }

  public boolean hasHighlightedSuggestion() {
    return ready.get() && Boolean.TRUE.equals(js("Skrib.hasHighlightedSuggestion()"));
  }

  public boolean acceptHighlightedSuggestion() {
    return suggestionKey("Enter");
  }

  private boolean suggestionKey(String key) {
    return ready.get() && Boolean.TRUE.equals(js("Skrib.suggestionKey(" + GSON.toJson(key) + ")"));
  }

  /** Clipboard image or image files -> managed attachment. Returns true if handled. */
  private boolean pasteImage() {
    Clipboard cb = Clipboard.getSystemClipboard();
    try {
      if (cb.hasFiles()) {
        boolean any = false;
        for (File f : cb.getFiles()) {
          if (isImageExtension(extension(f.getName()))) {
            insertImageFromFile(f.toPath());
            any = true;
          }
        }
        if (any) return true;
      }
      if (cb.hasImage()) {
        Image img = cb.getImage();
        if (img != null) {
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          ImageIO.write(SwingFXUtils.fromFXImage(img, null), "png", out);
          insertImageBytes(out.toByteArray(), "png");
          return true;
        }
      }
    } catch (IOException | RuntimeException e) {
      LOG.warning("image paste failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
      showError("The image could not be added: " + e.getMessage());
      return true;
    }
    return false;
  }

  private void onDragOver(DragEvent e) {
    if (kind == Kind.HTML && !readOnly && e.getDragboard().hasFiles()
        && e.getDragboard().getFiles().stream().anyMatch(f -> isImageExtension(extension(f.getName())))) {
      e.acceptTransferModes(TransferMode.COPY);
      e.consume();
    }
  }

  private void onDragDropped(DragEvent e) {
    if (kind != Kind.HTML || readOnly || !e.getDragboard().hasFiles()) return;
    boolean ok = false;
    for (File f : e.getDragboard().getFiles()) {
      if (!isImageExtension(extension(f.getName()))) continue;
      try {
        insertImageFromFile(f.toPath());
        ok = true;
      } catch (IOException ex) {
        showError("The image could not be added: " + ex.getMessage());
      }
    }
    e.setDropCompleted(ok);
    e.consume();
  }

  private void insertImageBytes(byte[] data, String ext) throws IOException {
    if (data.length > MAX_IMAGE_BYTES) throw new IOException("Image is larger than 25 MB.");
    String rel = host.storeAttachment(noteFile, vaultRoot, data, ext);
    String dataUri = "data:" + mime(ext) + ";base64," + Base64.getEncoder().encodeToString(data);
    js("Skrib.insertImage(" + GSON.toJson(rel) + "," + GSON.toJson(dataUri) + ")");
  }

  /**
   * Local images referenced by the note, resolved relative to the note's folder and restricted to
   * the vault, as data: URIs keyed by the attribute value. Remote and out-of-vault images are not
   * loaded (shown as placeholders) and are saved unchanged.
   */
  static Map<String, String> resolveImages(String html, Path noteFile, Path vaultRoot) {
    Map<String, String> out = new LinkedHashMap<>();
    if (noteFile == null || vaultRoot == null) return out;
    Matcher m = IMG_SRC.matcher(html);
    Path root = vaultRoot.toAbsolutePath().normalize();
    Path dir = noteFile.toAbsolutePath().normalize().getParent();
    while (m.find()) {
      String raw = m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
      String src = decodeEntities(raw);
      if (out.containsKey(src) || src.isBlank()) continue;
      String lower = src.toLowerCase(Locale.ROOT);
      if (lower.startsWith("data:") || lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("//")) continue;
      try {
        Path p;
        if (lower.startsWith("file:")) {
          p = Paths.get(java.net.URI.create(src));
        } else {
          if (src.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*") && !src.matches("^[a-zA-Z]:[\\\\/].*")) continue; // other schemes
          String decoded = URLDecoder.decode(src.replace("+", "%2B"), StandardCharsets.UTF_8);
          p = dir.resolve(decoded);
        }
        p = p.toAbsolutePath().normalize();
        if (!p.startsWith(root) || !Files.isRegularFile(p) || Files.size(p) > MAX_IMAGE_BYTES) continue;
        String ext = extension(p.getFileName().toString());
        if (!isImageExtension(ext)) continue;
        out.put(src, "data:" + mime(ext) + ";base64," + Base64.getEncoder().encodeToString(Files.readAllBytes(p)));
      } catch (IOException | RuntimeException e) {
        // unreadable or malformed: shown as a placeholder, saved unchanged
      }
    }
    return out;
  }

  private static String decodeEntities(String s) {
    return s.replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");
  }

  static boolean dominantCrlf(String s) {
    int crlf = 0;
    int lf = 0;
    for (int i = 0; i < s.length(); i++) {
      if (s.charAt(i) == '\n') {
        if (i > 0 && s.charAt(i - 1) == '\r') crlf++;
        else lf++;
      }
    }
    return crlf > lf;
  }

  private static String extension(String name) {
    int dot = name.lastIndexOf('.');
    return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
  }

  static boolean isImageExtension(String ext) {
    return switch (ext) {
      case "png", "jpg", "jpeg", "gif", "webp", "bmp" -> true;
      default -> false;
    };
  }

  private static String mime(String ext) {
    return switch (ext) {
      case "jpg", "jpeg" -> "image/jpeg";
      case "gif" -> "image/gif";
      case "webp" -> "image/webp";
      case "bmp" -> "image/bmp";
      default -> "image/png";
    };
  }

  private void promptLink() {
    if (!ready.get() || readOnly) return;
    String previous = (String) js("Skrib.beginLinkEdit()");
    skrib.links.LinkRef ref = skrib.links.LinkParser.parseLiteral("[[" + previous + "]]");
    TextField target = new TextField();
    target.setId("noteLinkTarget");
    target.setPromptText(kind == Kind.HTML ? "Note title, Vault:Title, or web address" : "Note title or Vault:Title");
    TextField display = new TextField();
    display.setId("noteLinkDisplay");
    display.setPromptText("Optional");
    target.textProperty().addListener((o, a, b) -> display.setDisable(isExternalLink(b)));
    if (ref != null) {
      int from = ref.line() == null ? 0 : previous.indexOf('|', 6) + 1;
      int bar = previous.indexOf('|', from);
      target.setText(bar < 0 ? previous : previous.substring(0, bar));
      display.setText(ref.display() == null ? "" : ref.display());
    }
    Dialog<ButtonType> d = new Dialog<>();
    d.setTitle(ref == null ? "Insert link" : "Edit link");
    d.setHeaderText(kind == Kind.HTML ? "Note link or web address" : "Note link");
    Label targetLabel = new Label("Target");
    targetLabel.setLabelFor(target);
    Label displayLabel = new Label("Display text");
    displayLabel.setLabelFor(display);
    Label error = new Label();
    VBox fields = new VBox(6, targetLabel, target, displayLabel, display, error);
    fields.setPrefWidth(390);
    d.getDialogPane().setContent(fields);
    d.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
    if (getScene() != null) d.initOwner(getScene().getWindow());
    d.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(javafx.event.ActionEvent.ACTION, e -> {
      if (!isExternalLink(target.getText()) && skrib.links.LinkParser.parseLiteral(linkLiteral(target.getText(), display.getText())) == null) {
        error.setText("Enter a note title or a complete link target.");
        e.consume();
      }
    });
    d.setOnShown(e -> target.requestFocus());
    String value = "";
    boolean external = false;
    if (d.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) {
      external = isExternalLink(target.getText());
      value = external ? target.getText().strip() : linkLiteral(target.getText(), display.getText());
      if (!external && ref != null && value.equals(ref.raw())) value = "";
    }
    js("Skrib.finishLinkEdit(" + GSON.toJson(value) + "," + external + ")");
    focusEditor();
  }

  private record NumberInput(String id, String label, int initial, int max) {
    int read(TextField field) {
      String value = field.getText().strip();
      if (!value.matches("[0-9]{1,3}")) return 0;
      int number = Integer.parseInt(value);
      return number <= max ? number : 0;
    }
  }

  private void promptFormatting(EditorCommand cmd) {
    if (kind != Kind.HTML || readOnly) return;
    boolean table = cmd == EditorCommand.TABLE;
    focusEditor();
    if (!Boolean.TRUE.equals(js("Skrib.rememberFormattingSelection(" + !table + ")"))) {
      showError("Select the text you want to resize first.");
      return;
    }
    List<NumberInput> inputs = table
        ? List.of(new NumberInput("table-rows", "Rows (including the header)", 3, 100),
            new NumberInput("table-columns", "Columns", 3, 30))
        : List.of(new NumberInput("custom-font-size", "Font size in pixels", 16, 200));
    Dialog<ButtonType> dialog = new Dialog<>();
    dialog.setTitle(table ? "Insert table" : "Custom font size");
    VBox content = new VBox(6);
    List<TextField> fields = new ArrayList<>();
    for (NumberInput input : inputs) {
      TextField field = new TextField(Integer.toString(input.initial()));
      field.setId(input.id());
      Label label = new Label(input.label());
      label.setLabelFor(field);
      content.getChildren().addAll(label, field);
      fields.add(field);
    }
    Label error = new Label();
    content.getChildren().add(error);
    dialog.getDialogPane().setContent(content);
    dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
    if (getScene() != null) dialog.initOwner(getScene().getWindow());
    dialog.getDialogPane().lookupButton(ButtonType.OK).addEventFilter(javafx.event.ActionEvent.ACTION, e -> {
      for (int i = 0; i < inputs.size(); i++) {
        NumberInput input = inputs.get(i);
        if (input.read(fields.get(i)) == 0) {
          error.setText(input.label() + ": enter a whole number from 1 to " + input.max() + ".");
          fields.get(i).requestFocus();
          e.consume();
          break;
        }
      }
    });
    dialog.setOnShown(e -> {
      fields.getFirst().requestFocus();
      fields.getFirst().selectAll();
    });
    boolean confirmed = dialog.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK;
    focusEditor();
    boolean restored = Boolean.TRUE.equals(js("Skrib.restoreFormattingSelection()"));
    if (!confirmed) return;
    if (!restored) {
      showError("The selection is no longer available. Try again in the current note.");
      return;
    }
    String value = Integer.toString(inputs.getFirst().read(fields.getFirst()));
    if (table) value += "x" + inputs.getLast().read(fields.getLast());
    command(cmd, value);
  }

  private boolean isExternalLink(String value) {
    String lower = value.strip().toLowerCase(Locale.ROOT);
    return kind == Kind.HTML && (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("mailto:"));
  }

  private static String linkLiteral(String value, String label) {
    String target = value.strip();
    if (target.startsWith("[[") && target.endsWith("]]")) target = target.substring(2, target.length() - 2);
    int from = target.startsWith("|line=") ? target.indexOf('|', 6) + 1 : 0;
    int bar = target.indexOf('|', from);
    if (bar >= 0 && !label.isBlank()) target = target.substring(0, bar);
    return "[[" + target + (label.isBlank() ? "" : "|" + label.strip()) + "]]";
  }

  private void showError(String msg) {
    javafx.scene.control.Alert a = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.ERROR, msg);
    a.setHeaderText(null);
    if (getScene() != null) a.initOwner(getScene().getWindow());
    a.show();
  }

  // ------------------------------------------------------------------ chrome
  private void buildToolbar() {
    toolbar.setAlignment(Pos.CENTER_LEFT);
    Object[][] buttons = {
        {"B", "Bold (Ctrl+B)", EditorCommand.BOLD}, {"I", "Italic (Ctrl+I)", EditorCommand.ITALIC},
        {"U", "Underline (Ctrl+U)", EditorCommand.UNDERLINE}, {"S", "Strikethrough", EditorCommand.STRIKE}, null,
        {"•", "Bulleted list", EditorCommand.BULLET_LIST}, {"1.", "Numbered list", EditorCommand.NUMBERED_LIST},
        {"☑", "Checklist", EditorCommand.CHECKLIST}, {"`", "Inline code", EditorCommand.INLINE_CODE},
        {"—", "Horizontal line", EditorCommand.HR}, null,
        {"Link", "Insert or edit link (Ctrl+K)", EditorCommand.LINK}, null,
        {"↶", "Undo (Ctrl+Z)", EditorCommand.UNDO}, {"↷", "Redo (Ctrl+Y)", EditorCommand.REDO},
        {"⌫", "Clear formatting", EditorCommand.CLEAR_FORMAT},
    };
    for (Object[] b : buttons) {
      if (b == null) {
        Region sep = new Region();
        sep.getStyleClass().add("editor-separator");
        sep.setMinWidth(8);
        toolbar.getChildren().add(sep);
        continue;
      }
      EditorCommand c = (EditorCommand) b[2];
      toolbar.getChildren().add(button((String) b[0], (String) b[1], () -> command(c)));
    }
    toolbar.getChildren().add(button("Image…", "Insert image from file", this::chooseImage));
    formatting.setId("editor-formatting");
    formatting.getStyleClass().add("editor-toolbar");
    formatting.setPadding(new Insets(0, 6, 4, 6));
    styleMenu.add("Body", "body", EditorCommand.PARAGRAPH, null);
    styleMenu.add("Title (Heading 1)", "h1", EditorCommand.H1, null);
    styleMenu.add("Section (Heading 2)", "h2", EditorCommand.H2, null);
    styleMenu.add("Subheading (Heading 3)", "h3", EditorCommand.H3, null);
    styleMenu.add("Quote", "blockquote", EditorCommand.QUOTE, null);
    styleMenu.add("Code block", "pre", EditorCommand.CODE_BLOCK, null);
    fontMenu.add("Sans serif", "sans-serif", EditorCommand.FONT_FAMILY, "sans-serif");
    fontMenu.add("Serif", "serif", EditorCommand.FONT_FAMILY, "serif");
    fontMenu.add("Monospace", "monospace", EditorCommand.FONT_FAMILY, "monospace");
    for (String font : List.of("Arial", "Georgia", "Verdana")) {
      fontMenu.add(font, font, EditorCommand.FONT_FAMILY, font);
    }
    List<String> sizes = List.of("Very small", "Small", "Normal", "Medium", "Large", "Extra large", "Largest");
    for (int i = 0; i < sizes.size(); i++) {
      String size = Integer.toString(i + 1);
      sizeMenu.add(sizes.get(i), size, EditorCommand.FONT_SIZE, size);
    }
    sizeMenu.getItems().addAll(new SeparatorMenuItem(), item("Custom size...", EditorCommand.CUSTOM_FONT_SIZE));
    formatting.getChildren().addAll(styleMenu, fontMenu, sizeMenu,
        colorControl("Text", EditorCommand.TEXT_COLOR, Color.BLACK),
        colorControl("Highlight", EditorCommand.HIGHLIGHT_COLOR, Color.YELLOW),
        colorControl("Page", EditorCommand.PAGE_COLOR, Color.WHITE),
        menu("Layout", item("Align left", EditorCommand.ALIGN_LEFT), item("Align center", EditorCommand.ALIGN_CENTER),
            item("Align right", EditorCommand.ALIGN_RIGHT), item("Justify", EditorCommand.JUSTIFY),
            item("Increase indent", EditorCommand.INDENT), item("Decrease indent", EditorCommand.OUTDENT),
            item("Single spacing", EditorCommand.LINE_SPACING, "1"), item("1.5 spacing", EditorCommand.LINE_SPACING, "1.5"),
            item("Double spacing", EditorCommand.LINE_SPACING, "2"), item("Superscript", EditorCommand.SUPERSCRIPT),
            item("Subscript", EditorCommand.SUBSCRIPT), item("Reset page color", EditorCommand.PAGE_COLOR, "")),
        menu("Table", item("Insert table", EditorCommand.TABLE), item("Add row above", EditorCommand.TABLE_ROW_ABOVE),
            item("Add row below", EditorCommand.TABLE_ROW_BELOW), item("Add column left", EditorCommand.TABLE_COLUMN_LEFT),
            item("Add column right", EditorCommand.TABLE_COLUMN_RIGHT), item("Delete row", EditorCommand.TABLE_DELETE_ROW),
            item("Delete column", EditorCommand.TABLE_DELETE_COLUMN), item("Delete table", EditorCommand.TABLE_DELETE)));
    focusMode.setId("editor-focus-mode");
    focusMode.getStyleClass().add("editor-button");
    focusMode.setTooltip(new Tooltip("Toggle focus mode"));
    focusMode.setOnAction(e -> {
      focusedWriting = !focusedWriting;
      updateToolbar();
      focusEditor();
    });
    updateToolbar();
  }

  private MenuButton menu(String name, MenuItem... items) {
    MenuButton menu = new MenuButton(name, null, items);
    menu.getStyleClass().add("editor-button");
    menu.setId("editor-" + name.toLowerCase(Locale.ROOT));
    return menu;
  }

  private final class FormatMenu extends MenuButton {
    private final String label;
    private final ToggleGroup choices = new ToggleGroup();
    private String current = "";

    FormatMenu(String label, double width) {
      super(label);
      this.label = label;
      setId("editor-" + label.toLowerCase(Locale.ROOT));
      getStyleClass().add("editor-button");
      setMinWidth(Region.USE_PREF_SIZE);
      setPrefWidth(width);
      setMaxWidth(Region.USE_PREF_SIZE);
      setTooltip(new Tooltip(label));
    }

    void add(String name, String key, EditorCommand cmd, String value) {
      RadioMenuItem choice = new RadioMenuItem(name);
      choice.setUserData(key);
      choice.setToggleGroup(choices);
      choice.setOnAction(e -> {
        update(current);
        command(cmd, value);
        focusEditor();
      });
      getItems().add(choice);
    }

    void update(String value) {
      current = value;
      RadioMenuItem match = null;
      for (MenuItem item : getItems()) {
        if (item instanceof RadioMenuItem choice && value.equalsIgnoreCase((String) choice.getUserData())) {
          match = choice;
          break;
        }
      }
      choices.selectToggle(match);
      String caption = value.isEmpty() ? label : label + ": " + (match == null ? value : match.getText());
      if (!caption.equals(getText())) {
        setText(caption);
        getTooltip().setText(caption);
      }
    }
  }

  private MenuItem item(String name, EditorCommand cmd) {
    return item(name, cmd, null);
  }

  private MenuItem item(String name, EditorCommand cmd, String value) {
    MenuItem item = new MenuItem(name);
    item.setOnAction(e -> {
      command(cmd, value);
      focusEditor();
    });
    return item;
  }

  private HBox colorControl(String label, EditorCommand cmd, Color initial) {
    ColorPicker picker = new ColorPicker(initial);
    picker.setId("editor-" + cmd.name().toLowerCase(Locale.ROOT).replace('_', '-'));
    picker.setAccessibleText(label + " color");
    picker.setTooltip(new Tooltip(label + " color"));
    picker.setStyle("-fx-color-label-visible: false;");
    picker.setOnAction(e -> {
      Color color = picker.getValue();
      if (color == null) return;
      command(cmd, String.format(Locale.ROOT, "#%02x%02x%02x", Math.round(color.getRed() * 255),
          Math.round(color.getGreen() * 255), Math.round(color.getBlue() * 255)));
      focusEditor();
    });
    Label title = new Label(label);
    title.setLabelFor(picker);
    HBox group = new HBox(3, title, picker);
    group.setAlignment(Pos.CENTER_LEFT);
    return group;
  }

  private void updateToolbar() {
    boolean showFormatting = !focusedWriting && kind == Kind.HTML;
    for (FlowPane row : List.of(toolbar, formatting)) {
      row.setVisible(showFormatting);
      row.setManaged(showFormatting);
      row.setDisable(readOnly);
    }
    focusMode.setText(focusedWriting ? "Exit focus" : "Focus");
  }

  private Button button(String text, String tip, Runnable action) {
    Button b = new Button(text);
    b.getStyleClass().add("editor-button");
    b.setMnemonicParsing(false);
    b.setTooltip(new Tooltip(tip));
    b.setAccessibleText(tip);
    b.setOnAction(e -> {
      action.run();
      if (!findBar.isVisible() || !"Find".equals(text)) focusEditor();
    });
    return b;
  }

  private void chooseImage() {
    if (readOnly || kind != Kind.HTML) return;
    FileChooser fc = new FileChooser();
    fc.setTitle("Insert image");
    fc.getExtensionFilters().add(new FileChooser.ExtensionFilter("Images", "*.png", "*.jpg", "*.jpeg", "*.gif", "*.webp", "*.bmp"));
    File f = fc.showOpenDialog(getScene() == null ? null : getScene().getWindow());
    if (f == null) return;
    try {
      insertImageFromFile(f.toPath());
    } catch (IOException e) {
      showError("The image could not be added: " + e.getMessage());
    }
  }

  private void buildBanner() {
    bannerBox.getStyleClass().add("editor-banner");
    bannerBox.setPadding(new Insets(6, 10, 6, 10));
    bannerBox.setAlignment(Pos.CENTER_LEFT);
    bannerLabel.setWrapText(true);
    HBox.setHgrow(bannerLabel, Priority.ALWAYS);
    bannerButton.setOnAction(e -> {
      if (onEnableEditingRequested != null) onEnableEditingRequested.run();
    });
    bannerButton.setVisible(false);
    bannerButton.setManaged(false);
    bannerBox.getChildren().addAll(bannerLabel, bannerButton);
    bannerBox.setVisible(false);
    bannerBox.setManaged(false);
  }

  private void buildFindBar() {
    findBar.getStyleClass().add("editor-findbar");
    findBar.setPadding(new Insets(4, 6, 4, 6));
    findBar.setAlignment(Pos.CENTER_LEFT);
    findField.setPromptText("Find");
    findField.setAccessibleText("Find in note");
    findField.setPrefColumnCount(18);
    replaceField.setPromptText("Replace with");
    replaceField.setAccessibleText("Replace with");
    replaceField.setPrefColumnCount(14);
    findCount.getStyleClass().add("editor-find-count");
    findField.textProperty().addListener((o, a, b) -> runFind(0));
    findField.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ENTER) runFind(e.isShiftDown() ? -1 : 1);
      if (e.getCode() == KeyCode.ESCAPE) hideFind();
    });
    replaceField.setOnKeyPressed(e -> {
      if (e.getCode() == KeyCode.ENTER) replaceCurrent();
      if (e.getCode() == KeyCode.ESCAPE) hideFind();
    });
    Button prev = button("↑", "Previous match (Shift+Enter)", () -> runFind(-1));
    Button next = button("↓", "Next match (Enter)", () -> runFind(1));
    Button rep = button("Replace", "Replace this match", this::replaceCurrent);
    Button all = button("Replace all", "Replace all matches", this::replaceAll);
    Button close = button("✕", "Close (Esc)", this::hideFind);
    for (Button b : List.of(prev, next, rep, all, close)) b.setOnAction(null);
    prev.setOnAction(e -> runFind(-1));
    next.setOnAction(e -> runFind(1));
    rep.setOnAction(e -> replaceCurrent());
    all.setOnAction(e -> replaceAll());
    close.setOnAction(e -> hideFind());
    replaceBox.getChildren().addAll(replaceField, rep, all);
    Region grow = new Region();
    HBox.setHgrow(grow, Priority.ALWAYS);
    findBar.getChildren().addAll(findField, findCount, prev, next, replaceBox, grow, close);
    hideFind();
  }

  private void hideFind() {
    boolean wasVisible = findBar.isVisible();
    findBar.setVisible(false);
    findBar.setManaged(false);
    if (wasVisible && ready.get()) focusEditor();
  }

  /** @return {count, index} of the find state after the operation */
  int[] runFind(int dir) {
    if (!ready.get()) return new int[] {0, 0};
    String q = findField.getText();
    return showCount((String) js("Skrib.find(" + GSON.toJson(q) + "," + dir + ")"));
  }

  int[] replaceCurrent() {
    if (!ready.get() || readOnly) return new int[] {0, 0};
    return showCount((String) js("Skrib.replace(" + GSON.toJson(findField.getText()) + "," + GSON.toJson(replaceField.getText()) + ")"));
  }

  int[] replaceAll() {
    if (!ready.get() || readOnly) return new int[] {0, 0};
    return showCount((String) js("Skrib.replaceAll(" + GSON.toJson(findField.getText()) + "," + GSON.toJson(replaceField.getText()) + ")"));
  }

  private int[] showCount(String json) {
    if (json == null) return new int[] {0, 0};
    JsonObject o = JsonParser.parseString(json).getAsJsonObject();
    int count = o.get("count").getAsInt();
    int index = o.get("index").getAsInt();
    String q = findField.getText();
    if (o.has("replaced")) findCount.setText(o.get("replaced").getAsInt() + " replaced");
    else findCount.setText(q.isEmpty() ? "" : count == 0 ? "No matches" : index + " of " + count);
    return new int[] {count, index};
  }

  // test hooks
  TextField findField() { return findField; }

  TextField replaceField() { return replaceField; }

  Label findCountLabel() { return findCount; }

}
