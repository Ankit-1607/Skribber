package skrib.links;

/**
 * One internal link occurrence found in a note's text.
 *
 * @param raw the full literal text, e.g. {@code [[Vault:Folder/Note#Heading|Shown]]}
 * @param vaultName explicit vault display name ({@code [[Vault:Note]]}), or null for the same vault
 * @param target note title or vault-relative path (no heading, trimmed; may be "" for {@code [[#Heading]]})
 * @param heading heading part after '#', or null
 * @param display display text after '|', or null
 * @param line original line number token, or null unless this is a line link
 * @param start start offset of {@code raw} in the parsed text
 * @param end end offset (exclusive)
 */
public record LinkRef(String raw, String vaultName, String target, String heading, String display, String line, int start, int end) {

  /** True if the target names a path ("folder/Note") rather than a bare title. */
  public boolean isPathQualified() {
    return target.indexOf('/') >= 0;
  }

  /** Text a reader sees: the display text, else the target (with heading). */
  public String shownText() {
    if (display != null && !display.isBlank()) return display;
    if (line != null) return target + (target.isEmpty() ? "" : " > ") + "line " + line;
    return heading == null ? target : (target.isEmpty() ? heading : target + " > " + heading);
  }

  /** Build the literal link text for the given parts. */
  public static String format(String vaultName, String target, String heading, String display) {
    return format(vaultName, target, heading, display, null);
  }

  public static String format(String vaultName, String target, String heading, String display, String line) {
    StringBuilder sb = new StringBuilder("[[");
    if (line != null) sb.append("|line=").append(line).append('|');
    if (vaultName != null && !vaultName.isBlank()) sb.append(vaultName).append(':');
    sb.append(target);
    if (heading != null) sb.append('#').append(heading);
    if (display != null) sb.append('|').append(display);
    return sb.append("]]").toString();
  }

  /** The 1-based line number, or zero when absent, invalid or too large. */
  public int lineNumber() {
    if (line == null || !line.matches("[0-9]+")) return 0;
    try {
      return Integer.parseInt(line);
    } catch (NumberFormatException ignored) {
      return 0;
    }
  }
}
