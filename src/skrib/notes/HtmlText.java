package skrib.notes;

import java.util.regex.Pattern;

/** HTML to text helpers shared by word count, search and export. */
public final class HtmlText {
  private static final Pattern SCRIPT_STYLE = Pattern.compile("(?is)<(script|style|head)[^>]*>.*?</\\1>");
  private static final Pattern BREAKS = Pattern.compile("(?i)<br\\s*/?>|</(p|div|li|h[1-6]|tr|blockquote|pre)>");
  private static final Pattern TAGS = Pattern.compile("<[^>]+>");
  private static final Pattern WS = Pattern.compile("[ \\t\\x0B\\f\\r]+");
  private static final Pattern MULTI_NL = Pattern.compile("\\n{3,}");

  private HtmlText() {}

  public static String toPlainText(String html) {
    if (html == null || html.isEmpty()) return "";
    String t = SCRIPT_STYLE.matcher(html).replaceAll("");
    t = BREAKS.matcher(t).replaceAll("\n");
    t = TAGS.matcher(t).replaceAll("");
    t = unescape(t);
    t = WS.matcher(t).replaceAll(" ");
    t = t.replaceAll(" *\\n *", "\n");
    return MULTI_NL.matcher(t).replaceAll("\n\n").strip();
  }

  public static int wordCount(String html) {
    String t = toPlainText(html);
    return t.isBlank() ? 0 : t.split("\\s+").length;
  }

  public static String unescape(String s) {
    return s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&amp;", "&");
  }

  public static String escape(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
  }
}
