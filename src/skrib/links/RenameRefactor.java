package skrib.links;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import skrib.notes.NoteStore;

/**
 * Updates links when a note is renamed or moved inside its vault.
 *
 * <p>Typical sequence (all off the FX thread): {@link #plan} (shows the user what will change) →
 * confirmation → {@link #renameNote} or manually: move the file, {@link #apply}, then
 * {@link LinkIndex#rename} and {@link NoteScanner#reindex} for the edited notes.
 *
 * <p>Rules: only links that currently resolve to the renamed note are changed. Vault prefix,
 * heading, line and display text are preserved. A bare-title link stays a bare title if the new title is
 * unique in the vault, otherwise it becomes path-qualified; path-qualified links get the new path.
 * Only exact, contiguous occurrences of the link text outside code and markup are edited; other
 * occurrences (e.g. a link split by formatting tags) are reported as skipped. Applying checks that
 * each file is unchanged since planning, so re-applying a plan is a no-op and external edits are
 * never overwritten.
 */
public final class RenameRefactor {

  /** One link text change inside a note. */
  public record Change(String before, String after, int count) {}

  /** Planned edit of one note. {@code file} is where to write it after the rename. */
  public record FileEdit(NoteKey note, Path file, Path readFrom, String original, String updated, List<Change> changes) {
    public int replaced() {
      return changes.stream().mapToInt(Change::count).sum();
    }
  }

  /** A link occurrence that is not updated automatically. */
  public record Skipped(NoteKey note, String link, String reason) {}

  public record Plan(NoteKey from, NoteKey to, List<FileEdit> edits, List<Skipped> skipped) {
    public int linkCount() {
      return edits.stream().mapToInt(FileEdit::replaced).sum();
    }
  }

  public record ApplyResult(List<NoteKey> written, List<Skipped> skipped) {}

  /** Where edits are written; the app passes one that routes through {@link NoteStore} (backups). */
  @FunctionalInterface
  public interface NoteWriter {
    void write(NoteKey note, Path file, String content) throws IOException;
  }

  private RenameRefactor() {}

  /** Writer that saves through {@link NoteStore#write}, which backs up the previous version first. */
  public static NoteWriter storeWriter(NoteStore store, LinkIndex index) {
    return (note, file, content) -> store.write(index.vault(note.vaultId()).map(LinkIndex.Vault::root).orElse(null), file, content);
  }

  public static Plan plan(LinkIndex index, NoteKey from, NoteKey to) throws IOException {
    if (!from.vaultId().equalsIgnoreCase(to.vaultId())) {
      throw new IllegalArgumentException("moving a note to another vault is not supported by link refactoring");
    }
    LinkIndex.Vault vault = index.vault(to.vaultId()).orElseThrow(() -> new IllegalArgumentException("vault not open"));
    Path newFile = vault.root().resolve(to.relPath().replace('/', java.io.File.separatorChar));
    boolean bareStaysUnique = index.isTitleUnique(to.vaultId(), to.title(), from);

    Map<NoteKey, List<LinkRef>> bySource = new LinkedHashMap<>();
    for (LinkIndex.Link l : index.backlinks(from)) bySource.computeIfAbsent(l.from(), k -> new ArrayList<>()).add(l.ref());

    List<FileEdit> edits = new ArrayList<>();
    List<Skipped> skipped = new ArrayList<>();
    for (Map.Entry<NoteKey, List<LinkRef>> e : bySource.entrySet()) {
      NoteKey src = e.getKey();
      Path readFrom = index.file(src).orElse(null);
      if (readFrom == null || !Files.isRegularFile(readFrom)) {
        e.getValue().forEach(r -> skipped.add(new Skipped(src, r.raw(), "note file not found")));
        continue;
      }
      boolean self = src.equals(from);
      String original = NoteScanner.read(readFrom);
      String fileName = readFrom.getFileName().toString();
      Map<String, Integer> expected = new LinkedHashMap<>();
      Map<String, String> replacement = new LinkedHashMap<>();
      for (LinkRef r : e.getValue()) {
        if (r.target().isEmpty()) continue; // [[#Heading]]: points at itself, nothing to rename
        String target = r.isPathQualified() || !bareStaysUnique ? to.pathWithoutExtension() : to.title();
        String updated = LinkRef.format(r.vaultName(), target, r.heading(), r.display(), r.line());
        if (updated.equals(r.raw())) continue;
        expected.merge(r.raw(), 1, Integer::sum);
        replacement.put(r.raw(), updated);
      }
      if (replacement.isEmpty()) continue;
      List<int[]> protectedRegions = NoteText.protectedRegions(fileName, original);
      boolean html = NoteText.isHtml(fileName);
      String text = original;
      List<Change> changes = new ArrayList<>();
      for (Map.Entry<String, String> rep : replacement.entrySet()) {
        String raw = rep.getKey();
        int found = 0;
        List<String[]> forms = new ArrayList<>();
        forms.add(new String[] {raw, rep.getValue()});
        if (html) {
          String er = escapeText(raw);
          if (!er.equals(raw)) forms.add(new String[] {er, escapeText(rep.getValue())});
        }
        for (String[] f : forms) {
          Replaced res = replaceOutside(text, f[0], f[1], protectedRegions);
          if (res.count > 0) {
            text = res.text;
            protectedRegions = NoteText.protectedRegions(fileName, text);
            found += res.count;
          }
        }
        int want = expected.get(raw);
        if (found > 0) changes.add(new Change(raw, rep.getValue(), found));
        for (int k = found; k < want; k++) {
          skipped.add(new Skipped(src, raw, "link text is split by formatting or encoded differently; edit it by hand"));
        }
      }
      if (!changes.isEmpty()) {
        edits.add(new FileEdit(self ? to : src, self ? newFile : readFrom, readFrom, original, text, List.copyOf(changes)));
      }
    }
    return new Plan(from, to, List.copyOf(edits), List.copyOf(skipped));
  }

  /** Write the planned edits; files changed since planning are skipped (never overwritten). */
  public static ApplyResult apply(Plan plan, NoteWriter writer) throws IOException {
    List<NoteKey> written = new ArrayList<>();
    List<Skipped> skipped = new ArrayList<>();
    for (FileEdit e : plan.edits()) {
      Path f = Files.isRegularFile(e.file()) ? e.file() : e.readFrom();
      if (!Files.isRegularFile(f)) {
        skipped.add(new Skipped(e.note(), "", "note file not found"));
        continue;
      }
      String current = NoteScanner.read(f);
      if (!current.equals(e.original())) {
        skipped.add(new Skipped(e.note(), "", current.equals(e.updated()) ? "already updated" : "note changed since the rename was planned"));
        continue;
      }
      writer.write(e.note(), f, e.updated());
      written.add(e.note());
    }
    return new ApplyResult(written, skipped);
  }

  /**
   * Complete rename: plan, move the file (never replacing an existing file), apply link edits and
   * update the index. Returns the plan that was applied plus the apply result.
   */
  public static ApplyResult renameNote(LinkIndex index, NoteKey from, NoteKey to, NoteWriter writer) throws IOException {
    Plan plan = plan(index, from, to);
    Path src = index.file(from).orElseThrow();
    Path dst = index.file(to).orElseThrow();
    if (dst.getParent() != null) Files.createDirectories(dst.getParent());
    Files.move(src, dst); // fails if dst exists: no overwrite
    ApplyResult result = apply(plan, writer);
    index.rename(from, to);
    for (NoteKey k : result.written()) NoteScanner.reindex(index, k);
    List<Skipped> all = new ArrayList<>(plan.skipped());
    all.addAll(result.skipped());
    return new ApplyResult(result.written(), all);
  }

  /** HTML text-node escaping as written by WebKit (no quote escaping). */
  static String escapeText(String s) {
    return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\u00A0", "&nbsp;");
  }

  private record Replaced(String text, int count) {}

  private static Replaced replaceOutside(String text, String find, String repl, List<int[]> protectedRegions) {
    StringBuilder sb = new StringBuilder();
    int count = 0;
    int pos = 0;
    int idx;
    while ((idx = text.indexOf(find, pos)) >= 0) {
      int end = idx + find.length();
      boolean escaped = idx > 0 && text.charAt(idx - 1) == '\\';
      if (NoteText.inside(protectedRegions, idx, end) || escaped) {
        sb.append(text, pos, end);
      } else {
        sb.append(text, pos, idx).append(repl);
        count++;
      }
      pos = end;
    }
    sb.append(text.substring(pos));
    return new Replaced(sb.toString(), count);
  }
}
