package skrib.notes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import skrib.app.AtomicFiles;

class NotesTest {
  @TempDir Path tmp;

  private Path vault() throws Exception {
    Path v = Files.createDirectories(tmp.resolve("vault"));
    Files.writeString(v.resolve("b.html"), "<p>bravo</p>");
    Files.writeString(v.resolve("A.html"), "<p>alpha needle</p>");
    Path sub = Files.createDirectories(v.resolve("Sub"));
    Files.writeString(sub.resolve("c.txt"), "charlie");
    Files.writeString(sub.resolve("image.png"), "x");
    Files.writeString(v.resolve(".hidden.html"), "h");
    Files.writeString(v.resolve(AtomicFiles.TEMP_PREFIX + "123.tmp"), "t");
    return v;
  }

  // ------------------------------------------------------------------ atomic writes & backups
  @Test
  void atomicWriteReplacesAndLeavesNoTempFiles() throws Exception {
    Path f = tmp.resolve("n.html");
    AtomicFiles.writeString(f, "one");
    AtomicFiles.writeString(f, "two ü");
    assertEquals("two ü", Files.readString(f, StandardCharsets.UTF_8));
    try (Stream<Path> s = Files.list(tmp)) {
      assertEquals(1, s.count());
    }
  }

  @Test
  void saveBacksUpPreviousVersionRespectingIntervalAndLimit() throws Exception {
    Path v = vault();
    Path note = v.resolve("b.html");
    BackupManager bm = new BackupManager(tmp.resolve("backups"), 3, 60_000);
    NoteStore store = new NoteStore(bm);
    store.write(v, note, "v2");
    store.write(v, note, "v3"); // within interval: no second backup
    List<BackupManager.Backup> list = bm.list(v, note);
    assertEquals(1, list.size());
    assertEquals("<p>bravo</p>", bm.read(list.get(0)));
    for (int i = 0; i < 5; i++) {
      bm.backupIfDue(v, note, true);
      Thread.sleep(5);
    }
    assertEquals(3, bm.list(v, note).size()); // pruned to keep=3
    assertFalse(Files.exists(v.resolve(".skrib")), "backups never stored inside the vault");
  }

  @Test
  void restoreIsReversible() throws Exception {
    Path v = vault();
    Path note = v.resolve("b.html");
    BackupManager bm = new BackupManager(tmp.resolve("backups"), 10, 0);
    NoteStore store = new NoteStore(bm);
    store.write(v, note, "edited");
    BackupManager.Backup original = bm.list(v, note).get(0);
    store.restore(v, note, original);
    assertEquals("<p>bravo</p>", Files.readString(note));
    assertTrue(bm.list(v, note).stream().anyMatch(b -> {
      try { return bm.read(b).equals("edited"); } catch (Exception e) { return false; }
    }), "the content replaced by the restore was backed up");
  }

  @Test
  void readsUtf8AndFallsBackForLegacyAnsiFiles() throws Exception {
    Path utf = tmp.resolve("u.html");
    Files.writeString(utf, "naïve café", StandardCharsets.UTF_8);
    NoteStore store = new NoteStore(new BackupManager(tmp.resolve("b"), 1, 0));
    assertEquals("naïve café", store.read(utf));
    Path ansi = tmp.resolve("a.html");
    Files.write(ansi, "café".getBytes(Charset.forName("windows-1252")));
    assertEquals("café", store.read(ansi));
  }

  // ------------------------------------------------------------------ names
  @Test
  void nameValidationBlocksTraversalAndReservedNames() {
    assertTrue(NoteFiles.validateName("..\\evil").isPresent());
    assertTrue(NoteFiles.validateName("a/b").isPresent());
    assertTrue(NoteFiles.validateName("CON").isPresent());
    assertTrue(NoteFiles.validateName("  ").isPresent());
    assertTrue(NoteFiles.validateName("..").isPresent());
    assertTrue(NoteFiles.validateName("My note").isEmpty());
    assertEquals("x.html", NoteFiles.withNoteExtension("x"));
    assertEquals("x.txt", NoteFiles.withNoteExtension("x.txt"));
  }

  @Test
  void uniqueSiblingNeverOverwrites() throws Exception {
    Path f = tmp.resolve("n.md");
    Files.writeString(f, "1");
    Files.writeString(tmp.resolve("n (1).md"), "2");
    assertEquals("n (2).md", NoteFiles.uniqueSibling(f).getFileName().toString());
  }

  @Test
  void newNoteSuggestionCountsFromTwoAndReusesGaps() throws Exception {
    assertEquals("New Skrib", NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE));
    Files.writeString(tmp.resolve("New Skrib.html"), "a");
    assertEquals("New Skrib (2)", NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE));
    Files.writeString(tmp.resolve("New Skrib (2).html"), "b");
    assertEquals("New Skrib (3)", NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE));
    Files.writeString(tmp.resolve("New Skrib (4).html"), "d"); // gap at (3)
    assertEquals("New Skrib (3)", NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE));
  }

  @Test
  void suggestionIsCaseInsensitiveAndCoversAllNoteExtensions() throws Exception {
    Files.writeString(tmp.resolve("new skrib.TXT"), "plain");
    assertEquals("New Skrib (2)", NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE));
    Files.createDirectory(tmp.resolve("NEW SKRIB (2)"));
    assertEquals("New Skrib (3)", NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE));
    assertTrue(NoteFiles.isTitleTaken(tmp, "New Skrib"));
    assertEquals("a.b", NoteFiles.title("a.b.html"));
    assertEquals("x.md", NoteFiles.title("x.md"));
  }

  @Test
  void suggestionIsPerDestinationFolder() throws Exception {
    Files.writeString(tmp.resolve("New Skrib.html"), "a");
    Path sub = Files.createDirectory(tmp.resolve("Sub"));
    assertEquals("New Skrib", NoteFiles.suggestTitle(sub, NoteFiles.DEFAULT_TITLE));
  }

  @Test
  void createNoteNeverOverwritesEvenWhenFileAppearsAfterSuggestion() throws Exception {
    String suggested = NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE);
    Path created = NoteFiles.createNote(tmp, suggested, "<html>1</html>");
    assertEquals("New Skrib.html", created.getFileName().toString());
    // another program creates the next suggested name between dialog and creation
    String next = NoteFiles.suggestTitle(tmp, NoteFiles.DEFAULT_TITLE);
    Files.writeString(tmp.resolve(next + ".html"), "external");
    assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> NoteFiles.createNote(tmp, next, "mine"));
    assertEquals("external", Files.readString(tmp.resolve(next + ".html")));
    assertThrows(java.nio.file.FileAlreadyExistsException.class, () -> NoteFiles.createNote(tmp, "new skrib", "x"));
    assertEquals("<html>1</html>", Files.readString(created));
    try (var l = Files.list(tmp)) {
      assertTrue(l.noneMatch(AtomicFiles::isTempFile), "no temp files left behind");
    }
  }

  @Test
  void atomicCreateNewRefusesExistingTarget() throws Exception {
    Path f = tmp.resolve("x.txt");
    Files.writeString(f, "keep");
    assertThrows(java.nio.file.FileAlreadyExistsException.class,
        () -> AtomicFiles.createNew(f, "new".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    assertEquals("keep", Files.readString(f));
  }

  @Test
  void isInsideDetectsEscapes() {
    assertTrue(NoteFiles.isInside(tmp, tmp.resolve("a/b")));
    assertFalse(NoteFiles.isInside(tmp, tmp.resolve("../x")));
    assertFalse(NoteFiles.isInside(tmp, tmp));
  }

  // ------------------------------------------------------------------ index, navigation, search
  @Test
  void scanSortsHidesAndFlattens() throws Exception {
    Path v = vault();
    NoteIndex.Node root = NoteIndex.scan(v, NoteIndex.Sort.NAME, Set.of());
    List<String> names = root.children().stream().map(NoteIndex.Node::name).toList();
    assertEquals(List.of("Sub", "A.html", "b.html"), names);
    List<Path> notes = NoteIndex.flattenNotes(root);
    assertEquals(List.of("c.txt", "A.html", "b.html"), notes.stream().map(p -> p.getFileName().toString()).toList());
  }

  @Test
  void pinnedAndModifiedSorting() throws Exception {
    Path v = vault();
    Files.setLastModifiedTime(v.resolve("A.html"), FileTime.fromMillis(1_000));
    Files.setLastModifiedTime(v.resolve("b.html"), FileTime.fromMillis(9_000_000));
    List<String> byMod = NoteIndex.scan(v, NoteIndex.Sort.MODIFIED, Set.of()).children().stream().map(NoteIndex.Node::name).toList();
    assertEquals(List.of("Sub", "b.html", "A.html"), byMod);
    Set<Path> pinned = Set.of(v.resolve("b.html").toAbsolutePath().normalize());
    List<String> byPin = NoteIndex.scan(v, NoteIndex.Sort.NAME, pinned).children().stream().map(NoteIndex.Node::name).toList();
    assertEquals(List.of("Sub", "b.html", "A.html"), byPin);
    Set<Path> olderPinned = Set.of(v.resolve("A.html"));
    assertEquals(List.of("Sub", "A.html", "b.html"), NoteIndex.scan(v, NoteIndex.Sort.MODIFIED, olderPinned)
        .children().stream().map(NoteIndex.Node::name).toList());
    Files.setLastModifiedTime(v.resolve("A.html"), FileTime.fromMillis(9_000_000));
    assertEquals(List.of("Sub", "A.html", "b.html"), NoteIndex.scan(v, NoteIndex.Sort.MODIFIED, Set.of())
        .children().stream().map(NoteIndex.Node::name).toList());
  }

  @Test
  void neighbourCrossesFoldersWithoutWrapping() throws Exception {
    List<Path> notes = NoteIndex.flattenNotes(NoteIndex.scan(vault(), NoteIndex.Sort.NAME, Set.of()));
    assertEquals(notes.get(1), NoteIndex.neighbour(notes, notes.get(0), +1));
    assertEquals(notes.get(0), NoteIndex.neighbour(notes, notes.get(1), -1));
    assertNull(NoteIndex.neighbour(notes, notes.get(2), +1));
    assertNull(NoteIndex.neighbour(notes, notes.get(0), -1));
    assertEquals(notes.get(0), NoteIndex.neighbour(notes, null, +1));
    assertNull(NoteIndex.neighbour(List.of(), null, 1));
  }

  @Test
  void searchMatchesNamesAndContentWithSnippets() throws Exception {
    Path v = vault();
    NoteStore store = new NoteStore(new BackupManager(tmp.resolve("b"), 1, 0));
    List<Path> notes = NoteIndex.flattenNotes(NoteIndex.scan(v, NoteIndex.Sort.NAME, Set.of()));
    List<NoteIndex.SearchHit> hits = NoteIndex.search(notes, "NEEDLE", store, () -> false, 50);
    assertEquals(1, hits.size());
    assertTrue(hits.get(0).snippet().contains("needle"));
    assertEquals("c.txt", NoteIndex.search(notes, "c.t", store, () -> false, 50).get(0).path().getFileName().toString());
    assertEquals(List.of(), NoteIndex.search(notes, "needle", store, () -> true, 50), "cancelled search returns nothing");
  }

  @Test
  void searchKeepsOriginalQueryAndFindsVisibleUnicodeAcrossHardBreaks() throws Exception {
    Path html = Files.writeString(tmp.resolve("Rich.html"), "<p><b>Ém</b>oji<br>&#x1f63a;</p>");
    Path txt = Files.writeString(tmp.resolve("Plain.txt"), "<ÉMOJI>\r\n😺");
    NoteStore store = new NoteStore(new BackupManager(tmp.resolve("backup"), 1, 0));
    var hits = NoteIndex.search(List.of(html, txt), "  éMOJI 😺  ", store, () -> false, 10);
    assertEquals(List.of(html), hits.stream().map(NoteIndex.SearchHit::path).toList());
    assertEquals("éMOJI 😺", hits.getFirst().query());
    assertEquals("Émoji 😺", hits.getFirst().snippet());
    assertEquals(txt, NoteIndex.search(List.of(html, txt), "<ÉMOJI> 😺", store, () -> false, 10).getFirst().path());
  }

  // ------------------------------------------------------------------ text, export, import
  @Test
  void wordCountIgnoresMarkupAndEntities() {
    assertEquals(0, HtmlText.wordCount("<html><body contenteditable=\"true\"></body></html>"));
    assertEquals(4, HtmlText.wordCount("<p>one&nbsp;two</p><p>three<br>four</p>"));
    assertEquals(1, HtmlText.wordCount("<head><style>p{}</style></head><b>x</b>"));
  }

  @Test
  void markdownExport() {
    String md = NoteExporter.toMarkdown("<h1>Title</h1><p>Some <b>bold</b> and <i>it</i> <a href=\"https://x.y\">link</a></p><ul><li>a</li><li>b</li></ul>");
    assertTrue(md.startsWith("# Title"), md);
    assertTrue(md.contains("**bold**") && md.contains("*it*") && md.contains("[link](https://x.y)"), md);
    assertTrue(md.contains("- a") && md.contains("- b"), md);
  }

  @Test
  void importEscapesAndRejectsUnsafeContent() {
    String html = NoteExporter.importToHtml("n.md", "# H\n\nhello <script>alert(1)</script> **b** [x](javascript:alert(1))\n\n- item");
    assertFalse(html.contains("<script>"), html);
    assertFalse(html.contains("href=\"javascript"), html);
    assertTrue(html.contains("<h1>H</h1>") && html.contains("<b>b</b>") && html.contains("<li>item</li>"), html);
    assertTrue(NoteExporter.importToHtml("n.txt", "a & b\n\nc").contains("<p>a &amp; b</p>"));
    assertThrows(IllegalArgumentException.class, () -> NoteExporter.importToHtml("n.exe", "x"));
    assertThrows(IllegalArgumentException.class, () -> NoteExporter.importToHtml("n.txt", "a\0b"));
  }

  @Test
  void textExportRoundTrip() {
    String text = NoteExporter.export("<p>Hello</p><p>World</p>", NoteExporter.Format.TEXT).strip();
    assertEquals("Hello\nWorld", text);
  }
}
