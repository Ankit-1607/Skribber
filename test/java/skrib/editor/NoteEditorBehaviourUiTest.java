package skrib.editor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.input.KeyCode;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testfx.api.FxRobot;

/** Interaction: links, checklists, tables, undo, find/replace, images, layout, dirty state. */
@Tag("ui")
class NoteEditorBehaviourUiTest extends EditorFixture {

  private Point2D screenPointOf(String selector) {
    return onFx(() -> {
      String json = (String) ed.js("(function(){var r=document.querySelector(" + GSON.toJson(selector)
          + ").getBoundingClientRect();return JSON.stringify([r.left+r.width/2,r.top+r.height/2]);})()");
      double[] xy = GSON.fromJson(json, double[].class);
      double z = ed.webView().getZoom();
      return ed.webView().localToScreen(xy[0] * z, xy[1] * z);
    });
  }

  private void dispatchClick(String selector, boolean ctrl, String xExpr) {
    js("(function(){var el=document.querySelector(" + GSON.toJson(selector) + ");var r=el.getBoundingClientRect();"
        + "(el.parentElement.id==='skrib-decorations' ? document.elementFromPoint(r.left+r.width/2,r.top+r.height/2) : el)"
        + ".dispatchEvent(new MouseEvent('click',{bubbles:true,cancelable:true,ctrlKey:" + ctrl + ",clientX:" + xExpr
        + ",clientY:r.top+r.height/2}));})()");
  }

  @Test
  void ctrlClickOnInternalLinkCallsHostWithRealMouse() throws Exception {
    load("<p>Go to [[Alpha|the alpha note]] now</p>", NoteEditor.Kind.HTML);
    runFx(() -> { stage.toFront(); stage.requestFocus(); });
    boolean focused;
    try {
      waitFor(5, () -> stage.isFocused());
      focused = true;
    } catch (java.util.concurrent.TimeoutException e) {
      focused = false;
    }
    org.junit.jupiter.api.Assumptions.assumeTrue(focused,
        "window could not get OS focus (another application/test run holds the foreground); real-mouse check skipped");
    waitFor(5, () -> ed.js("document.querySelector('.skrib-link') !== null").equals(true));
    Point2D p = screenPointOf(".skrib-link");
    FxRobot robot = new FxRobot();
    robot.clickOn(p); // plain click while editing only places the caret
    assertTrue(host.internal.isEmpty());
    // real OS input: under a busy full UI run the first Ctrl+click can be lost, so it is retried once
    for (int attempt = 0; ; attempt++) {
      robot.press(KeyCode.CONTROL).clickOn(p).release(KeyCode.CONTROL);
      try {
        waitFor(3, () -> !host.internal.isEmpty());
        break;
      } catch (java.util.concurrent.TimeoutException e) {
        if (attempt == 1) throw e;
      }
    }
    assertEquals("Alpha|the alpha note", host.internal.get(0));
  }

  @Test
  void ctrlClickOnInternalLinkCallsHost() throws Exception {
    load("<p>Go to [[Alpha|the alpha note]] now and [[Work:Beta]]</p>", NoteEditor.Kind.HTML);
    waitFor(5, () -> ed.js("document.querySelector('.skrib-link') !== null").equals(true));
    dispatchClick(".skrib-link", false, "r.left+r.width/2");
    assertTrue(host.internal.isEmpty(), "plain click while editing only places the caret");
    dispatchClick(".skrib-link", true, "r.left+r.width/2");
    waitFor(5, () -> host.internal.size() == 1);
    assertEquals("Alpha|the alpha note", host.internal.get(0));
    // Ctrl+Enter with the caret inside a link (keyboard alternative)
    js("(function(){var t=document.querySelector('#doc p').firstChild;var r=document.createRange();"
        + "r.setStart(t,t.nodeValue.indexOf('[[Work:')+4);r.collapse(true);var s=getSelection();s.removeAllRanges();s.addRange(r);})()");
    js("document.getElementById('doc').dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',ctrlKey:true,bubbles:true,cancelable:true}))");
    waitFor(5, () -> host.internal.size() == 2);
    assertEquals("Work:Beta", host.internal.get(1));
  }

  @Test
  void externalLinksAreFilteredAndNeverNavigate() throws Exception {
    load("<p><a id=\"w\" href=\"https://example.com/x\">web</a> <a id=\"f\" href=\"file:///C:/Windows/win.ini\">file</a>"
        + " <a id=\"m\" href=\"mailto:a@b.c\">mail</a></p>", NoteEditor.Kind.HTML);
    String page = onFx(() -> ed.webView().getEngine().getLocation());
    dispatchClick("#w", false, "r.left+2");
    dispatchClick("#w", true, "r.left+2");
    dispatchClick("#f", true, "r.left+2");
    dispatchClick("#m", true, "r.left+2");
    waitFor(5, () -> host.external.size() == 2);
    assertEquals(java.util.List.of("https://example.com/x", "mailto:a@b.c"), host.external);
    assertEquals(page, onFx(() -> ed.webView().getEngine().getLocation()));
  }

  @Test
  void autocompleteInsertsLinkFromHostSuggestions() throws Exception {
    load("<p>x</p>", NoteEditor.Kind.HTML);
    js("(function(){var r=document.createRange();r.selectNodeContents(document.querySelector('#doc p'));r.collapse(false);"
        + "var s=getSelection();s.removeAllRanges();s.addRange(r);})()");
    type(" [[Al");
    waitFor(5, () -> Boolean.TRUE.equals(ed.js("Skrib.hasSuggest()")));
    assertEquals("Al", host.queries.get(host.queries.size() - 1));
    js("document.getElementById('doc').dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true,cancelable:true}))");
    js("document.getElementById('doc').dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true,cancelable:true}))");
    String out = serialize();
    assertTrue(out.contains("x [[Alphabet]]"), out);
    assertFalse(out.contains("skrib"), out);
    waitFor(5, () -> host.internal.equals(java.util.List.of("Alphabet")));
  }

  @Test
  void textareaAutocompleteScrollsIgnoresStaleResultsAndReusesClosingBrackets() throws Exception {
    host.titles = java.util.stream.IntStream.range(0, 12).mapToObj(i -> "Alpha " + i).toList();
    load("prefix |Shown]]", NoteEditor.Kind.TEXT);
    runFx(() -> {
      ed.focusEditor();
      ed.js("document.querySelector('#text').setSelectionRange(7,7)");
      ed.js("window.responses = []; window.originalSuggestions = Skrib.suggestions;"
          + "Skrib.suggestions = (id, items) => responses.push([id, items])");
    });
    type("[[A");
    waitFor(5, () -> ((Number) ed.js("responses.length")).intValue() == 1);
    type("l");
    waitFor(5, () -> ((Number) ed.js("responses.length")).intValue() == 2);
    js("originalSuggestions(...responses[0])");
    assertFalse((Boolean) js("Skrib.hasSuggest()"));
    js("originalSuggestions(...responses[1])");
    assertTrue((Boolean) js("Skrib.hasSuggest()"));
    js("for (let i=0; i<10; i++) document.querySelector('#text').dispatchEvent(new KeyboardEvent('keydown',"
        + "{key:'ArrowDown',bubbles:true,cancelable:true}))");
    assertTrue((Boolean) js("(() => {const s=document.querySelector('#suggest'), a=s.querySelector('.active');"
        + "return a.textContent==='Alpha 10' && s.scrollTop>0 && a.getBoundingClientRect().bottom<=s.getBoundingClientRect().bottom;})()"));
    js("document.querySelector('#text').dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true,cancelable:true}))");
    waitFor(5, () -> host.internal.equals(java.util.List.of("Alpha 10|Shown")));
    assertEquals("prefix [[Alpha 10|Shown]]", serialize());
    waitFor(5, () -> Boolean.TRUE.equals(ed.js("!!document.querySelector('.skrib-link')")));
  }

  @Test
  void freshLinksPaintWithoutChangingEditingHistoryAndDoubleClickOpens() throws Exception {
    for (NoteEditor.Kind kind : NoteEditor.Kind.values()) {
      load(kind == NoteEditor.Kind.TEXT ? "start " : "<p>start</p>", kind);
      if (kind == NoteEditor.Kind.TEXT) js("document.querySelector('#text').setSelectionRange(6,6)");
      type("[[Target|Shown]]");
      String snapshot = serialize();
      String caret = kind == NoteEditor.Kind.TEXT ? "document.querySelector('#text').selectionStart" : "getSelection().anchorOffset";
      Object position = js(caret);
      long version = onFx(() -> ed.version());
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("!!document.querySelector('.skrib-link-label')")));
      assertEquals(position, js(caret));
      assertEquals(version, onFx(() -> ed.version()));
      assertEquals(snapshot, serialize());
      runFx(() -> ed.command(EditorCommand.UNDO));
      waitFor(5, () -> !serialize().contains("[[Target"));
      runFx(() -> ed.command(EditorCommand.REDO));
      assertEquals(snapshot, serialize());
      int opens = host.internal.size();
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("!!document.querySelector('.skrib-link-label')")));
      js("(() => {const r=document.querySelector('.skrib-link-label').getBoundingClientRect(),"
          + "x=r.left+r.width/2,y=r.top+r.height/2;"
          + "document.elementFromPoint(x,y).dispatchEvent(new MouseEvent('dblclick',{bubbles:true,clientX:x,clientY:y}));})()");
      waitFor(5, () -> host.internal.size() == opens + 1);
      assertEquals("Target|Shown", host.internal.get(opens));
    }
  }

  @Test
  void noAutocompleteOrDecorationDuringImeComposition() throws Exception {
    load("<p>x</p>", NoteEditor.Kind.HTML);
    js("document.getElementById('doc').dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}))");
    int queries = host.queries.size();
    type("[[Al");
    assertFalse((Boolean) js("Skrib.hasSuggest()"));
    assertEquals(queries, host.queries.size(), "no suggestion requests while composing");
    js("document.getElementById('doc').dispatchEvent(new CompositionEvent('compositionend',{bubbles:true,data:'Al'}))");
    type("p");
    waitFor(5, () -> Boolean.TRUE.equals(ed.js("Skrib.hasSuggest()")));
    assertTrue(serialize().contains("[[Alp"));
  }

  @Test
  void checklistTogglesPersist() throws Exception {
    load("", NoteEditor.Kind.HTML);
    runFx(() -> ed.command(EditorCommand.CHECKLIST));
    type("buy milk");
    long v = onFx(() -> ed.version());
    dispatchClick("#doc ul.checklist > li", false, "r.left+4");
    waitFor(5, () -> ed.version() > v);
    String out = serialize();
    assertTrue(out.contains("<ul class=\"checklist\"><li data-checked=\"true\">buy milk</li></ul>"), out);
    dispatchClick("#doc ul.checklist > li", false, "r.left+4");
    waitFor(5, () -> serialize().contains("data-checked=\"false\""));
  }

  @Test
  void tableHeadingsQuotesCodeAndUndoRedo() throws Exception {
    load("<p>start</p>", NoteEditor.Kind.HTML);
    runFx(() -> ed.command(EditorCommand.TABLE));
    String out = serialize();
    assertEquals(3, out.split("<th>", -1).length - 1, out);
    assertTrue(out.contains("<tbody>"));

    load("<p>title</p>", NoteEditor.Kind.HTML);
    js("(function(){var r=document.createRange();r.selectNodeContents(document.querySelector('#doc p'));"
        + "var s=getSelection();s.removeAllRanges();s.addRange(r);})()");
    runFx(() -> ed.command(EditorCommand.H1));
    assertTrue(serialize().contains("<h1>title</h1>"), serialize());
    runFx(() -> ed.command(EditorCommand.CODE_BLOCK));
    assertTrue(serialize().contains("<pre>title</pre>"), serialize());
    runFx(() -> ed.command(EditorCommand.QUOTE));
    assertTrue(serialize().contains("<blockquote>"), serialize());

    load("<p>abc</p>", NoteEditor.Kind.HTML);
    type("XYZ");
    assertTrue(serialize().contains("XYZ"));
    runFx(() -> ed.command(EditorCommand.UNDO));
    waitFor(5, () -> !serialize().contains("XYZ"));
    runFx(() -> ed.command(EditorCommand.REDO));
    waitFor(5, () -> serialize().contains("XYZ"));
  }

  @Test
  void findAndReplaceCountsAreCaseInsensitiveAndUnicodeSafe() throws Exception {
    load("<p>Apple apple <b>APP</b>LE</p><p>pineapple Ärger ärger</p>", NoteEditor.Kind.HTML);
    runFx(() -> { ed.showFind(true); ed.findField().setText("apple"); });
    int[] r = onFx(() -> ed.runFind(0));
    assertEquals(4, r[0], "matches across formatting boundaries count too");
    assertEquals(1, r[1]);
    assertEquals(2, onFx(() -> ed.runFind(1))[1]);
    assertEquals(1, onFx(() -> ed.runFind(-1))[1]);
    assertEquals("1 of 4", onFx(() -> ed.findCountLabel().getText()));
    runFx(() -> ed.replaceField().setText("pear"));
    int[] after = onFx(() -> ed.replaceCurrent());
    assertEquals(3, after[0]);
    onFx(() -> ed.replaceAll());
    String out = serialize();
    assertFalse(out.toLowerCase().contains("apple"), out);
    assertTrue(out.contains("pear pear"), out);
    runFx(() -> ed.findField().setText("ÄRGER"));
    assertEquals(2, onFx(() -> ed.runFind(0))[0]);

    load("one two\r\nTWO three", NoteEditor.Kind.TEXT);
    runFx(() -> { ed.showFind(true); ed.findField().setText("two"); });
    assertEquals(2, onFx(() -> ed.runFind(0))[0]);
    runFx(() -> ed.replaceField().setText("2"));
    onFx(() -> ed.replaceAll());
    assertEquals("one 2\r\n2 three", onFx(() -> ed.getContent()));
  }

  @Test
  void relativeImagesDisplayAndRemoteImagesAreNotFetched() throws Exception {
    Path att = Files.createDirectories(vault.resolve("attachments"));
    BufferedImage img = new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB);
    ImageIO.write(img, "png", att.resolve("pic one.png").toFile());
    String html = "<p>before</p><img id=\"a\" src=\"../attachments/pic%20one.png\" alt=\"pic\">"
        + "<img id=\"r\" src=\"https://example.com/tracker.png\"><img id=\"o\" src=\"../../outside.png\">";
    Files.write(tmp.resolve("outside.png"), Files.readAllBytes(att.resolve("pic one.png")));
    load(html, NoteEditor.Kind.HTML);
    waitFor(5, () -> ((Number) ed.js("document.getElementById('a').naturalWidth")).intValue() == 4);
    assertEquals("1", js("document.getElementById('r').getAttribute('data-skrib-blocked')"));
    assertEquals("1", js("document.getElementById('o').getAttribute('data-skrib-blocked')"), "outside the vault is not loaded");
    assertEquals(canon(html), canon(serialize()));

    Path png = tmp.resolve("new.png");
    ImageIO.write(new BufferedImage(7, 5, BufferedImage.TYPE_INT_RGB), "png", png.toFile());
    runFx(() -> {
      ed.focusEditor();
      try {
        ed.insertImageFromFile(png);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    });
    waitFor(5, () -> ((Number) ed.js("Array.from(document.querySelectorAll('#doc img')).filter(function(i){return i.naturalWidth===7}).length")).intValue() == 1);
    String out = serialize();
    assertTrue(out.contains("src=\"../attachments/img-1.png\""), out);
    assertFalse(out.contains("data:image"), "stored as a portable relative path, not inline data");
    assertTrue(Files.isRegularFile(vault.resolve("attachments/img-1.png")));
  }

  @Test
  void editorFillsWindowOnResizeAndScrollsToLastLine() throws Exception {
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < 300; i++) b.append("<p>Line ").append(i).append("</p>");
    b.append("<p id=\"last\">THE END</p>");
    load(b.toString(), NoteEditor.Kind.HTML);
    for (double[] size : new double[][] {{900, 600}, {1300, 1000}, {700, 450}}) {
      runFx(() -> { stage.setWidth(size[0]); stage.setHeight(size[1]); });
      waitFor(5, () -> {
        Bounds editor = ed.localToScene(ed.getLayoutBounds());
        Bounds web = ed.webView().localToScene(ed.webView().getLayoutBounds());
        return Math.abs(web.getMaxY() - editor.getMaxY()) < 1 && Math.abs(web.getWidth() - editor.getWidth()) < 1
            && web.getHeight() > editor.getHeight() - 140;
      });
      // the document's viewport matches the WebView (no fixed-height page)
      waitFor(5, () -> Math.abs(((Number) ed.js("window.innerHeight")).doubleValue() * ed.webView().getZoom()
          - ed.webView().getHeight()) < 2);
    }
    runFx(() -> ed.scrollBy(1_000_000));
    waitFor(5, () -> ed.isAtEnd());
    assertTrue((Boolean) js("(function(){var r=document.getElementById('last').getBoundingClientRect();"
        + "return r.top>=0 && r.bottom<=window.innerHeight;})()"));
    js("(function(){var r=document.createRange();r.selectNodeContents(document.getElementById('last'));r.collapse(false);"
        + "var s=getSelection();s.removeAllRanges();s.addRange(r);})()");
    js("document.getElementById('doc').focus()");
    long v = onFx(() -> ed.version());
    js("document.execCommand('insertText', false, ' AND MORE')");
    waitFor(5, () -> ed.version() > v);
    assertTrue(serialize().contains("THE END AND MORE"));
    assertTrue(onFx(() -> ed.scrollFraction()) > 0.9);
  }

  @Test
  void dirtyAndVersionSemantics() throws Exception {
    load("<p>a</p>", NoteEditor.Kind.HTML);
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
    assertEquals(0, (long) onFx(() -> ed.version()));
    type("b");
    long v1 = onFx(() -> ed.version());
    assertTrue(onFx(() -> ed.dirtyProperty().get()));
    runFx(() -> ed.command(EditorCommand.BOLD)); // toolbar commands are edits too (on empty selection may be a no-op)
    type("c");
    long v2 = onFx(() -> ed.version());
    assertTrue(v2 > v1);
    runFx(() -> ed.markSaved(v1)); // a save that started before the last edit
    assertTrue(onFx(() -> ed.dirtyProperty().get()));
    runFx(() -> ed.markSaved(v2));
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
    waitFor(5, () -> ed.wordCountProperty().get() == 1);
    load("<p>x</p>", NoteEditor.Kind.HTML);
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
  }

  @Test
  void darkThemeAndEmojiRenderingEvidence() throws Exception {
    load("<h1>Skrib editor</h1><p>Some <b>bold</b>, <i>italic</i>, <code>code</code> and [[Alpha]].</p>"
        + "<ul class=\"checklist\"><li data-checked=\"true\">done</li><li data-checked=\"false\">todo</li></ul>"
        + "<blockquote>quote</blockquote><table><tr><th>h</th></tr><tr><td>c</td></tr></table>"
        + "<p style=\"font-size:56px\" id=\"emoji\">😀🍎</p><p dir=\"auto\">مرحبا بالعالم</p>", NoteEditor.Kind.HTML);
    Path shots = Paths.get(System.getProperty("skrib.uiShots", "target/ui-shots"));
    Files.createDirectories(shots);
    var light = onFx(() -> ed.snapshot(null, null));
    ImageIO.write(SwingFXUtils.fromFXImage(light, null), "png", shots.resolve("editor-light.png").toFile());
    runFx(() -> ed.setDark(true));
    waitFor(5, () -> Boolean.TRUE.equals(ed.js("document.documentElement.classList.contains('dark')")));
    var dark = onFx(() -> ed.snapshot(null, null));
    ImageIO.write(SwingFXUtils.fromFXImage(dark, null), "png", shots.resolve("editor-dark.png").toFile());
    // measure whether the emoji glyphs are drawn in colour (saturated pixels inside the emoji box)
    runFx(() -> ed.setDark(false));
    String rect = (String) js("JSON.stringify(document.getElementById('emoji').getBoundingClientRect())");
    var r = GSON.fromJson(rect, java.util.Map.class);
    var snap = onFx(() -> ed.webView().snapshot(null, null));
    BufferedImage bi = SwingFXUtils.fromFXImage(snap, null);
    int colourful = 0;
    int dark2 = 0;
    for (int y = (int) (double) (Double) r.get("top"); y < Math.min(bi.getHeight(), (double) (Double) r.get("bottom")); y++) {
      for (int x = (int) (double) (Double) r.get("left"); x < Math.min(bi.getWidth(), (double) (Double) r.get("left") + 200); x++) {
        int rgb = bi.getRGB(x, y);
        int rr = (rgb >> 16) & 255, gg = (rgb >> 8) & 255, bb = rgb & 255;
        int max = Math.max(rr, Math.max(gg, bb)), min = Math.min(rr, Math.min(gg, bb));
        if (max - min > 80) colourful++;
        if (max < 100) dark2++;
      }
    }
    String verdict = "EMOJI_RENDERING colourful_pixels=" + colourful + " dark_pixels=" + dark2;
    System.out.println(verdict);
    Files.writeString(shots.resolve("emoji-rendering.txt"), verdict + System.lineSeparator());
    assertTrue(colourful + dark2 > 0, "emoji glyphs drew something");
  }
}
