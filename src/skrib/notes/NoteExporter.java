package skrib.notes;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Converts notes between Skrib HTML and portable formats.
 *
 * <ul>
 *   <li>Markdown export: headings, bold/italic, underline (kept as HTML), lists, links,
 *       paragraphs and line breaks. Unsupported markup degrades to plain text.</li>
 *   <li>Plain text export: {@link HtmlText#toPlainText}.</li>
 *   <li>Import: .md / .markdown / .txt become HTML; .html/.htm are imported as-is after a
 *       basic sanity check. Imports never overwrite: callers pick a unique name.</li>
 * </ul>
 */
public final class NoteExporter {
  private static final int MAX_IMPORT_BYTES = 20 * 1024 * 1024;

  private NoteExporter() {}

  public enum Format {
    MARKDOWN(".md"), TEXT(".txt"), HTML(".html");
    public final String extension;
    Format(String ext) { this.extension = ext; }
  }

  public static String export(String html, Format format) {
    return switch (format) {
      case MARKDOWN -> toMarkdown(html);
      case TEXT -> HtmlText.toPlainText(html) + System.lineSeparator();
      case HTML -> html;
    };
  }

  public static String toMarkdown(String html) {
    if (html == null) return "";
    String s = html.replaceAll("(?is)<(script|style|head)[^>]*>.*?</\\1>", "");
    for (int i = 6; i >= 1; i--) {
      s = s.replaceAll("(?is)<h" + i + "[^>]*>(.*?)</h" + i + ">", "\n\n" + "#".repeat(i) + " $1\n\n");
    }
    s = s.replaceAll("(?is)<pre[^>]*>\\s*(?:<code[^>]*>)?(.*?)(?:</code>)?\\s*</pre>", "\n\n```\n$1\n```\n\n");
    s = s.replaceAll("(?is)<code[^>]*>(.*?)</code>", "`$1`");
    s = replaceImages(s);
    s = s.replaceAll("(?is)<(b|strong)(\\s[^>]*)?>(.*?)</\\1>", "**$3**");
    s = s.replaceAll("(?is)<(i|em)(\\s[^>]*)?>(.*?)</\\1>", "*$3*");
    s = replaceLinks(s);
    s = s.replaceAll("(?is)<li[^>]*>(.*?)</li>", "\n- $1");
    s = s.replaceAll("(?is)</?(ul|ol)[^>]*>", "\n");
    s = s.replaceAll("(?i)<br\\s*/?>", "  \n");
    s = s.replaceAll("(?is)</(p|div|blockquote)>", "\n\n");
    s = s.replaceAll("(?is)<(?!/?u\\b)[^>]+>", "");
    s = HtmlText.unescape(s);
    s = s.replaceAll("[ \\t]+\\n", "\n").replaceAll("\\n{3,}", "\n\n");
    return s.strip() + "\n";
  }

  /** {@code <img src alt>} to {@code ![alt](src)}; relative attachment paths stay valid in the export. */
  private static String replaceImages(String s) {
    Matcher m = Pattern.compile("(?is)<img\\b[^>]*>").matcher(s);
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      String tag = m.group();
      Matcher src = Pattern.compile("(?is)\\bsrc\\s*=\\s*\"([^\"]*)\"").matcher(tag);
      Matcher alt = Pattern.compile("(?is)\\balt\\s*=\\s*\"([^\"]*)\"").matcher(tag);
      String rep = src.find() ? "![" + (alt.find() ? alt.group(1) : "") + "](" + src.group(1).replace(" ", "%20") + ")" : "";
      m.appendReplacement(sb, Matcher.quoteReplacement(rep));
    }
    m.appendTail(sb);
    return sb.toString();
  }

  private static String replaceLinks(String s) {
    Matcher m = Pattern.compile("(?is)<a\\s[^>]*href=\"([^\"]*)\"[^>]*>(.*?)</a>").matcher(s);
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      m.appendReplacement(sb, Matcher.quoteReplacement("[" + m.group(2) + "](" + m.group(1) + ")"));
    }
    m.appendTail(sb);
    return sb.toString();
  }

  /** Convert imported content to Skrib HTML. Throws IllegalArgumentException if unsuitable. */
  public static String importToHtml(String fileName, String content) {
    if (content.length() > MAX_IMPORT_BYTES) throw new IllegalArgumentException("File is too large to import (max 20 MB).");
    if (content.indexOf('\0') >= 0) throw new IllegalArgumentException("File looks binary, not text.");
    String lower = fileName.toLowerCase(Locale.ROOT);
    if (lower.endsWith(".html") || lower.endsWith(".htm")) return content;
    if (lower.endsWith(".md") || lower.endsWith(".markdown")) return markdownToHtml(content);
    if (lower.endsWith(".txt")) return textToHtml(content);
    throw new IllegalArgumentException("Unsupported import type. Use .md, .txt or .html.");
  }

  static String textToHtml(String text) {
    StringBuilder body = new StringBuilder();
    for (String para : text.replace("\r\n", "\n").split("\\n{2,}")) {
      if (para.isBlank()) continue;
      body.append("<p>").append(HtmlText.escape(para).replace("\n", "<br>")).append("</p>");
    }
    return wrap(body.toString());
  }

  /** Minimal, safe Markdown subset: headings, lists, bold, italic, links, paragraphs. */
  static String markdownToHtml(String md) {
    StringBuilder out = new StringBuilder();
    boolean inList = false;
    StringBuilder para = new StringBuilder();
    for (String raw : (md.replace("\r\n", "\n") + "\n").split("\n", -1)) {
      String line = raw.stripTrailing();
      Matcher h = Pattern.compile("^(#{1,6})\\s+(.*)$").matcher(line);
      boolean item = line.matches("^\\s*[-*+]\\s+.*");
      if (line.isBlank() || h.matches() || item) {
        if (para.length() > 0) {
          out.append("<p>").append(inline(para.toString().strip())).append("</p>");
          para.setLength(0);
        }
      }
      if (!item && inList && (line.isBlank() || h.matches() || !line.startsWith(" "))) {
        out.append("</ul>");
        inList = false;
      }
      if (h.matches()) {
        int lvl = h.group(1).length();
        out.append("<h").append(lvl).append('>').append(inline(h.group(2))).append("</h").append(lvl).append('>');
      } else if (item) {
        if (!inList) {
          out.append("<ul>");
          inList = true;
        }
        out.append("<li>").append(inline(line.replaceFirst("^\\s*[-*+]\\s+", ""))).append("</li>");
      } else if (!line.isBlank()) {
        if (para.length() > 0) para.append(raw.endsWith("  ") ? "\u0000BR" : " ");
        para.append(line.strip());
      }
    }
    if (inList) out.append("</ul>");
    return wrap(out.toString());
  }

  private static String inline(String s) {
    String e = HtmlText.escape(s);
    e = e.replaceAll("\\*\\*(.+?)\\*\\*", "<b>$1</b>");
    e = e.replaceAll("(?<![*\\w])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![*\\w])", "<i>$1</i>");
    // only allow safe link schemes
    e = e.replaceAll("\\[([^\\]]+)]\\(((?:https?|mailto):[^)\\s]+)\\)", "<a href=\"$2\">$1</a>");
    return e.replace("\u0000BR", "<br>");
  }

  private static String wrap(String body) {
    return "<html dir=\"ltr\"><head></head><body contenteditable=\"true\">" + body + "</body></html>";
  }
}
