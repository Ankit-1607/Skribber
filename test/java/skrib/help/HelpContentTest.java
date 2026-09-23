package skrib.help;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import skrib.settings.Shortcuts;

class HelpContentTest {

  private static Map<String, String> defaultShortcuts() {
    Map<String, String> m = new LinkedHashMap<>();
    Shortcuts.LABELS.forEach((id, label) -> m.put(label, Shortcuts.DEFAULTS.getOrDefault(id, "")));
    return m;
  }

  /** The packaged help is byte-identical to the repository docs: one source, no drift. */
  @Test
  void packagedHelpIsTheRepositoryDocs() throws Exception {
    List<String[]> manifest = HelpContent.manifest();
    assertTrue(manifest.size() >= 8, "manifest topics");
    assertEquals(Files.readString(Path.of("docs/help/topics.txt")), HelpContent.resource(HelpContent.MANIFEST));
    for (String[] e : manifest) {
      String file = HelpContent.Topic.fileName(e[0]);
      Path repo = "TROUBLESHOOTING.md".equals(file) ? Path.of("docs", file) : Path.of("docs/help", file);
      assertTrue(Files.exists(repo), "repo doc for topic " + e[0]);
      assertEquals(Files.readString(repo), HelpContent.resource(file), "packaged copy of " + repo + " is stale");
    }
    // every help file in the folder is listed (no orphan topics)
    Set<String> listed = manifest.stream().map(e -> HelpContent.Topic.fileName(e[0])).collect(Collectors.toSet());
    try (var files = Files.list(Path.of("docs/help"))) {
      for (Path p : files.filter(p -> p.toString().endsWith(".md")).toList()) {
        assertTrue(listed.contains(p.getFileName().toString()), "unlisted help file " + p);
      }
    }
  }

  @Test
  void topicLinksResolveAndHelpHasNoExternalUrls() throws Exception {
    HelpContent c = HelpContent.load(defaultShortcuts());
    Pattern link = Pattern.compile("\\[[^\\]]+]\\(([^)]+)\\)");
    for (HelpContent.Topic t : c.topics()) {
      assertFalse(t.markdown().contains("http://") || t.markdown().contains("https://"), t.id() + " links to the web");
      Matcher m = link.matcher(t.markdown());
      while (m.find()) {
        String target = m.group(1).replaceFirst("^help:", "").replaceFirst("\\.md", "").replaceFirst("#.*", "");
        assertTrue(c.topic(target).isPresent(), t.id() + " links to unknown topic " + m.group(1));
      }
      assertTrue(t.markdown().startsWith("# "), t.id() + " starts with a title");
    }
  }

  @Test
  void shortcutsTopicReflectsCurrentAssignments() throws Exception {
    Map<String, String> s = defaultShortcuts();
    String saveLabel = Shortcuts.LABELS.get(Shortcuts.SAVE);
    s.put(saveLabel, "Shortcut+Alt+S");
    s.put(Shortcuts.LABELS.get(Shortcuts.GRAPH), "");
    HelpContent c = HelpContent.load(s);
    String md = c.topic(HelpContent.SHORTCUTS).orElseThrow().markdown();
    for (String label : Shortcuts.LABELS.values()) assertTrue(md.contains("| " + label + " |"), label);
    assertTrue(md.contains("| " + saveLabel + " | `Ctrl+Alt+S` |"));
    assertTrue(md.contains("| " + Shortcuts.LABELS.get(Shortcuts.GRAPH) + " | (unassigned) |"));
    assertTrue(HelpContent.toHtml(md).contains("<td><code>Ctrl+Alt+S</code></td>"));
  }

  @Test
  void renderingEscapesEverythingAndSupportsTheSubset() {
    String html = HelpContent.toHtml("""
        # Title <script>alert(1)</script>

        Text with **bold**, *em*, `<code>` and [web](https://example.com) and [topic](help:vaults).
        Second line & more.

        - one
          continued
        - two

        1. first
        2. second

        | A | B |
        |---|---|
        | `[[Note\\|shown]]` | <img src=x onerror=alert(1)> |

        ```
        <b>raw</b>
        ```
        """);
    assertFalse(html.contains("<script>"), html);
    assertFalse(html.contains("<img"), html);
    assertTrue(html.contains("<h1 id=\"title-script-alert-1-script\">Title &lt;script&gt;alert(1)&lt;/script&gt;</h1>"), html);
    assertTrue(html.contains("<strong>bold</strong>") && html.contains("<em>em</em>"));
    assertTrue(html.contains("<code>&lt;code&gt;</code>"));
    assertTrue(html.contains("web (https://example.com)"), "external links are not clickable");
    assertTrue(html.contains("<a href=\"help:vaults\">topic</a>"));
    assertTrue(html.contains("<p>Text with") && html.contains("Second line &amp; more.</p>"));
    assertTrue(html.contains("<ul>\n<li>one continued</li>\n<li>two</li>\n</ul>"), html);
    assertTrue(html.contains("<ol>\n<li>first</li>\n<li>second</li>\n</ol>"), html);
    assertTrue(html.contains("<td><code>[[Note|shown]]</code></td>"), html);
    assertTrue(html.contains("<pre><code>&lt;b&gt;raw&lt;/b&gt;\n</code></pre>"), html);
  }

  @Test
  void searchFindsSectionsRanksHeadingsAndRequiresAllWords() throws Exception {
    HelpContent c = HelpContent.load(defaultShortcuts());
    List<HelpContent.Hit> hits = c.search("attachments");
    assertFalse(hits.isEmpty());
    assertTrue(hits.stream().anyMatch(h -> h.section().topic().id().equals("editor") && h.section().anchor().equals("images")));
    assertTrue(hits.get(0).snippet().toLowerCase().contains("attachments"));

    List<HelpContent.Hit> mirrored = c.search("MIRRORED camera");
    assertFalse(mirrored.isEmpty());
    assertEquals("gestures", mirrored.get(0).section().topic().id());

    assertTrue(c.search("zzzz-nothing").isEmpty());
    assertTrue(c.search("   ").isEmpty());
    // the heading match outranks a body-only match
    List<HelpContent.Hit> backups = c.search("backups");
    assertEquals("backups", backups.get(0).section().anchor());
  }

  /** Settings paths quoted in help ("Settings › Tab") name real Settings tabs. */
  @Test
  void settingsTabsNamedInHelpExist() throws Exception {
    String src = Files.readString(Path.of("src/skrib/ui/SettingsDialog.java"));
    Set<String> tabs = new java.util.HashSet<>();
    Matcher tm = Pattern.compile("tab\\(\"([^\"]+)\"").matcher(src);
    while (tm.find()) tabs.add(tm.group(1));
    assertTrue(tabs.size() >= 4, "settings tabs parsed: " + tabs);
    List<String> bad = new ArrayList<>();
    for (HelpContent.Topic t : HelpContent.load(defaultShortcuts()).topics()) {
      Matcher m = Pattern.compile("Settings › ([^›*\\n]+?)(?: ›|\\*)").matcher(t.markdown());
      while (m.find()) if (!tabs.contains(m.group(1).strip())) bad.add(t.id() + ": " + m.group(1));
    }
    assertTrue(bad.isEmpty(), "unknown settings tabs in help: " + bad + " (known " + tabs + ")");
  }
}
