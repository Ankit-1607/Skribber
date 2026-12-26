package skrib.links;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Parses internal links and tags from a note's plain text (see {@link NoteText}, which already
 * blanks code blocks). Pure and thread-safe.
 *
 * <h2>Link rules</h2>
 * <ul>
 *   <li>{@code [[target]]}, {@code [[target|display]]}, {@code [[target#heading]]},
 *       {@code [[folder/target]]}, {@code [[Vault Name:target]]} and combinations.</li>
 *   <li>{@code [[|line=12|target|display]]} is a line link. Its reserved leading pipe had an
 *       empty target under the old grammar, so no existing heading is reinterpreted.</li>
 *   <li>A link lives on one line and its inner text is at most {@value #MAX_INNER} characters.</li>
 *   <li>Unclosed or nested brackets: the innermost {@code [[...]]} wins ({@code [[a [[b]]} is
 *       a link to {@code b}).</li>
 *   <li>{@code \[[...]]} (backslash immediately before) is not a link.</li>
 *   <li>The first {@code |} separates the display text; within the part before it the first
 *       {@code :} separates the vault name and the first {@code #} separates the heading.
 *       Every part is trimmed. A note extension on the target ({@code .html}, {@code .htm},
 *       {@code .txt}) is removed; {@code \} becomes {@code /}.</li>
 *   <li>Empty links ({@code [[]]}, {@code [[ | x]]}) are ignored. {@code [[#Heading]]} is a link to
 *       the current note (empty target).</li>
 * </ul>
 */
public final class LinkParser {
  public static final int MAX_INNER = 300;

  /**
   * Tag rule: {@code #} at the start of the text or after whitespace or one of {@code ( [ , ; !}
   * followed by a letter or {@code _}, then letters, digits, {@code _ - /}. A trailing {@code / -}
   * is dropped. Pure hex colours of length 3, 6 or 8 ({@code #fff}, {@code #a0b0c0}) are not tags.
   * Markdown/TXT headings ({@code # Title}) are excluded because a space follows the {@code #};
   * URL fragments ({@code page#part}) because a non-space precedes it. Tags are case-insensitive
   * and returned lower-cased.
   */
  private static final Pattern HEX = Pattern.compile("(?i)[0-9a-f]{3}|[0-9a-f]{6}|[0-9a-f]{8}");

  private LinkParser() {}

  public static List<LinkRef> parse(String text) {
    List<LinkRef> out = new ArrayList<>();
    if (text == null || text.length() < 4) return out;
    int i = 0;
    int n = text.length();
    while (i < n - 3) {
      int open = text.indexOf("[[", i);
      if (open < 0) break;
      if (open > 0 && text.charAt(open - 1) == '\\') {
        i = open + 2;
        continue;
      }
      while (open + 2 < n && text.charAt(open + 2) == '[') open++; // "[[[x]]]": innermost brackets
      // innermost: restart at a later "[[" before the closing "]]"
      int innerStart = open + 2;
      int j = innerStart;
      int close = -1;
      boolean restart = false;
      while (j < n - 1) {
        char c = text.charAt(j);
        if (c == '\n' || c == '\r' || j - innerStart > MAX_INNER) break;
        if (c == '[' && text.charAt(j + 1) == '[') {
          restart = true;
          break;
        }
        if (c == ']' && text.charAt(j + 1) == ']') {
          close = j;
          break;
        }
        j++;
      }
      if (restart) {
        i = j;
        continue;
      }
      if (close < 0) {
        i = open + 2;
        continue;
      }
      LinkRef ref = build(text.substring(open, close + 2), text.substring(innerStart, close), open, close + 2);
      if (ref != null) out.add(ref);
      i = close + 2;
    }
    return out;
  }

  private static LinkRef build(String raw, String inner, int start, int end) {
    String line = null;
    if (inner.startsWith("|line=")) {
      int separator = inner.indexOf('|', 6);
      if (separator < 0) return null;
      line = inner.substring(6, separator).trim();
      inner = inner.substring(separator + 1);
    }
    String main = inner;
    String display = null;
    int bar = inner.indexOf('|');
    if (bar >= 0) {
      main = inner.substring(0, bar);
      display = inner.substring(bar + 1).trim();
      if (display.isEmpty()) display = null;
    }
    String vault = null;
    int colon = main.indexOf(':');
    if (colon >= 0) {
      vault = main.substring(0, colon).trim();
      main = main.substring(colon + 1);
      if (vault.isEmpty()) vault = null;
    }
    String heading = null;
    int hash = main.indexOf('#');
    if (hash >= 0) {
      if (line != null) return null;
      heading = main.substring(hash + 1).trim();
      main = main.substring(0, hash);
    }
    String target = normalizeTarget(main);
    if (target.isEmpty() && line == null && (heading == null || heading.isEmpty())) return null;
    return new LinkRef(raw, vault, target, heading, display, line, start, end);
  }

  /** Parse an exact link, without allowing nested syntax to select an inner link instead. */
  public static LinkRef parseLiteral(String raw) {
    List<LinkRef> refs = parse(raw);
    return refs.size() == 1 && refs.get(0).raw().equals(raw) ? refs.get(0) : null;
  }

  /** Trim, '\' to '/', drop leading '/', collapse repeated '/', remove a note extension. */
  public static String normalizeTarget(String t) {
    String s = t.trim().replace('\\', '/');
    while (s.startsWith("/")) s = s.substring(1);
    s = s.replaceAll("/{2,}", "/");
    s = s.replaceAll("\\s*/\\s*", "/");
    String lower = s.toLowerCase(Locale.ROOT);
    for (String ext : skrib.notes.NoteFiles.NOTE_EXTENSIONS) {
      if (lower.endsWith(ext) && s.length() > ext.length()) return s.substring(0, s.length() - ext.length()).trim();
    }
    return s;
  }

  /** Tags in {@code text} (see rule above); link text is excluded. */
  public static Set<String> tags(String text) {
    Set<String> tags = new LinkedHashSet<>();
    if (text == null || text.indexOf('#') < 0) return tags;
    String t = blankLinks(text);
    int n = t.length();
    int i = t.indexOf('#');
    while (i >= 0) {
      boolean startOk = i == 0 || isTagBoundary(t.charAt(i - 1));
      int j = i + 1;
      if (startOk && j < n && (Character.isLetter(t.codePointAt(j)) || t.charAt(j) == '_')) {
        while (j < n) {
          int cp = t.codePointAt(j);
          if (Character.isLetterOrDigit(cp) || cp == '_' || cp == '-' || cp == '/') j += Character.charCount(cp);
          else break;
        }
        String tag = t.substring(i + 1, j);
        int end = tag.length();
        while (end > 0 && (tag.charAt(end - 1) == '/' || tag.charAt(end - 1) == '-')) end--;
        tag = tag.substring(0, end);
        if (!tag.isEmpty() && !HEX.matcher(tag).matches()) tags.add(tag.toLowerCase(Locale.ROOT));
      }
      i = t.indexOf('#', Math.max(j, i + 1));
    }
    return tags;
  }

  private static boolean isTagBoundary(char c) {
    return Character.isWhitespace(c) || c == '(' || c == '[' || c == ',' || c == ';' || c == '!';
  }

  private static String blankLinks(String text) {
    List<LinkRef> links = parse(text);
    if (links.isEmpty()) return text;
    StringBuilder sb = new StringBuilder(text);
    for (LinkRef l : links) {
      for (int k = l.start(); k < l.end(); k++) sb.setCharAt(k, ' ');
    }
    return sb.toString();
  }
}
