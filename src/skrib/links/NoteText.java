package skrib.links;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import skrib.notes.HtmlText;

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
    if (isHtml(fileName)) {
      return HtmlText.toPlainText(HTML_CODE.matcher(source).replaceAll(" "));
    }
    return blank(source, plainTextCodeRegions(source));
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
