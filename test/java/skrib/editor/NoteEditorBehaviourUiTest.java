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
import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.event.ActionEvent;
import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ColorPicker;
import javafx.scene.control.DialogPane;
import javafx.scene.control.MenuButton;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.paint.Color;
import javafx.stage.Window;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.testfx.api.FxRobot;

/** Interaction: links, checklists, tables, undo, find/replace, images, layout, dirty state. */
@Tag("ui")
class NoteEditorBehaviourUiTest extends EditorFixture {

  private void chooseFormat(String menu, String item) {
    runFx(() -> fireFormatItem(menu, item));
  }

  private void fireFormatItem(String menu, String item) {
    ((MenuButton) ed.lookup("#editor-" + menu)).getItems().stream()
        .filter(option -> item.equals(option.getText())).findFirst().orElseThrow().fire();
  }

  private boolean showsFormat(String menu, String value, boolean selected) {
    MenuButton button = (MenuButton) ed.lookup("#editor-" + menu);
    String caption = button.getText();
    return caption.endsWith(": " + value) && button.getItems().stream()
        .filter(RadioMenuItem.class::isInstance)
        .filter(item -> ((RadioMenuItem) item).isSelected())
        .map(item -> item.getText()).toList().equals(selected ? java.util.List.of(value) : java.util.List.of());
  }

  private DialogPane numberDialog(String fieldId) {
    return Window.getWindows().stream().filter(Window::isShowing).map(w -> w.getScene().getRoot())
        .filter(DialogPane.class::isInstance).map(DialogPane.class::cast)
        .filter(pane -> pane.lookup("#" + fieldId) != null).findFirst().orElse(null);
  }

  private void chooseColor(String control, Color color) {
    runFx(() -> {
      ColorPicker picker = (ColorPicker) ed.lookup("#editor-" + control);
      picker.setValue(color);
      picker.fireEvent(new ActionEvent());
    });
  }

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
    assertTrue(onFx(() -> host.internal.isEmpty()), "Enter inserts without opening the note");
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
  void closingLineLinkShowsOnlyBlueLabelAndClickRestoresRawSyntax() throws Exception {
    String raw = "[[|line=2|New Skrib2|label=line test]]";
    for (NoteEditor.Kind kind : NoteEditor.Kind.values()) {
      load("", kind);
      type("Giant bioluminescent " + raw.substring(0, raw.length() - 2));
      assertFalse(Boolean.TRUE.equals(js("!!document.querySelector('.skrib-compact-label')")));
      type("]]");
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("!!document.querySelector('.skrib-compact-label')")));
      type(" orchids opened their petals");
      String snapshot = serialize();
      long version = onFx(() -> ed.version());
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("!document.querySelector('#skrib-preview').hidden")));
      assertEquals("Giant bioluminescent line test orchids opened their petals",
          js("document.querySelector('#skrib-preview').innerText.replace(/\\u200b/g,'').trim()"));
      assertTrue(Boolean.TRUE.equals(js("(() => {const s=getComputedStyle(document.querySelector('.skrib-compact-label'));"
          + "return s.color==='rgb(10, 88, 202)' && s.textDecorationLine==='underline'})()")));
      new FxRobot().clickOn(screenPointOf(".skrib-link-label"));
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("document.querySelector('#skrib-preview').hidden")));
      assertTrue(snapshot.contains(raw));
      assertEquals(snapshot, serialize());
      assertEquals(version, onFx(() -> ed.version()));
      assertTrue(host.internal.isEmpty());
      load(kind == NoteEditor.Kind.TEXT ? raw : "<p>" + raw + "</p>", kind);
      runFx(() -> {
        ed.focusEditor();
        ed.js(kind == NoteEditor.Kind.TEXT ? "document.querySelector('#text').setSelectionRange(0,0)"
            : "getSelection().collapse(document.querySelector('#doc p').firstChild,0)");
      });
      waitFor(5, () -> "line test".equals(ed.js(
          "document.querySelector('#skrib-preview').innerText.replace(/\\u200b/g,'').trim()")));
    }
  }

  @Test
  void lineLinkSuggestionsRespondToJavaFxArrowsAndKeepLineAndLabel() throws Exception {
    host.titles = java.util.stream.IntStream.range(0, 12).mapToObj(i -> "Alpha " + i).toList();
    for (NoteEditor.Kind kind : NoteEditor.Kind.values()) {
      load(kind == NoteEditor.Kind.TEXT ? "|Shown]]" : "<p>|Shown]]</p>", kind);
      runFx(() -> {
        ed.focusEditor();
        ed.js(kind == NoteEditor.Kind.TEXT ? "document.querySelector('#text').setSelectionRange(0,0)"
            : "getSelection().collapse(document.querySelector('#doc p').firstChild,0)");
      });
      type("[[|line=2");
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("Skrib.hasSuggest()")));
      assertEquals("", host.queries.get(host.queries.size() - 1));
      type("|Al");
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("Skrib.hasSuggest()")));
      assertEquals("Al", host.queries.get(host.queries.size() - 1));
      runFx(() -> {
        for (int i = 0; i < 10; i++) fireEditorKey(KeyCode.DOWN);
      });
      assertTrue(Boolean.TRUE.equals(js("(() => {const s=document.querySelector('#suggest'), a=s.querySelector('.active');"
          + "return a.textContent==='Alpha 10' && s.scrollTop>0 && a.getBoundingClientRect().bottom<=s.getBoundingClientRect().bottom;})()")));
      runFx(() -> fireEditorKey(KeyCode.UP));
      FxRobot robot = new FxRobot();
      robot.press(KeyCode.ENTER);
      runFx(this::fireTypedNewline);
      robot.release(KeyCode.ENTER);
      assertEquals(kind == NoteEditor.Kind.TEXT ? "[[|line=2|Alpha 9|Shown]]"
          : "<p>[[|line=2|Alpha 9|Shown]]</p>", serialize());
      assertTrue(onFx(() -> host.internal.isEmpty()), "completing a line link stays in the source note");
      String completed = serialize();
      robot.press(KeyCode.ENTER);
      runFx(this::fireTypedNewline);
      robot.release(KeyCode.ENTER);
      assertFalse(completed.equals(serialize()), "the next Enter behaves normally in " + kind);
    }
  }

  @Test
  void gutterUsesTheSameLogicalLinesAsNavigationAndScrollsWithTheNote() throws Exception {
    String wrapped = "many words ".repeat(600);
    String numbers = "Array.from(document.querySelectorAll('.skrib-line-number'), n => n.textContent).join(',')";
    for (NoteEditor.Kind kind : NoteEditor.Kind.values()) {
      load(kind == NoteEditor.Kind.TEXT ? wrapped + "\n\nLast"
          : "<p>" + wrapped + "</p><p><br></p><p>Last</p>", kind);
      waitFor(5, () -> "1".equals(ed.js(numbers)));
      String snapshot = serialize();
      assertTrue(onFx(() -> ed.reveal("line", "2")));
      waitFor(5, () -> Boolean.TRUE.equals(ed.js("""
          (() => {
            const [blank, last] = [...document.querySelectorAll('.skrib-line-number')]
              .map(n => n.getBoundingClientRect());
            const mark = document.querySelector('.skrib-reveal')?.getBoundingClientRect();
            return mark && blank && last && blank.top > 0 && last.bottom <= innerHeight
              && blank.right < mark.left && Math.abs(blank.top - mark.top) <= 1;
          })()
          """)));
      assertEquals("2,3", js(numbers));
      assertEquals(snapshot, serialize());
      assertFalse(onFx(() -> ed.dirtyProperty().get()));
      runFx(() -> {
        ed.focusEditor();
        ed.js(kind == NoteEditor.Kind.TEXT
            ? "const t = document.querySelector('#text'); t.setSelectionRange(t.value.length, t.value.length)"
            : "const end = document.querySelector('#doc p:last-child').firstChild; getSelection().collapse(end,end.length)");
      });
      type("\nAnother line");
      assertTrue(onFx(() -> ed.reveal("line", "4")));
      waitFor(5, () -> "4".equals(ed.js("document.querySelector('.skrib-line-number:last-child')?.textContent")));
    }
  }

  @Test
  void largeTextNotePaintsOnlyVisibleNumbersAndKeepsLineLinkLabelsInteractive() throws Exception {
    String row = "Installer output ".repeat(5) + "\n";
    int last = 58_468;
    String label = "[[|line=2|Target|label=line test]]";
    load("", NoteEditor.Kind.TEXT);
    js("""
        window.rangeMeasurements = 0;
        const getRects = Range.prototype.getClientRects;
        Range.prototype.getClientRects = function () {
          window.rangeMeasurements++;
          return getRects.call(this);
        };
        """);
    load(row.repeat(last - 1) + label, NoteEditor.Kind.TEXT);
    waitFor(10, () -> Boolean.TRUE.equals(ed.js("""
        (() => {
          const numbers = document.querySelectorAll('.skrib-line-number');
          return numbers.length > 1 && numbers.length < 100 && numbers[0].textContent === '1';
        })()
        """)));
    assertTrue(onFx(() -> ed.reveal("line", Integer.toString(last))));
    waitFor(10, () -> Boolean.TRUE.equals(ed.js("""
        (() => {
          const numbers = document.querySelectorAll('.skrib-line-number');
          const label = document.querySelector('.skrib-compact-label');
          const rect = label?.getBoundingClientRect();
          return numbers.length > 0 && numbers.length < 100 && numbers[numbers.length - 1].textContent === '58468'
            && label?.textContent === 'line test' && rect.top > 0 && rect.bottom < innerHeight;
        })()
        """)));
    dispatchClick(".skrib-link-label", false, "r.left+r.width/2");
    waitFor(5, () -> Boolean.TRUE.equals(ed.js("document.querySelector('#skrib-preview').hidden")));
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
    runFx(() -> stage.setWidth(700));
    waitFor(5, () -> Boolean.TRUE.equals(ed.js("document.querySelectorAll('.skrib-line-number').length > 0")));
    load("another file", NoteEditor.Kind.TEXT);
    waitFor(5, () -> "1".equals(ed.js("document.querySelector('.skrib-line-number')?.textContent")));
    assertTrue(((Number) js("rangeMeasurements")).intValue() < 1_000,
        "opening, scrolling, clicking and resizing must not measure all 58,468 lines");
  }

  private void fireEditorKey(KeyCode code) {
    javafx.event.Event.fireEvent(ed.webView(), new javafx.scene.input.KeyEvent(
        javafx.scene.input.KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false));
  }

  private void fireTypedNewline() {
    ed.webView().fireEvent(new KeyEvent(KeyEvent.KEY_TYPED, "\r", "", KeyCode.UNDEFINED, false, false, false, false));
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
  void formatMenusFollowCaretAndShowMixedFormattingWithoutChangingTheNote() throws Exception {
    String html = """
        <h1 id="title"><font face="Georgia" size="5">Styled title</font></h1>
        <p id="body"><span style="font-family: Verdana; font-size: 19px;">Body text</span></p>
        """;
    load(html, NoteEditor.Kind.HTML);
    runFx(() -> ed.focusEditor());
    js("getSelection().collapse(document.querySelector('#title font').firstChild, 4)");
    waitFor(5, () -> showsFormat("style", "Title (Heading 1)", true) && showsFormat("font", "Georgia", true)
        && showsFormat("size", "Large", true));
    js("getSelection().collapse(document.querySelector('#body span').firstChild, 4)");
    waitFor(5, () -> showsFormat("style", "Body", true) && showsFormat("font", "Verdana", true)
        && showsFormat("size", "19px", false));
    js("""
        getSelection().setBaseAndExtent(document.querySelector('#title font').firstChild, 4,
          document.querySelector('#body span').firstChild, 4)
        """);
    waitFor(5, () -> showsFormat("style", "Mixed", false) && showsFormat("font", "Mixed", false)
        && showsFormat("size", "Mixed", false));
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
    assertEquals(html, onFx(() -> ed.getContent()));
    load("<p>Another note</p>", NoteEditor.Kind.HTML);
    js("getSelection().collapse(document.querySelector('#doc p').firstChild, 1)");
    waitFor(5, () -> showsFormat("style", "Body", true) && showsFormat("size", "Normal", true));
  }

  @Test
  void writingToolbarAppliesAndPersistsFontSizeColorsAndParagraphLayout() throws Exception {
    load("<p id=\"sample\">before target after</p>", NoteEditor.Kind.HTML);
    String selectTarget = """
        (() => {
          const walker = document.createTreeWalker(document.querySelector('#sample'), NodeFilter.SHOW_TEXT);
          for (let n; (n = walker.nextNode());) {
            const start = n.nodeValue.indexOf('target');
            if (start >= 0) { getSelection().setBaseAndExtent(n, start, n, start + 6); break; }
          }
        })()
        """;
    runFx(() -> ed.focusEditor());
    js(selectTarget);
    FxRobot robot = new FxRobot();
    robot.clickOn("#editor-font").clickOn("Georgia");
    chooseFormat("size", "Largest");
    waitFor(5, () -> showsFormat("font", "Georgia", true) && showsFormat("size", "Largest", true));
    robot.clickOn("#editor-text-color");
    assertTrue(onFx(() -> ((ColorPicker) ed.lookup("#editor-text-color")).isShowing()));
    chooseColor("text-color", Color.CRIMSON);
    runFx(() -> ((ColorPicker) ed.lookup("#editor-text-color")).hide());
    chooseColor("highlight-color", Color.GOLD);
    chooseFormat("layout", "Align center");
    chooseFormat("layout", "Double spacing");
    assertEquals("2", js("document.querySelector('#sample').style.lineHeight"));
    runFx(() -> ed.command(EditorCommand.UNDO));
    assertEquals("", js("document.querySelector('#sample').style.lineHeight"));
    runFx(() -> ed.command(EditorCommand.REDO));
    chooseColor("page-color", Color.NAVY);
    String snapshot = serialize();
    assertTrue(snapshot.contains("before") && snapshot.contains("target") && snapshot.contains("after"), snapshot);
    assertTrue(onFx(() -> ed.dirtyProperty().get()));
    load(snapshot, NoteEditor.Kind.HTML);
    assertTrue(Boolean.TRUE.equals(js("""
        (() => {
          const p = document.querySelector('#sample');
          const walker = document.createTreeWalker(p, NodeFilter.SHOW_TEXT);
          let n;
          while ((n = walker.nextNode()) && n.nodeValue.trim() !== 'target') {}
          const style = getComputedStyle(n.parentElement);
          let background = n.parentElement;
          while (background !== p && getComputedStyle(background).backgroundColor === 'rgba(0, 0, 0, 0)') {
            background = background.parentElement;
          }
          return style.fontFamily.includes('Georgia') && parseFloat(style.fontSize) > parseFloat(getComputedStyle(p).fontSize)
            && style.color === 'rgb(220, 20, 60)' && getComputedStyle(background).backgroundColor === 'rgb(255, 215, 0)'
            && getComputedStyle(p).textAlign.includes('center') && p.style.lineHeight === '2'
            && getComputedStyle(document.querySelector('#doc')).backgroundColor === 'rgb(0, 0, 128)';
        })()
        """)), snapshot);
    chooseFormat("layout", "Reset page color");
    assertEquals("rgba(0, 0, 0, 0)", js("getComputedStyle(document.querySelector('#doc')).backgroundColor"));
  }

  @Test
  void pageColorPreservesImportedBodyAttributesAndOtherStyles() throws Exception {
    load("""
        <!doctype html><html lang="en"><head><title>Original</title></head>
        <body id="original" style="color: green; background-color: white; margin: 12px;"><p>draft</p></body></html>
        """, NoteEditor.Kind.HTML);
    chooseColor("page-color", Color.NAVY);
    assertEquals("rgb(0, 128, 0)", js("getComputedStyle(document.querySelector('#doc')).color"));
    chooseFormat("layout", "Reset page color");
    assertTrue(Boolean.TRUE.equals(js("""
        (content => {
          const parsed = new DOMParser().parseFromString(content, 'text/html');
          return parsed.doctype.name === 'html' && parsed.documentElement.lang === 'en'
            && parsed.title === 'Original' && parsed.body.id === 'original'
            && parsed.body.style.color === 'green' && parsed.body.style.margin === '12px'
            && !parsed.body.style.backgroundColor;
        })(%s)
        """.formatted(GSON.toJson(serialize())))));
  }

  @Test
  void tableToolbarEditsCellsAndSupportsUndoAndRedo() throws Exception {
    load("<p>before</p><table><tbody><tr><td>A</td><td>B</td></tr></tbody></table><p>after</p>", NoteEditor.Kind.HTML);
    runFx(() -> ed.focusEditor());
    js("getSelection().collapse(document.querySelector('#doc td').firstChild,0)");
    chooseFormat("table", "Add column right");
    assertEquals(3, ((Number) js("document.querySelector('#doc table').rows[0].cells.length")).intValue());
    chooseFormat("table", "Add row below");
    assertEquals(2, ((Number) js("document.querySelector('#doc table').rows.length")).intValue());
    runFx(() -> ed.command(EditorCommand.UNDO));
    assertEquals(1, ((Number) js("document.querySelector('#doc table').rows.length")).intValue());
    runFx(() -> ed.command(EditorCommand.REDO));
    assertEquals(2, ((Number) js("document.querySelector('#doc table').rows.length")).intValue());
    js("getSelection().collapse(document.querySelector('#doc table').rows[1].cells[1],0)");
    chooseFormat("table", "Delete row");
    chooseFormat("table", "Delete column");
    assertEquals("A,B", js("[...document.querySelectorAll('#doc td')].map(c => c.textContent).join(',')"));
    chooseFormat("table", "Delete table");
    assertFalse((Boolean) js("!!document.querySelector('#doc table')"));
    assertTrue(serialize().contains("before") && serialize().contains("after"));
  }

  @Test
  void focusModeChangesOnlyTheViewAndTxtDoesNotExposeRichFormatting() throws Exception {
    load("<p>draft</p>", NoteEditor.Kind.HTML);
    String snapshot = serialize();
    runFx(() -> ((Button) ed.lookup("#editor-focus-mode")).fire());
    assertFalse(onFx(() -> ed.lookup("#editor-formatting").isManaged()));
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
    new FxRobot().clickOn("Find");
    assertTrue(onFx(() -> ed.findField().isVisible() && ed.findField().getParent().isVisible()));
    type(" edit");
    assertTrue(serialize().contains("edit"));
    runFx(() -> ((Button) ed.lookup("#editor-focus-mode")).fire());
    assertTrue(onFx(() -> ed.lookup("#editor-formatting").isManaged()));
    runFx(() -> ed.command(EditorCommand.UNDO));
    assertEquals(snapshot, serialize());
    load("plain", NoteEditor.Kind.TEXT);
    assertFalse(onFx(() -> ed.lookup("#editor-formatting").isManaged()));
    runFx(() -> ed.command(EditorCommand.PAGE_COLOR));
    assertEquals("plain", serialize());
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
  }

  @Test
  void insertTablePromptsForDimensionsAndRejectsInvalidInput() throws Exception {
    load("<p>before</p><p>after</p>", NoteEditor.Kind.HTML);
    js("getSelection().collapse(document.querySelector('#doc p').firstChild, 6)");
    Platform.runLater(() -> fireFormatItem("table", "Insert table"));
    waitFor(5, () -> numberDialog("table-rows") != null);
    runFx(() -> {
      DialogPane pane = numberDialog("table-rows");
      TextField rows = (TextField) pane.lookup("#table-rows");
      TextField columns = (TextField) pane.lookup("#table-columns");
      rows.setText("0");
      columns.setText("2");
      ((Button) pane.lookupButton(ButtonType.OK)).fire();
      assertTrue(pane.getScene().getWindow().isShowing());
      assertFalse(ed.dirtyProperty().get());
      rows.setText("4");
      ((Button) pane.lookupButton(ButtonType.OK)).fire();
    });
    waitFor(5, () -> ed.dirtyProperty().get());
    assertTrue(Boolean.TRUE.equals(js("""
        (() => {
          const table = document.querySelector('#doc table');
          const paragraphs = [...document.querySelectorAll('#doc p')];
          const before = paragraphs.find(p => p.textContent === 'before');
          const after = paragraphs.find(p => p.textContent === 'after');
          return table.rows.length === 4 && [...table.rows].every(row => row.cells.length === 2)
            && table.tHead.rows.length === 1 && table.tBodies[0].rows.length === 3
            && !!(before.compareDocumentPosition(table) & Node.DOCUMENT_POSITION_FOLLOWING)
            && !!(table.compareDocumentPosition(after) & Node.DOCUMENT_POSITION_FOLLOWING);
        })()
        """)));
  }

  @Test
  void customFontSizeResizesSelectedRichTextAndSupportsUndoAndRedo() throws Exception {
    String html = "<p>before <b>tar</b>get after</p>";
    load(html, NoteEditor.Kind.HTML);
    runFx(() -> ed.focusEditor());
    js("""
        const p = document.querySelector('#doc p');
        getSelection().setBaseAndExtent(p.querySelector('b').firstChild, 0, p.lastChild, 3);
        """);
    Platform.runLater(() -> fireFormatItem("size", "Custom size..."));
    waitFor(5, () -> numberDialog("custom-font-size") != null);
    runFx(() -> {
      DialogPane pane = numberDialog("custom-font-size");
      ((TextField) pane.lookup("#custom-font-size")).setText("23");
      ((Button) pane.lookupButton(ButtonType.OK)).fire();
    });
    waitFor(5, () -> ed.dirtyProperty().get());
    String applied = serialize();
    assertTrue(Boolean.TRUE.equals(js("""
        (() => {
          const paragraph = document.querySelector('#doc p');
          const sized = [...paragraph.querySelectorAll('span')].filter(s => getComputedStyle(s).fontSize === '23px');
          return paragraph.innerText.replace(/\\u00a0/g, ' ') === 'before target after'
            && sized.map(s => s.textContent).join('') === 'target'
            && sized.some(s => s.textContent === 'tar' && parseInt(getComputedStyle(s).fontWeight) >= 600);
        })()
        """)), applied);
    runFx(() -> ed.command(EditorCommand.UNDO));
    assertEquals(html, serialize());
    runFx(() -> ed.command(EditorCommand.REDO));
    assertEquals(applied, serialize());
  }

  @Test
  void headingsQuotesCodeAndUndoRedo() throws Exception {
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
    String emoji = "😀🍎👩🏽‍💻🇮🇳";
    load(emoji, NoteEditor.Kind.TEXT);
    waitFor(5, () -> ((Number) ed.js("document.querySelectorAll('.skrib-emoji.loaded img').length")).intValue() == 4);
    assertEquals(emoji, serialize());
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
    load("<h1>Skrib editor</h1><p>Some <b>bold</b>, <i>italic</i>, <code>code</code> and [[Alpha]].</p>"
        + "<ul class=\"checklist\"><li data-checked=\"true\">done</li><li data-checked=\"false\">todo</li></ul>"
        + "<blockquote>quote</blockquote><table><tr><th>h</th></tr><tr><td>c</td></tr></table>"
        + "<p style=\"font-size:56px\" id=\"emoji\">" + emoji + "</p><p dir=\"auto\">مرحبا بالعالم</p>", NoteEditor.Kind.HTML);
    waitFor(5, () -> ((Number) ed.js("document.querySelectorAll('.skrib-emoji.loaded img').length")).intValue() == 4);
    assertTrue(serialize().contains(emoji));
    assertFalse(serialize().contains("skrib-emoji"));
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
    assertTrue(colourful > 100, "emoji should render in colour, not as monochrome or missing glyphs");
  }
}
