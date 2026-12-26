package skrib.notes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Vault scanning, ordering, navigation and search. Pure file-system logic (no JavaFX) so it can
 * be unit-tested and run on a background thread.
 */
public final class NoteIndex {
  public enum Sort { NAME, NAME_DESC, MODIFIED }

  /** A node of the vault tree. */
  public record Node(Path path, boolean directory, List<Node> children) {
    public String name() { return path.getFileName().toString(); }
  }

  public record SearchHit(Path path, boolean nameMatch, String snippet, String query) {}

  private NoteIndex() {}

  /** Scan the vault into a sorted tree. Pinned notes sort first within their folder. */
  public static Node scan(Path vault, Sort sort, Set<Path> pinned) throws IOException {
    return scanDir(vault, sort, pinned, 0);
  }

  private static Node scanDir(Path dir, Sort sort, Set<Path> pinned, int depth) throws IOException {
    List<Node> children = new ArrayList<>();
    if (depth < 32) { // guard against junction loops
      List<Path> entries;
      try (Stream<Path> s = Files.list(dir)) {
        entries = s.filter(p -> !NoteFiles.isHidden(p)).toList();
      }
      for (Path p : entries) {
        if (Files.isDirectory(p)) children.add(scanDir(p, sort, pinned, depth + 1));
        else children.add(new Node(p, false, List.of()));
      }
      children.sort(comparator(sort, pinned));
    }
    return new Node(dir, true, children);
  }

  private static Comparator<Node> comparator(Sort sort, Set<Path> pinned) {
    Comparator<Node> dirsFirst = Comparator.comparing(n -> !n.directory());
    Comparator<Node> pinnedFirst = Comparator.comparing(n -> !pinned.contains(n.path().toAbsolutePath().normalize()));
    Comparator<Node> byName = Comparator.comparing(n -> n.name().toLowerCase(Locale.ROOT));
    Comparator<Node> order = switch (sort) {
      case NAME -> byName;
      case NAME_DESC -> byName.reversed();
      case MODIFIED -> {
        // Each entry's timestamp is read at most once per directory sort.
        Map<Path, FileTime> times = new HashMap<>();
        yield Comparator.comparing((Node n) -> times.computeIfAbsent(n.path(), NoteIndex::modified))
            .reversed().thenComparing(byName);
      }
    };
    return dirsFirst.thenComparing(pinnedFirst).thenComparing(order);
  }

  private static FileTime modified(Path p) {
    try {
      return Files.getLastModifiedTime(p);
    } catch (IOException e) {
      return FileTime.fromMillis(0);
    }
  }

  /** Depth-first list of note files in display order (used for next/previous navigation). */
  public static List<Path> flattenNotes(Node root) {
    List<Path> out = new ArrayList<>();
    collect(root, out);
    return out;
  }

  private static void collect(Node n, List<Path> out) {
    for (Node c : n.children()) {
      if (c.directory()) collect(c, out);
      else if (NoteFiles.isNote(c.path())) out.add(c.path());
    }
  }

  /**
   * Next/previous note in vault order, crossing folder boundaries. With no current note,
   * returns the first (next) or last (previous) note. Returns null at either end (no wrap).
   */
  public static Path neighbour(List<Path> notes, Path current, int direction) {
    if (notes.isEmpty()) return null;
    if (current == null) return direction > 0 ? notes.get(0) : notes.get(notes.size() - 1);
    Path cur = current.toAbsolutePath().normalize();
    int idx = -1;
    for (int i = 0; i < notes.size(); i++) {
      if (notes.get(i).toAbsolutePath().normalize().equals(cur)) {
        idx = i;
        break;
      }
    }
    if (idx < 0) return direction > 0 ? notes.get(0) : notes.get(notes.size() - 1);
    int next = idx + Integer.signum(direction);
    return next >= 0 && next < notes.size() ? notes.get(next) : null;
  }

  /**
   * Case-insensitive search over note names and contents (HTML stripped). Cancellable through
   * {@code cancelled}; reads are capped per file to keep the search fast on huge notes.
   */
  public static List<SearchHit> search(Collection<Path> notes, String query, NoteStore store, BooleanSupplier cancelled, int limit) {
    List<SearchHit> hits = new ArrayList<>();
    String originalQuery = query.replaceAll("(?U)^\\s+|\\s+$", "").replace("\r\n", "\n").replace('\r', '\n');
    if (originalQuery.isEmpty()) return hits;
    String pattern = java.util.Arrays.stream(originalQuery.split("(?U)\\s+"))
        .map(java.util.regex.Pattern::quote).collect(java.util.stream.Collectors.joining("\\s+"));
    var matchQuery = java.util.regex.Pattern.compile(pattern, java.util.regex.Pattern.CASE_INSENSITIVE
        | java.util.regex.Pattern.UNICODE_CASE | java.util.regex.Pattern.UNICODE_CHARACTER_CLASS);
    for (Path p : notes) {
      if (cancelled.getAsBoolean() || hits.size() >= limit) break;
      boolean nameMatch = matchQuery.matcher(p.getFileName().toString()).find();
      String snippet = "";
      try {
        if (Files.size(p) <= 5_000_000) {
          String text = skrib.links.NoteText.forSearch(p.getFileName().toString(), store.read(p));
          var match = matchQuery.matcher(text);
          if (match.find()) {
            int from = Math.max(0, match.start() - 30);
            int to = Math.min(text.length(), match.end() + 50);
            if (from > 0 && Character.isLowSurrogate(text.charAt(from))) from--;
            if (to < text.length() && Character.isLowSurrogate(text.charAt(to))) to++;
            snippet = (from > 0 ? "…" : "") + text.substring(from, to).replaceAll("\\R", " ")
                + (to < text.length() ? "…" : "");
          }
        }
      } catch (IOException ignored) {
        // unreadable file: name match only
      }
      if (nameMatch || !snippet.isEmpty()) hits.add(new SearchHit(p, nameMatch, snippet, originalQuery));
    }
    hits.sort(Comparator.comparing((SearchHit h) -> !h.nameMatch()));
    return hits;
  }

}
