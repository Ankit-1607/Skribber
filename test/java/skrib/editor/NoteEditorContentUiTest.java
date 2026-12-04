package skrib.editor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static skrib.ui.SkribHarness.onFx;
import static skrib.ui.SkribHarness.runFx;
import static skrib.ui.SkribHarness.waitFor;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** Content fidelity: round trips, plain text, Unicode, sanitisation, decorations. */
@Tag("ui")
class NoteEditorContentUiTest extends EditorFixture {

  static final String OLD_HTMLEDITOR_NOTE = "<html dir=\"ltr\"><head></head><body contenteditable=\"true\">"
      + "<p><font face=\"Segoe UI\" size=\"4\" color=\"#ff0000\">Red <b>bold</b> text</font></p>"
      + "<p style=\"text-align: center;\"><span style=\"background-color: rgb(255, 255, 0);\">Highlighted</span></p>"
      + "<ul><li>one<ul><li>nested <i>two</i></li></ul></li><li>three</li></ul>"
      + "<ol start=\"3\"><li>numbered</li></ol>"
      + "<table border=\"1\" class=\"t\"><tbody><tr><td>a</td><td>b</td></tr></tbody></table>"
      + "<div class=\"custom\" data-x=\"1\">div text<br>after break</div>"
      + "<p>Links: [[Alpha]] and [[Beta|shown]] and <a href=\"https://example.com/?a=1&amp;b=2\">web</a></p>"
      + "<img src=\"https://example.com/remote.png\" alt=\"remote\" width=\"20\">"
      + "</body></html>";

  @Test
  void uneditedNoteIsReturnedByteExact() throws Exception {
    load(OLD_HTMLEDITOR_NOTE, NoteEditor.Kind.HTML);
    assertEquals(OLD_HTMLEDITOR_NOTE, onFx(() -> ed.getContent()));
    assertFalse(onFx(() -> ed.dirtyProperty().get()));
  }

  @Test
  void oldHtmlEditorMarkupSurvivesSerialisationLosslessly() throws Exception {
    load(OLD_HTMLEDITOR_NOTE, NoteEditor.Kind.HTML);
    String out = serialize();
    assertEquals(canon(OLD_HTMLEDITOR_NOTE), canon(out));
    assertTrue(out.startsWith("<html dir=\"ltr\"><head></head><body contenteditable=\"true\">"), out);
    assertFalse(out.contains("skrib"), "decorations/stashes removed: " + out);
    // after a real edit, the getContent path serialises and still keeps everything
    type("X");
    String edited = onFx(() -> ed.getContent());
    assertTrue(edited.contains("<font face=\"Segoe UI\" size=\"4\" color=\"#ff0000\">"), edited);
    assertTrue(edited.contains("data-x=\"1\"") && edited.contains("[[Beta|shown]]") && edited.contains("https://example.com/remote.png"));
  }

  @Test
  void fragmentNotesStayFragments() throws Exception {
    String frag = "<p>Just a <em>fragment</em></p>";
    load(frag, NoteEditor.Kind.HTML);
    assertEquals(frag, serialize());
  }

  @Test
  void plainTextIsLiteralAndLineEndingsPreserved() throws Exception {
    String txt = "<b>not bold</b>\r\nTab\there  \r\n  indented & <script>alert(1)</script>\r\n😀 end";
    load(txt, NoteEditor.Kind.TEXT);
    assertEquals("<b>not bold</b>\nTab\there  \n  indented & <script>alert(1)</script>\n😀 end",
        js("document.getElementById('text').value"));
    assertEquals(0, ((Number) js("document.getElementById('doc').children.length")).intValue());
    assertEquals(txt, serialize());
    type("!");
    assertTrue(onFx(() -> ed.getContent()).contains("\r\n"));
    assertFalse(onFx(() -> ed.isReadOnly()), "plain text with '<script>' is just text");

    String lf = "line1\nline2\n";
    load(lf, NoteEditor.Kind.TEXT);
    assertEquals(lf, serialize());
  }

  @Test
  void multilinePasteKeepsLineBreaksWhenClipboardHtmlIsFlat() throws Exception {
    load("", NoteEditor.Kind.HTML);
    String plain = "# Heading\r\n\r\nSome text & <literal>\r\nLast line";
    pasteRich("<div><span># Heading\r\n\r\nSome text &amp; &lt;literal&gt;\r\nLast line</span></div>", plain);
    assertEquals("# Heading\n\nSome text & <literal>\nLast line",
        ((String) js("document.querySelector('#doc').innerText")).stripTrailing());
    runFx(() -> ed.command(EditorCommand.UNDO));
    assertEquals("", serialize());
  }

  @Test
  void markdownPasteKeepsBoxDrawingAlignedAndCreatesSafeLinks() throws Exception {
    load("", NoteEditor.Kind.HTML);
    String diagram = "┌──────┐   ┌──────┐\n│ One  │   │ Two  │\n└──────┘   └──────┘";
    String plain = "```\n" + diagram + "\n```\n\n[The topic](https://example.com/topic) and [not a link](javascript:bad)";
    pasteRich("", plain);
    assertEquals(diagram, js("document.querySelector('#doc pre code')?.textContent"));
    assertEquals("pre", js("getComputedStyle(document.querySelector('#doc pre')).whiteSpace"));
    assertEquals("https://example.com/topic", js("document.querySelector('#doc a')?.getAttribute('href')"));
    assertEquals("The topic", js("document.querySelector('#doc a')?.textContent"));
    assertEquals(1, ((Number) js("document.querySelectorAll('#doc a').length")).intValue());
    assertTrue(serialize().contains("[not a link](javascript:bad)"));
    runFx(() -> ed.command(EditorCommand.UNDO));
    assertEquals("", serialize());
  }

  @Test
  void multilinePasteWithParagraphsKeepsRichFormatting() throws Exception {
    load("", NoteEditor.Kind.HTML);
    pasteRich("<p><b>Heading</b></p><p><i>Next line</i></p>", "Heading\n\nNext line");
    assertTrue(Boolean.TRUE.equals(js("""
        (() => {
          const doc = document.querySelector('#doc');
          const styled = [...doc.querySelectorAll('*')];
          return styled.some(e => e.textContent === 'Heading' && Number(getComputedStyle(e).fontWeight) >= 600)
            && styled.some(e => e.textContent === 'Next line' && getComputedStyle(e).fontStyle === 'italic');
        })()
        """)), serialize());
    assertTrue(((String) js("document.querySelector('#doc').innerText")).stripTrailing().matches("Heading\\n+Next line"));
  }

  private void pasteRich(String html, String plain) {
    runFx(() -> ed.focusEditor());
    js("""
        ((rich, plain) => {
          const event = new Event('paste', {bubbles: true, cancelable: true});
          Object.defineProperty(event, 'clipboardData', {value: {
            getData: type => type === 'text/html' ? rich : type === 'text/plain' ? plain : ''
          }});
          document.querySelector('#doc').dispatchEvent(event);
        })(%s, %s)
        """.formatted(GSON.toJson(html), GSON.toJson(plain)));
  }

  @Test
  void unicodeEmojiRtlAndCombiningSurviveEditing() throws Exception {
    String[] samples = {"e\u0301 cafe\u0301", "مرحبا بالعالم", "שלום עולם", "漢字かなカナ한국어",
        "👨‍👩‍👧‍👦", "👍🏽", "🇩🇪🇮🇳", "🏳️‍🌈", "Z̤͔ͧ̑̓"};
    StringBuilder html = new StringBuilder("<html><head></head><body>");
    for (String s : samples) html.append("<p>").append(s).append("</p>");
    html.append("</body></html>");
    load(html.toString(), NoteEditor.Kind.HTML);
    type(" 👩🏾‍💻 שלום ✓");
    String out = serialize();
    for (String s : samples) assertTrue(out.contains(s), "lost: " + s + " in " + out);
    assertTrue(out.contains("👩🏾‍💻 שלום ✓"));

    load("", NoteEditor.Kind.TEXT);
    type(String.join("\n", samples));
    assertEquals(String.join("\n", samples), serialize());
  }

  @Test
  void activeContentOpensReadOnlyAndNeverRuns() throws Exception {
    String evil = "<html><head><script>window.pwned=1</script></head><body>"
        + "<p onclick=\"window.pwned=2\">Hello</p><img src=\"x.png\" onerror=\"window.pwned=3\">"
        + "<a href=\"javascript:window.pwned=4\">bad</a><iframe src=\"https://example.com\"></iframe></body></html>";
    load(evil, NoteEditor.Kind.HTML);
    assertTrue(onFx(() -> ed.isReadOnly()));
    assertTrue(onFx(() -> ed.hasActiveContent()));
    assertEquals(NoteEditor.ACTIVE_CONTENT_BANNER, onFx(() -> ed.bannerProperty().get()));
    assertEquals("false", js("document.getElementById('doc').contentEditable"));
    assertEquals("undefined", js("typeof window.pwned"));
    assertEquals(0, ((Number) js("document.querySelectorAll('#doc script, #doc iframe, #doc [onclick], #doc [onerror]').length")).intValue());
    assertEquals(evil, onFx(() -> ed.getContent()), "unedited: file content untouched");

    runFx(() -> ed.enableEditingDespiteActiveContent());
    assertFalse(onFx(() -> ed.isReadOnly()));
    type("!");
    String out = onFx(() -> ed.getContent());
    assertFalse(out.contains("script") || out.contains("onclick") || out.contains("onerror") || out.contains("javascript:")
        || out.contains("iframe"), out);
    assertTrue(out.contains("Hello"));
    assertEquals("undefined", js("typeof window.pwned"));
  }

  @Test
  void linkDecorationsAreDisplayOnly() throws Exception {
    load("<p>See [[Alpha]] and [[Work:Beta|b]] but <code>[[not a link]]</code></p>", NoteEditor.Kind.HTML);
    waitFor(5, () -> ((Number) ed.js("document.querySelectorAll('#skrib-decorations .skrib-link').length")).intValue() == 2);
    assertEquals(0, ((Number) js("document.querySelectorAll('#doc .skrib-link').length")).intValue());
    runFx(() -> ed.insertInternalLink("Gamma", "g"));
    waitFor(5, () -> ed.version() > 0);
    waitFor(5, () -> ((Number) ed.js("document.querySelectorAll('#skrib-decorations .skrib-link').length")).intValue() == 3);
    String out = serialize();
    assertTrue(out.contains("[[Gamma|g]]"), out);
    assertFalse(out.contains("skrib") || out.contains("Ctrl+click"), out);
    assertEquals("<p>See [[Alpha]] and [[Work:Beta|b]] but <code>[[not a link]]</code></p>",
        out.replace("[[Gamma|g]]", ""));
  }
}
