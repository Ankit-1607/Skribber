package skrib.links;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LinkParserTest {

  private static LinkRef one(String text) {
    List<LinkRef> l = LinkParser.parse(text);
    assertEquals(1, l.size(), "links in: " + text + " -> " + l);
    return l.get(0);
  }

  @Test
  void basicFormsAndOffsets() {
    String t = "See [[Note]] and [[Other|shown text]].";
    List<LinkRef> l = LinkParser.parse(t);
    assertEquals(2, l.size());
    assertEquals("Note", l.get(0).target());
    assertEquals("[[Note]]", t.substring(l.get(0).start(), l.get(0).end()));
    assertEquals("Other", l.get(1).target());
    assertEquals("shown text", l.get(1).display());
    assertEquals("shown text", l.get(1).shownText());
  }

  @Test
  void headingFolderVaultAndCombined() {
    LinkRef r = one("[[ Work Vault : Projects/Plan.html # Goals | the plan ]]");
    assertEquals("Work Vault", r.vaultName());
    assertEquals("Projects/Plan", r.target());
    assertEquals("Goals", r.heading());
    assertEquals("the plan", r.display());
    assertTrue(r.isPathQualified());
    LinkRef h = one("[[#Intro]]");
    assertEquals("", h.target());
    assertEquals("Intro", h.heading());
    assertEquals("Projects/Plan", one("[[Projects\\\\Plan]]").target());
    assertEquals("a/b", one("[[/a//b.txt]]").target());
  }

  @Test
  void nestedUnclosedEscapedAndEmpty() {
    assertEquals("b", one("[[a [[b]] c").target());
    assertEquals("x", one("[[[x]]]").target());
    assertTrue(LinkParser.parse("[[unclosed and more text").isEmpty());
    assertTrue(LinkParser.parse("[[broken\nacross lines]]").isEmpty());
    assertTrue(LinkParser.parse("\\[[not a link]]").isEmpty());
    assertTrue(LinkParser.parse("[[]] [[ ]] [[ | x]]").isEmpty());
    assertTrue(LinkParser.parse("[[" + "x".repeat(LinkParser.MAX_INNER + 5) + "]]").isEmpty());
  }

  @Test
  void multiplePerLineAndUnicode() {
    List<LinkRef> l = LinkParser.parse("[[Café ☕]] [[日本語]][[Emoji 👩‍💻 note]] [[Ünïcode|Ä]]");
    assertEquals(List.of("Café ☕", "日本語", "Emoji 👩‍💻 note", "Ünïcode"), l.stream().map(LinkRef::target).toList());
    assertNull(l.get(0).display());
  }

  @Test
  void formatRoundTrip() {
    String raw = LinkRef.format("V", "a/b", "h", "d");
    LinkRef r = one(raw);
    assertEquals(raw, r.raw());
    assertEquals("V", r.vaultName());
    assertEquals("[[Note]]", LinkRef.format(null, "Note", null, null));
  }

  @Test
  void lineLinksUsePreviouslyInvalidEmptyTargetForm() {
    LinkRef old = one("[[New Skrib#line=12|Read line 12]]");
    assertEquals("line=12", old.heading(), "even line-like headings remain headings");
    assertNull(old.line());
    String raw = "[[|line=12|Work Vault:Folder/New Skrib|Read line 12]]";
    LinkRef line = one(raw);
    assertEquals(12, line.lineNumber());
    assertEquals("Work Vault", line.vaultName());
    assertEquals("Folder/New Skrib", line.target());
    assertNull(line.heading());
    assertEquals(raw, LinkRef.format(line.vaultName(), line.target(), line.heading(), line.display(), line.line()));
    assertEquals("", one("[[|line=1|]]").target());
    assertEquals(0, one("[[|line=2147483648|Note]]").lineNumber());
    assertEquals(0, one("[[|line=-1|Note]]").lineNumber());
    assertNull(LinkParser.parseLiteral("[[|line=12|Note#Heading]]"));
  }

  @Test
  void tagsRule() {
    Set<String> tags = LinkParser.tags("#Project ideas #todo/later, (#x_1) but not#this or a#b\n"
        + "# Heading\n## Sub\ncolour #fff #a0b0c0 #deadbeef #cafe http://x.org/page#frag [[Note#heading]] #123 #-x #tag-");
    assertEquals(Set.of("project", "todo/later", "x_1", "cafe", "tag"), tags);
  }

  @Test
  void codeIsExcludedFromLinksAndTags() {
    String txt = "real [[A]]\n```\n[[InFence]] #fencetag\n```\ninline `[[Code]]` and [[B]] #ok";
    String t = NoteText.extract("n.txt", txt);
    assertEquals(List.of("A", "B"), LinkParser.parse(t).stream().map(LinkRef::target).toList());
    assertEquals(Set.of("ok"), LinkParser.tags(t));
    assertEquals(txt.length(), t.length(), "TXT offsets preserved");
    String html = "<p>[[A]] <code>[[C]]</code></p><pre>[[P]]</pre><p>[[<b>Spl</b>it]] &amp; [[Q&amp;A]]</p>";
    String h = NoteText.extract("n.html", html);
    assertEquals(List.of("A", "Split", "Q&A"), LinkParser.parse(h).stream().map(LinkRef::target).toList());
  }

  @Test
  void htmlExtractionEdgeCases() {
    String h = "<HTML><HEAD><TITLE>[[NotThis]]</TITLE></HEAD><BODY><!-- [[Hidden]] -->"
        + "<P>[[A&#32;B]]&nbsp;[[C&#x44;]] [[Bad&#xFFFFFFF;]] [[x &lt;y&gt;]]</P>"
        + "<CODE>[[InCode]]</CODE>[[Multi\n   space]]<br>[[Next]]<pre>[[Unclosed pre";
    String t = NoteText.extract("n.htm", h);
    assertEquals(List.of("A B", "CD", "Bad&", "x <y>", "Multi space", "Next"), // invalid entity stays literal; its "#" starts a heading
        LinkParser.parse(t).stream().map(LinkRef::target).toList());
    assertEquals("", NoteText.extract("n.html", ""));
    assertEquals("a < b", NoteText.extract("n.html", "a < b"));
  }
}
