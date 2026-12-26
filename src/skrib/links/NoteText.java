package skrib.links;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Text used for link and tag parsing, with code excluded.
 *
 * <p>Code rule: links and tags inside code are ignored. In HTML notes that means the contents of
 * {@code <pre>} and {@code <code>} elements (and {@code <script>}, {@code <style>}, {@code <head>});
 * in plain-text notes fenced blocks between lines starting with {@code ```} and inline
 * {@code `code`} spans on one line.
 */
public final class NoteText {
  private static final Pattern HTML_CODE = Pattern.compile("(?is)<(pre|code|script|style|head)\\b[^>]*>.*?</\\1\\s*>");
  private static final Pattern TAG = Pattern.compile("(?s)<!--.*?-->|<[^>]*>");
  private static final Pattern INLINE_CODE = Pattern.compile("`[^`\\n]+`");

  private NoteText() {}

  public static boolean isHtml(String fileName) {
    String n = fileName.toLowerCase(Locale.ROOT);
    return n.endsWith(".html") || n.endsWith(".htm");
  }

  /** Plain text for parsing. For TXT notes offsets match the source (code is blanked with spaces). */
  public static String extract(String fileName, String source) {
    if (source == null) return "";
    if (isHtml(fileName)) return htmlToText(source);
    return blank(source, plainTextCodeRegions(source));
  }

  /** Search includes code and literal TXT, but excludes non-content HTML such as scripts. */
  public static String forSearch(String fileName, String source) {
    if (source == null) return "";
    return isHtml(fileName) ? htmlToText(source, false) : source;
  }

  /**
   * Regions of {@code source} (start inclusive, end exclusive) where a literal link must NOT be
   * edited: code, and for HTML also markup (tags, comments) so attribute values are never touched.
   */
  public static List<int[]> protectedRegions(String fileName, String source) {
    List<int[]> regions = new ArrayList<>();
    if (isHtml(fileName)) {
      Matcher m = HTML_CODE.matcher(source);
      while (m.find()) regions.add(new int[] {m.start(), m.end()});
      m = TAG.matcher(source);
      while (m.find()) regions.add(new int[] {m.start(), m.end()});
    } else {
      regions.addAll(plainTextCodeRegions(source));
    }
    return regions;
  }

  private static final java.util.Set<String> SKIP = java.util.Set.of("script", "style", "head", "pre", "code", "textarea");
  private static final java.util.Set<String> NON_CONTENT = java.util.Set.of("script", "style", "head", "textarea", "template");
  private static final java.util.Set<String> BLOCK = java.util.Set.of("br", "p", "div", "li", "ul", "ol", "h1", "h2", "h3", "h4",
      "h5", "h6", "tr", "td", "th", "table", "blockquote", "hr", "section", "article", "header", "footer", "body", "html", "dd", "dt");
  private static final java.util.Set<String> SEARCH_BLOCK = java.util.Set.of(
      "pre", "address", "aside", "details", "dialog", "dl", "figure", "figcaption", "form", "main", "nav", "summary");

  /**
   * Single-pass HTML to text for parsing (much cheaper than regex passes on large notes): drops
   * markup and comments, skips code/script/style/head contents, turns block boundaries into line
   * breaks, collapses other whitespace (including source line breaks) like a browser does, and
   * decodes named basics and numeric character references.
   */
  static String htmlToText(String h) {
    return htmlToText(h, true);
  }

  private static String htmlToText(String h, boolean skipCode) {
    int n = h.length();
    StringBuilder sb = new StringBuilder(Math.min(n, 1 << 20));
    int i = 0;
    boolean space = false;
    while (i < n) {
      char c = h.charAt(i);
      if (c == '<') {
        if (h.startsWith("<!--", i)) {
          int e = h.indexOf("-->", i + 4);
          i = e < 0 ? n : e + 3;
          continue;
        }
        int e = h.indexOf('>', i + 1);
        if (e < 0) {
          sb.append(c); // stray '<' in text
          space = false;
          i++;
          continue;
        }
        int k = i + 1;
        boolean closing = k < n && h.charAt(k) == '/';
        if (closing) k++;
        int ns = k;
        while (k < e && Character.isLetterOrDigit(h.charAt(k))) k++;
        String name = h.substring(ns, k).toLowerCase(java.util.Locale.ROOT);
        i = e + 1;
        if (!closing && (skipCode ? SKIP.contains(name) : NON_CONTENT.contains(name)) && h.charAt(e - 1) != '/') {
          int close = indexOfIgnoreCase(h, "</" + name, i);
          i = close < 0 ? n : Math.max(i, h.indexOf('>', close) + 1);
          if (i == 0) i = n;
          space = appendSpace(sb, space);
          continue;
        }
        if (BLOCK.contains(name) || !skipCode && SEARCH_BLOCK.contains(name)) {
          trimTrailingSpace(sb);
          if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
          space = true;
        }
        continue;
      }
      if (c == '&') {
        int semi = h.indexOf(';', i + 1);
        if (semi > i && semi - i <= 10) {
          String ent = h.substring(i + 1, semi);
          int cp = entity(ent);
          if (cp >= 0) {
            if (cp == ' ' || cp == 0xA0) space = appendSpace(sb, space);
            else {
              sb.appendCodePoint(cp);
              space = false;
            }
            i = semi + 1;
            continue;
          }
        }
        sb.append(c);
        space = false;
        i++;
        continue;
      }
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f') {
        space = appendSpace(sb, space);
      } else {
        sb.append(c);
        space = false;
      }
      i++;
    }
    return sb.toString().strip();
  }

  private static boolean appendSpace(StringBuilder sb, boolean space) {
    if (!space && sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append(' ');
    return true;
  }

  private static void trimTrailingSpace(StringBuilder sb) {
    while (sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') sb.setLength(sb.length() - 1);
  }

  private static int entity(String e) {
    switch (e) {
      case "amp": return '&';
      case "lt": return '<';
      case "gt": return '>';
      case "quot": return '"';
      case "apos": case "#39": return '\'';
      case "nbsp": return 0xA0;
      default:
        try {
          int cp = -1;
          if (e.startsWith("#x") || e.startsWith("#X")) cp = Integer.parseInt(e.substring(2), 16);
          else if (e.startsWith("#")) cp = Integer.parseInt(e.substring(1));
          return cp > 0 && cp <= Character.MAX_CODE_POINT && !(cp >= 0xD800 && cp <= 0xDFFF) ? cp : -1;
        } catch (NumberFormatException ex) {
          return -1;
        }
    }
  }

  private static int indexOfIgnoreCase(String h, String needle, int from) {
    int max = h.length() - needle.length();
    for (int i = from; i <= max; i++) {
      i = h.indexOf('<', i);
      if (i < 0 || i > max) return -1;
      if (h.regionMatches(true, i, needle, 0, needle.length())) return i;
    }
    return -1;
  }

  static List<int[]> plainTextCodeRegions(String s) {
    List<int[]> regions = new ArrayList<>();
    int pos = 0;
    int fenceStart = -1;
    while (pos <= s.length()) {
      int nl = s.indexOf('\n', pos);
      int lineEnd = nl < 0 ? s.length() : nl;
      String line = s.substring(pos, lineEnd);
      if (line.stripLeading().startsWith("```")) {
        if (fenceStart < 0) {
          fenceStart = pos;
        } else {
          regions.add(new int[] {fenceStart, lineEnd});
          fenceStart = -1;
        }
      } else if (fenceStart < 0) {
        Matcher m = INLINE_CODE.matcher(line);
        while (m.find()) regions.add(new int[] {pos + m.start(), pos + m.end()});
      }
      if (nl < 0) break;
      pos = nl + 1;
    }
    if (fenceStart >= 0) regions.add(new int[] {fenceStart, s.length()}); // unclosed fence: rest is code
    return regions;
  }

  private static String blank(String s, List<int[]> regions) {
    if (regions.isEmpty()) return s;
    StringBuilder sb = new StringBuilder(s);
    for (int[] r : regions) {
      for (int k = r[0]; k < r[1]; k++) {
        if (sb.charAt(k) != '\n') sb.setCharAt(k, ' ');
      }
    }
    return sb.toString();
  }

  static boolean inside(List<int[]> regions, int start, int end) {
    for (int[] r : regions) {
      if (start < r[1] && end > r[0]) return true;
    }
    return false;
  }
}
