package skrib.links;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * In-memory index of notes, their links and tags across all open vaults.
 *
 * <p>Thread-safe (read/write lock); intended to be built and updated off the JavaFX thread.
 * Resolutions are cached and updated incrementally: changing a note's text re-resolves only that
 * note; adding, removing or renaming a note re-resolves only notes whose links mention the affected
 * titles; opening or closing a vault re-resolves explicit cross-vault links to it.
 *
 * <p>Resolution rules (see docs/LINKS.md):
 * <ol>
 *   <li>Vault: an explicit {@code [[Vault:...]]} prefix is matched against open vault display names,
 *       case-insensitively; no match is {@link Resolution.VaultNotOpen}. Otherwise the source
 *       note's vault.</li>
 *   <li>Path-qualified targets ({@code folder/Note}) match the vault-relative path without
 *       extension exactly, else as a path suffix.</li>
 *   <li>Bare titles match note titles in that vault, case-insensitively.</li>
 *   <li>Several matches: a single match in the source note's folder wins; then the shortest path
 *       (fewest folders, then fewest characters). A remaining tie is {@link Resolution.Ambiguous}.</li>
 *   <li>{@code [[#Heading]]} (empty target) points to the source note itself.</li>
 * </ol>
 */
public final class LinkIndex {

  /** An open vault. */
  public record Vault(String id, String name, Path root) {}

  /** Indexed state of one note. */
  public record NoteInfo(NoteKey key, List<LinkRef> links, Set<String> tags) {
    public NoteInfo {
      links = List.copyOf(links);
      tags = Set.copyOf(tags);
    }

    public String title() {
      return key.title();
    }
  }

  /** A link occurrence with its current resolution. */
  public record Link(NoteKey from, LinkRef ref, Resolution resolution) {}

  /** Why a link is listed in the broken-link view. */
  public enum Reason {
    /** No such note. */
    UNRESOLVED,
    /** Several equally good targets. */
    AMBIGUOUS,
    /** Several open vaults share the same display name. */
    AMBIGUOUS_VAULT,
    /** Resolved, but other notes share the title (informational). */
    DUPLICATE_TITLE,
    /** Explicit link into a vault that is not open (informational, not broken). */
    VAULT_NOT_OPEN
  }

  /** Entry of the broken-link view. */
  public record BrokenLink(NoteKey from, LinkRef ref, Reason reason, List<NoteKey> candidates) {
    public boolean isBroken() {
      return reason == Reason.UNRESOLVED || reason == Reason.AMBIGUOUS || reason == Reason.AMBIGUOUS_VAULT;
    }
  }

  /** Autocomplete suggestion; {@code linkText} is what to insert between the brackets. */
  public record Suggestion(NoteKey key, String title, String vaultName, String linkText) {}

  /** Resolved edge between two notes with the number of link occurrences. */
  public record Edge(NoteKey from, NoteKey to, int count) {}

  /** Consistent copy of the index for graph building. */
  public record Snapshot(List<Vault> vaults, List<NoteInfo> notes, List<Edge> edges, List<BrokenLink> problems) {}

  private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
  private final Map<String, Vault> vaults = new LinkedHashMap<>(); // key: lower id
  private final Map<NoteKey, NoteInfo> notes = new HashMap<>();
  private final Map<String, Set<NoteKey>> byTitle = new HashMap<>(); // vault|title
  private final Map<String, Set<NoteKey>> byPath = new HashMap<>(); // vault|path-without-ext
  private final Map<NoteKey, List<Link>> resolved = new HashMap<>();
  private final Map<NoteKey, Set<NoteKey>> backrefs = new HashMap<>(); // target -> sources
  private final Map<String, Set<NoteKey>> referencers = new HashMap<>(); // "t:"+title | "v:"+vault -> sources
  private long version;

  // ------------------------------------------------------------------ vaults
  /** Register (or update) an open vault. Re-resolves cross-vault links that name it. */
  public void openVault(String id, String name, Path root) {
    write(() -> {
      Vault old = vaults.put(lower(id), new Vault(id, name, root));
      Set<NoteKey> affected = new HashSet<>(refs("v:" + lower(name)));
      if (old != null) affected.addAll(refs("v:" + lower(old.name())));
      reresolve(affected);
    });
  }

  /** Close a vault: its notes leave the index; links to it become {@link Resolution.VaultNotOpen}. */
  public void closeVault(String id) {
    write(() -> {
      Vault v = vaults.remove(lower(id));
      if (v == null) return;
      List<NoteKey> keys = notes.keySet().stream().filter(k -> k.vaultId().equalsIgnoreCase(id)).toList();
      Set<NoteKey> affected = new HashSet<>();
      for (NoteKey k : keys) affected.addAll(removeInternal(k));
      affected.addAll(refs("v:" + lower(v.name())));
      reresolve(affected);
    });
  }

  public List<Vault> vaults() {
    return read(() -> List.copyOf(vaults.values()));
  }

  public Optional<Vault> vault(String id) {
    return read(() -> Optional.ofNullable(vaults.get(lower(id))));
  }

  /** Absolute file of a note in an open vault. */
  public Optional<Path> file(NoteKey key) {
    return vault(key.vaultId()).map(v -> v.root().resolve(key.relPath().replace('/', java.io.File.separatorChar)));
  }

  // ------------------------------------------------------------------ notes
  /** Add or update one note from its parse text ({@link NoteText#extract}). */
  public void put(NoteKey key, String parseText) {
    NoteInfo info = parse(key, parseText);
    write(() -> reresolve(putInternal(info)));
  }

  /** Bulk add/update (e.g. after scanning a vault); resolves everything once at the end. */
  public void putAll(Collection<NoteInfo> infos) {
    write(() -> {
      for (NoteInfo i : infos) putInternal(i);
      reresolve(new HashSet<>(notes.keySet()));
    });
  }

  /** Parse a note's text into an entry without touching the index (for {@link #putAll}). */
  public static NoteInfo parse(NoteKey key, String parseText) {
    return new NoteInfo(key, LinkParser.parse(parseText).stream().filter(r -> r.line() == null || r.lineNumber() > 0).toList(),
        LinkParser.tags(parseText));
  }

  public void remove(NoteKey key) {
    write(() -> reresolve(removeInternal(key)));
  }

  /** A note was renamed or moved: keeps its links/tags under the new key. */
  public void rename(NoteKey from, NoteKey to) {
    write(() -> {
      NoteInfo old = notes.get(from);
      if (old == null) return;
      Set<NoteKey> affected = new HashSet<>(removeInternal(from));
      affected.addAll(putInternal(new NoteInfo(to, old.links(), old.tags())));
      affected.remove(from);
      reresolve(affected);
    });
  }

  /** Keys of all indexed notes of one vault (sorted). */
  public List<NoteKey> notesIn(String vaultId) {
    return read(() -> sorted(notes.keySet().stream().filter(k -> k.vaultId().equalsIgnoreCase(vaultId)).toList()));
  }

  public boolean contains(NoteKey key) {
    return read(() -> notes.containsKey(key));
  }

  public Optional<NoteInfo> note(NoteKey key) {
    return read(() -> Optional.ofNullable(notes.get(key)));
  }

  public int size() {
    return read(notes::size);
  }

  /** Monotonic change counter (for UI caches). */
  public long version() {
    return read(() -> version);
  }

  public Set<String> tags(NoteKey key) {
    return read(() -> notes.containsKey(key) ? notes.get(key).tags() : Set.of());
  }

  /** All tags with the number of notes using them. */
  public Map<String, Integer> allTags() {
    return read(() -> {
      Map<String, Integer> m = new java.util.TreeMap<>();
      for (NoteInfo i : notes.values()) i.tags().forEach(t -> m.merge(t, 1, Integer::sum));
      return m;
    });
  }

  // ------------------------------------------------------------------ queries
  public List<Link> outgoing(NoteKey key) {
    return read(() -> List.copyOf(resolved.getOrDefault(key, List.of())));
  }

  /** Notes whose links resolve to {@code key}, with the link occurrences. */
  public List<Link> backlinks(NoteKey key) {
    return read(() -> {
      List<Link> out = new ArrayList<>();
      for (NoteKey src : sorted(backrefs.getOrDefault(key, Set.of()))) {
        for (Link l : resolved.getOrDefault(src, List.of())) {
          if (l.resolution() instanceof Resolution.Resolved r && r.target().equals(key)) out.add(l);
        }
      }
      return out;
    });
  }

  public Resolution resolve(LinkRef ref, NoteKey from) {
    return read(() -> resolveInternal(ref, from));
  }

  /** Broken (unresolved, ambiguous) and informational (duplicate title, vault not open) links. */
  public List<BrokenLink> problems() {
    return read(this::problemsInternal);
  }

  /** True if exactly {@code except} (or nothing) uses {@code title} in the vault. */
  public boolean isTitleUnique(String vaultId, String title, NoteKey except) {
    return read(() -> {
      Set<NoteKey> s = byTitle.getOrDefault(lower(vaultId) + "|" + lower(title), Set.of());
      return s.stream().allMatch(k -> k.equals(except));
    });
  }

  /** Title autocomplete: prefix matches before word/substring matches, same vault first. */
  public List<Suggestion> suggest(String query, String vaultId, int limit) {
    return suggest(query, new NoteKey(vaultId, "__link_origin__.txt"), limit);
  }

  public List<Suggestion> suggest(String query, NoteKey from, int limit) {
    String q = lower(query == null ? "" : query.trim());
    String vaultId = from.vaultId();
    return read(() -> {
      record Scored(NoteKey k, int score) {}
      List<Scored> scored = new ArrayList<>();
      for (NoteKey k : notes.keySet()) {
        String t = lower(k.title());
        Vault v = vaults.get(lower(k.vaultId()));
        String path = lower(k.pathWithoutExtension());
        int s;
        if (q.isEmpty() || t.startsWith(q)) s = 0;
        else if (path.startsWith(q) || (v != null
            && (lower(v.name() + ":" + path).startsWith(q) || lower(v.name() + ":" + t).startsWith(q)))) s = 0;
        else if (t.contains(" " + q) || t.contains("-" + q) || t.contains("_" + q)) s = 1;
        else if (t.contains(q) || lower(k.pathWithoutExtension()).contains(q)) s = 2;
        else continue;
        if (!k.vaultId().equalsIgnoreCase(vaultId)) s += 3;
        scored.add(new Scored(k, s));
      }
      scored.sort(Comparator.comparingInt(Scored::score).thenComparingInt(x -> x.k().title().length())
          .thenComparing(x -> lower(x.k().title())).thenComparing(x -> x.k()));
      List<Suggestion> out = new ArrayList<>();
      for (Scored s : scored) {
        if (out.size() >= limit) break;
        NoteKey k = s.k();
        Vault v = vaults.get(lower(k.vaultId()));
        String vaultName = v == null ? k.vaultId() : v.name();
        boolean unique = byTitle.getOrDefault(lower(k.vaultId()) + "|" + lower(k.title()), Set.of()).size() <= 1;
        String target = unique ? k.title() : k.pathWithoutExtension();
        String text = k.vaultId().equalsIgnoreCase(vaultId) ? target : vaultName + ":" + target;
        LinkRef ref = LinkParser.parseLiteral("[[" + text + "]]");
        if (ref == null || !(resolveInternal(ref, from) instanceof Resolution.Resolved r) || !r.target().equals(k)) continue;
        out.add(new Suggestion(k, k.title(), vaultName, text));
      }
      return out;
    });
  }

  public Snapshot snapshot() {
    return read(() -> {
      Map<String, Edge> edges = new LinkedHashMap<>();
      for (NoteKey src : sorted(resolved.keySet())) {
        for (Link l : resolved.get(src)) {
          if (l.resolution() instanceof Resolution.Resolved r) {
            String id = src.id() + ">" + r.target().id();
            Edge e = edges.get(id);
            edges.put(id, new Edge(src, r.target(), e == null ? 1 : e.count() + 1));
          }
        }
      }
      List<NoteInfo> ns = new ArrayList<>(notes.values());
      ns.sort(Comparator.comparing(NoteInfo::key));
      return new Snapshot(List.copyOf(vaults.values()), ns, List.copyOf(edges.values()), problemsInternal());
    });
  }

  // ------------------------------------------------------------------ internals (lock held)
  private Set<NoteKey> putInternal(NoteInfo info) {
    NoteKey key = info.key();
    Set<NoteKey> affected = new HashSet<>();
    NoteInfo old = notes.get(key);
    if (old != null) unregisterLinks(key, old);
    notes.put(key, info);
    if (old == null || !old.key().relPath().equals(key.relPath())) {
      if (old != null) {
        byTitle.getOrDefault(titleKey(old.key()), new HashSet<>()).remove(old.key());
        byPath.getOrDefault(pathKey(old.key()), new HashSet<>()).remove(old.key());
      }
      byTitle.computeIfAbsent(titleKey(key), x -> new HashSet<>()).add(key);
      byPath.computeIfAbsent(pathKey(key), x -> new HashSet<>()).add(key);
      affected.addAll(refs("t:" + lower(key.title())));
    }
    for (LinkRef l : info.links()) {
      referencers.computeIfAbsent("t:" + lower(lastSegment(l.target())), x -> new HashSet<>()).add(key);
      if (l.vaultName() != null) referencers.computeIfAbsent("v:" + lower(l.vaultName()), x -> new HashSet<>()).add(key);
    }
    affected.add(key);
    return affected;
  }

  /** Remove a note; returns the notes that must be re-resolved. */
  private Set<NoteKey> removeInternal(NoteKey key) {
    NoteInfo old = notes.remove(key);
    if (old == null) return Set.of();
    unregisterLinks(key, old);
    removeFrom(byTitle, titleKey(key), key);
    removeFrom(byPath, pathKey(key), key);
    Set<NoteKey> affected = new HashSet<>(refs("t:" + lower(key.title())));
    affected.addAll(backrefs.getOrDefault(key, Set.of()));
    affected.remove(key);
    return affected;
  }

  private void unregisterLinks(NoteKey key, NoteInfo info) {
    for (LinkRef l : info.links()) {
      removeFrom(referencers, "t:" + lower(lastSegment(l.target())), key);
      if (l.vaultName() != null) removeFrom(referencers, "v:" + lower(l.vaultName()), key);
    }
    dropResolved(key);
  }

  private void dropResolved(NoteKey key) {
    List<Link> old = resolved.remove(key);
    if (old == null) return;
    for (Link l : old) {
      if (l.resolution() instanceof Resolution.Resolved r) removeFrom(backrefs, r.target(), key);
    }
  }

  private void reresolve(Set<NoteKey> keys) {
    for (NoteKey k : keys) {
      NoteInfo info = notes.get(k);
      dropResolved(k);
      if (info == null) continue;
      List<Link> links = new ArrayList<>(info.links().size());
      for (LinkRef ref : info.links()) {
        Resolution r = resolveInternal(ref, info.key());
        links.add(new Link(info.key(), ref, r));
        if (r instanceof Resolution.Resolved rr) backrefs.computeIfAbsent(rr.target(), x -> new HashSet<>()).add(info.key());
      }
      resolved.put(info.key(), links);
    }
    version++;
  }

  private Resolution resolveInternal(LinkRef ref, NoteKey from) {
    String vaultId = from.vaultId();
    if (ref.vaultName() != null) {
      List<Vault> matching = vaults.values().stream().filter(v -> v.name().equalsIgnoreCase(ref.vaultName())).toList();
      if (matching.isEmpty()) return new Resolution.VaultNotOpen(ref.vaultName());
      if (matching.size() > 1) return new Resolution.AmbiguousVault(ref.vaultName());
      vaultId = matching.getFirst().id();
    } else if (ref.target().isEmpty()) {
      return new Resolution.Resolved(from, List.of());
    }
    if (ref.target().isEmpty()) return new Resolution.Unresolved(ref.raw());
    return resolveInVault(ref.target(), vaultId, from);
  }

  private Resolution resolveInVault(String target, String vaultId, NoteKey from) {
    String vid = lower(vaultId);
    List<NoteKey> candidates;
    if (target.indexOf('/') >= 0) {
      Set<NoteKey> exact = byPath.getOrDefault(vid + "|" + lower(target), Set.of());
      if (!exact.isEmpty()) {
        candidates = new ArrayList<>(exact);
      } else {
        String suffix = "/" + lower(target);
        candidates = new ArrayList<>();
        for (NoteKey k : byTitle.getOrDefault(vid + "|" + lower(lastSegment(target)), Set.of())) {
          if (lower(k.pathWithoutExtension()).endsWith(suffix)) candidates.add(k);
        }
      }
    } else {
      candidates = new ArrayList<>(byTitle.getOrDefault(vid + "|" + lower(target), Set.of()));
    }
    if (candidates.isEmpty()) return new Resolution.Unresolved(target);
    candidates = sorted(candidates);
    if (candidates.size() == 1) return new Resolution.Resolved(candidates.get(0), List.of());
    if (from.vaultId().equalsIgnoreCase(vaultId)) {
      List<NoteKey> sameFolder = candidates.stream().filter(k -> k.folder().equalsIgnoreCase(from.folder())).toList();
      if (sameFolder.size() == 1) return resolvedWithAlternatives(sameFolder.get(0), candidates);
    }
    Comparator<NoteKey> shortest = Comparator.comparingInt((NoteKey k) -> depth(k)).thenComparingInt(k -> k.relPath().length());
    candidates.sort(shortest.thenComparing(Comparator.naturalOrder()));
    NoteKey best = candidates.get(0);
    if (shortest.compare(best, candidates.get(1)) < 0) return resolvedWithAlternatives(best, candidates);
    List<NoteKey> tied = candidates.stream().filter(k -> shortest.compare(k, best) == 0).toList();
    return new Resolution.Ambiguous(tied);
  }

  private static Resolution resolvedWithAlternatives(NoteKey best, List<NoteKey> all) {
    return new Resolution.Resolved(best, all.stream().filter(k -> !k.equals(best)).toList());
  }

  private List<BrokenLink> problemsInternal() {
    List<BrokenLink> out = new ArrayList<>();
    for (NoteKey src : sorted(resolved.keySet())) {
      for (Link l : resolved.get(src)) {
        Resolution r = l.resolution();
        if (r instanceof Resolution.Unresolved) out.add(new BrokenLink(src, l.ref(), Reason.UNRESOLVED, List.of()));
        else if (r instanceof Resolution.Ambiguous a) out.add(new BrokenLink(src, l.ref(), Reason.AMBIGUOUS, a.candidates()));
        else if (r instanceof Resolution.AmbiguousVault) out.add(new BrokenLink(src, l.ref(), Reason.AMBIGUOUS_VAULT, List.of()));
        else if (r instanceof Resolution.VaultNotOpen) out.add(new BrokenLink(src, l.ref(), Reason.VAULT_NOT_OPEN, List.of()));
        else if (r instanceof Resolution.Resolved rr && !rr.alternatives().isEmpty()) {
          List<NoteKey> all = new ArrayList<>();
          all.add(rr.target());
          all.addAll(rr.alternatives());
          out.add(new BrokenLink(src, l.ref(), Reason.DUPLICATE_TITLE, all));
        }
      }
    }
    return out;
  }

  private Set<NoteKey> refs(String key) {
    return referencers.getOrDefault(key, Set.of());
  }

  private static <K> void removeFrom(Map<K, Set<NoteKey>> m, K key, NoteKey v) {
    Set<NoteKey> s = m.get(key);
    if (s == null) return;
    s.remove(v);
    if (s.isEmpty()) m.remove(key);
  }

  private static List<NoteKey> sorted(Collection<NoteKey> c) {
    List<NoteKey> l = new ArrayList<>(new LinkedHashSet<>(c));
    l.sort(Comparator.naturalOrder());
    return l;
  }

  private static int depth(NoteKey k) {
    int d = 0;
    for (int i = 0; i < k.relPath().length(); i++) if (k.relPath().charAt(i) == '/') d++;
    return d;
  }

  private static String titleKey(NoteKey k) {
    return lower(k.vaultId()) + "|" + lower(k.title());
  }

  private static String pathKey(NoteKey k) {
    return lower(k.vaultId()) + "|" + lower(k.pathWithoutExtension());
  }

  static String lastSegment(String target) {
    int i = target.lastIndexOf('/');
    return i < 0 ? target : target.substring(i + 1);
  }

  static String lower(String s) {
    return s.toLowerCase(Locale.ROOT);
  }

  private <T> T read(java.util.function.Supplier<T> s) {
    lock.readLock().lock();
    try {
      return s.get();
    } finally {
      lock.readLock().unlock();
    }
  }

  private void write(Runnable r) {
    lock.writeLock().lock();
    try {
      r.run();
    } finally {
      lock.writeLock().unlock();
    }
  }
}
