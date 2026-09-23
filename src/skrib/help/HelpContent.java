package skrib.help;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline in-app Help. Topics are the Markdown files in {@code docs/help/} (plus
 * {@code docs/TROUBLESHOOTING.md}), packaged unchanged as resources under {@code /skrib/help/}, so the
 * in-app text and the repository docs are the same files. Rendering supports the small Markdown subset
 * the help files use; all text is HTML-escaped first, so topic files cannot inject markup or script.
 */
public final class HelpContent {

  public static final String RESOURCE_DIR = "/skrib/help/";
  public static final String MANIFEST = "topics.txt";
  public static final String SHORTCUTS = "shortcuts";

  public record Topic(String id, String title, String markdown) {
    /** Resource file name for a topic id. */
    public static String fileName(String id) {
      return "troubleshooting".equals(id) ? "TROUBLESHOOTING.md" : id + ".md";
    }
  }

  /** A searchable section: the text under one heading of a topic. */
  public record Section(Topic topic, String heading, String anchor, String text) {}

  public record Hit(Section section, int score, String snippet) {}

  private final List<Topic> topics;
  private final List<Section> sections = new ArrayList<>();

  public HelpContent(List<Topic> topics) {
    this.topics = List.copyOf(topics);
    for (Topic t : this.topics) sections.addAll(sectionsOf(t));
  }

  /**
   * Loads all topics from the class path. The shortcuts topic gets a generated table of the user's
   * current assignments appended ({@code label -> combo}, combo may be blank).
   */
  public static HelpContent load(Map<String, String> shortcutTable) throws IOException {
    List<Topic> out = new ArrayList<>();
    for (String[] e : manifest()) {
      String md = resource(Topic.fileName(e[0]));
      if (SHORTCUTS.equals(e[0])) md = md + "\n" + shortcutsTable(shortcutTable);
      out.add(new Topic(e[0], e[1], md));
    }
    return new HelpContent(out);
  }

  /** Manifest entries {id, title}, in display order. */
  public static List<String[]> manifest() throws IOException {
    List<String[]> out = new ArrayList<>();
    for (String line : resource(MANIFEST).split("\\R")) {
      String l = line.strip();
      if (l.isEmpty() || l.startsWith("#")) continue;
      int bar = l.indexOf('|');
      if (bar < 0) throw new IOException("bad help manifest line: " + l);
      out.add(new String[] {l.substring(0, bar).strip(), l.substring(bar + 1).strip()});
    }
    return out;
  }

  public static String resource(String name) throws IOException {
    try (InputStream in = HelpContent.class.getResourceAsStream(RESOURCE_DIR + name)) {
      if (in == null) throw new IOException("help resource missing: " + name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  static String shortcutsTable(Map<String, String> table) {
    StringBuilder sb = new StringBuilder("## Your shortcuts\n\n| Action | Shortcut |\n|---|---|\n");
    table.forEach((label, combo) -> sb.append("| ").append(label.replace("|", "\\|")).append(" | ")
        .append(combo == null || combo.isBlank() ? "(unassigned)" : "`" + combo.replace("Shortcut", "Ctrl") + "`")
        .append(" |\n"));
    return sb.toString();
  }

  public List<Topic> topics() { return topics; }

  public Optional<Topic> topic(String id) {
    return topics.stream().filter(t -> t.id().equals(id)).findFirst();
  }

  public List<Section> sections() { return Collections.unmodifiableList(sections); }

  // ------------------------------------------------------------------ search

  /** Sections containing every query word (case-insensitive), best first. Empty query: no hits. */
  public List<Hit> search(String query) {
    List<String> words = new ArrayList<>();
    for (String w : query.toLowerCase(Locale.ROOT).split("\\s+")) if (!w.isBlank()) words.add(w);
    if (words.isEmpty()) return List.of();
    List<Hit> hits = new ArrayList<>();
    for (Section s : sections) {
      String head = (s.topic().title() + " " + s.heading()).toLowerCase(Locale.ROOT);
      String body = s.text().toLowerCase(Locale.ROOT);
      int score = 0;
      boolean all = true;
      for (String w : words) {
        boolean inHead = head.contains(w);
        int n = count(body, w);
        if (!inHead && n == 0) {
          all = false;
          break;
        }
        score += (inHead ? 10 : 0) + Math.min(n, 5);
      }
      if (all) hits.add(new Hit(s, score, snippet(s.text(), words.get(0))));
    }
    hits.sort((a, b) -> Integer.compare(b.score(), a.score()));
    return hits;
  }

  private static int count(String hay, String w) {
    int n = 0;
    for (int i = hay.indexOf(w); i >= 0; i = hay.indexOf(w, i + w.length())) n++;
    return n;
  }

  private static String snippet(String text, String word) {
    String flat = text.replaceAll("\\s+", " ").strip();
    int i = flat.toLowerCase(Locale.ROOT).indexOf(word);
    if (i < 0) return flat.length() > 120 ? flat.substring(0, 120) + "…" : flat;
    int from = Math.max(0, i - 50);
    int to = Math.min(flat.length(), i + word.length() + 70);
    return (from > 0 ? "…" : "") + flat.substring(from, to) + (to < flat.length() ? "…" : "");
  }

  static List<Section> sectionsOf(Topic t) {
    List<Section> out = new ArrayList<>();
    String heading = t.title();
    String anchor = "";
    StringBuilder text = new StringBuilder();
    boolean fence = false;
    for (String line : t.markdown().split("\\R")) {
      if (line.startsWith("```")) fence = !fence;
      Matcher m = fence ? null : HEADING.matcher(line);
      if (m != null && m.matches()) {
        if (m.group(1).length() == 1) continue; // the topic title
        if (!text.toString().isBlank() || !anchor.isEmpty()) out.add(new Section(t, heading, anchor, plain(text.toString())));
        heading = m.group(2).strip();
        anchor = slug(heading);
        text.setLength(0);
      } else {
        text.append(line).append('\n');
      }
    }
    if (!text.toString().isBlank()) out.add(new Section(t, heading, anchor, plain(text.toString())));
    return out;
  }

  /** Markdown text to plain searchable text. */
  static String plain(String md) {
    return md.replaceAll("\\[([^\\]]*)]\\([^)]*\\)", "$1").replace("\\|", "|").replaceAll("[*`|#>]", " ")
        .replaceAll("(?m)^\\s*-{3,}\\s*$", " ").replaceAll("(?m)^\\s*[-:| ]{3,}$", " ");
  }

  public static String slug(String heading) {
    return heading.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "-").replaceAll("^-|-$", "");
  }

  // ------------------------------------------------------------------ rendering

  private static final Pattern HEADING = Pattern.compile("^(#{1,4})\\s+(.*)$");
  private static final Pattern BULLET = Pattern.compile("^\\s*[-*]\\s+(.*)$");
  private static final Pattern NUMBERED = Pattern.compile("^\\s*\\d+\\.\\s+(.*)$");
  private static final Pattern TABLE_SEP = Pattern.compile("^\\|?\\s*:?-{3,}:?\\s*(\\|\\s*:?-{3,}:?\\s*)*\\|?\\s*$");
  private static final Pattern INLINE = Pattern.compile(
      "`([^`]+)`|\\*\\*(.+?)\\*\\*|\\*([^*\\s][^*]*?)\\*|\\[([^\\]]+)]\\(([^)\\s]+)\\)");

  /** Renders a topic body to an HTML fragment. Links to other topics use the {@code help:} scheme. */
  public static String toHtml(String md) {
    StringBuilder out = new StringBuilder();
    String[] lines = md.split("\\R", -1);
    StringBuilder para = new StringBuilder();
    String listTag = null;
    for (int i = 0; i < lines.length; i++) {
      String line = lines[i];
      if (line.startsWith("```")) {
        flushPara(out, para);
        listTag = closeList(out, listTag);
        StringBuilder code = new StringBuilder();
        for (i++; i < lines.length && !lines[i].startsWith("```"); i++) code.append(lines[i]).append('\n');
        out.append("<pre><code>").append(esc(code.toString())).append("</code></pre>\n");
        continue;
      }
      Matcher h = HEADING.matcher(line);
      if (h.matches()) {
        flushPara(out, para);
        listTag = closeList(out, listTag);
        int lvl = h.group(1).length();
        String text = h.group(2).strip();
        out.append("<h").append(lvl).append(" id=\"").append(esc(slug(text))).append("\">").append(inline(text))
            .append("</h").append(lvl).append(">\n");
        continue;
      }
      if (line.strip().startsWith("|") && i + 1 < lines.length && TABLE_SEP.matcher(lines[i + 1].strip()).matches()) {
        flushPara(out, para);
        listTag = closeList(out, listTag);
        out.append("<table>\n<thead><tr>");
        for (String c : cells(line)) out.append("<th>").append(inline(c)).append("</th>");
        out.append("</tr></thead>\n<tbody>\n");
        for (i += 2; i < lines.length && lines[i].strip().startsWith("|"); i++) {
          out.append("<tr>");
          for (String c : cells(lines[i])) out.append("<td>").append(inline(c)).append("</td>");
          out.append("</tr>\n");
        }
        i--;
        out.append("</tbody>\n</table>\n");
        continue;
      }
      Matcher b = BULLET.matcher(line);
      Matcher n = NUMBERED.matcher(line);
      boolean isBullet = b.matches();
      boolean isNum = !isBullet && n.matches();
      if (isBullet || isNum) {
        flushPara(out, para);
        String tag = isBullet ? "ul" : "ol";
        if (!tag.equals(listTag)) {
          closeList(out, listTag);
          out.append('<').append(tag).append(">\n");
          listTag = tag;
        }
        StringBuilder item = new StringBuilder((isBullet ? b : n).group(1));
        // continuation lines: indented, non-empty, not a new item
        while (i + 1 < lines.length && lines[i + 1].startsWith("  ") && !lines[i + 1].isBlank()
            && !BULLET.matcher(lines[i + 1]).matches() && !NUMBERED.matcher(lines[i + 1]).matches()) {
          item.append(' ').append(lines[++i].strip());
        }
        out.append("<li>").append(inline(item.toString())).append("</li>\n");
        continue;
      }
      if (line.isBlank()) {
        flushPara(out, para);
        listTag = closeList(out, listTag);
        continue;
      }
      if (listTag != null) listTag = closeList(out, listTag);
      if (para.length() > 0) para.append(' ');
      para.append(line.strip());
    }
    flushPara(out, para);
    closeList(out, listTag);
    return out.toString();
  }

  private static void flushPara(StringBuilder out, StringBuilder para) {
    if (para.length() == 0) return;
    out.append("<p>").append(inline(para.toString())).append("</p>\n");
    para.setLength(0);
  }

  private static String closeList(StringBuilder out, String tag) {
    if (tag != null) out.append("</").append(tag).append(">\n");
    return null;
  }

  static List<String> cells(String row) {
    String r = row.strip();
    if (r.startsWith("|")) r = r.substring(1);
    if (r.endsWith("|") && !r.endsWith("\\|")) r = r.substring(0, r.length() - 1);
    List<String> out = new ArrayList<>();
    StringBuilder cur = new StringBuilder();
    for (int i = 0; i < r.length(); i++) {
      char c = r.charAt(i);
      if (c == '\\' && i + 1 < r.length() && r.charAt(i + 1) == '|') {
        cur.append('|');
        i++;
      } else if (c == '|') {
        out.add(cur.toString().strip());
        cur.setLength(0);
      } else {
        cur.append(c);
      }
    }
    out.add(cur.toString().strip());
    return out;
  }

  /** Inline Markdown on raw text; everything outside recognised markup is escaped. */
  static String inline(String s) {
    StringBuilder out = new StringBuilder();
    Matcher m = INLINE.matcher(s);
    int last = 0;
    while (m.find()) {
      out.append(esc(s.substring(last, m.start())));
      if (m.group(1) != null) out.append("<code>").append(esc(m.group(1))).append("</code>");
      else if (m.group(2) != null) out.append("<strong>").append(inline(m.group(2))).append("</strong>");
      else if (m.group(3) != null) out.append("<em>").append(inline(m.group(3))).append("</em>");
      else out.append(link(m.group(4), m.group(5)));
      last = m.end();
    }
    out.append(esc(s.substring(last)));
    return out.toString();
  }

  /** Only links to other help topics are clickable; anything else is shown as plain text. */
  private static String link(String text, String href) {
    String topic = null;
    if (href.startsWith("help:")) topic = href.substring(5);
    else if (href.matches("[A-Za-z0-9_-]+\\.md(#[A-Za-z0-9_-]+)?")) topic = href.replaceFirst("\\.md", "");
    if (topic == null) return inline(text) + " (" + esc(href) + ")";
    return "<a href=\"help:" + esc(topic) + "\">" + inline(text) + "</a>";
  }

  public static String esc(String s) {
    StringBuilder b = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '<' -> b.append("&lt;");
        case '>' -> b.append("&gt;");
        case '&' -> b.append("&amp;");
        case '"' -> b.append("&quot;");
        case '\'' -> b.append("&#39;");
        default -> b.append(c);
      }
    }
    return b.toString();
  }

  /** Ordered map helper for callers building the shortcuts table. */
  public static Map<String, String> table() { return new LinkedHashMap<>(); }
}
