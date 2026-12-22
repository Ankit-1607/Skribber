package skrib.graph;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import skrib.links.LinkIndex;
import skrib.links.NoteKey;

/**
 * Immutable graph of notes (nodes) and resolved internal links (edges), built from a
 * {@link LinkIndex.Snapshot}. Optional placeholder nodes represent unresolved targets and links
 * into vaults that are not open. Edges are directed (source → target) with a multiplicity;
 * neighbourhood queries treat them as undirected. Self-links are kept as edges but ignored by
 * neighbourhoods and layout. Cheap to rebuild after each index change (see the benchmark report).
 */
public final class GraphModel {

  public enum Kind { NOTE, UNRESOLVED, CLOSED_VAULT }

  /** A node; {@code key} is null for placeholders. */
  public record Node(String id, Kind kind, NoteKey key, String title, String vaultId, String vaultName, Set<String> tags) {
    public Node {
      tags = Set.copyOf(tags);
    }
  }

  public record Edge(String from, String to, int weight) {}

  /**
   * Node filter. Null/empty criteria are ignored; given criteria must all match: title substring
   * (case-insensitive), vault id in {@code vaultIds}, at least one of {@code tags}.
   */
  public record Filter(String titleQuery, Set<String> vaultIds, Set<String> tags, boolean includePlaceholders, boolean includeOrphans) {
    public static Filter all() {
      return new Filter(null, null, null, false, true);
    }

    public Filter withTitle(String q) {
      return new Filter(q, vaultIds, tags, includePlaceholders, includeOrphans);
    }

    public Filter withVaults(Set<String> v) {
      return new Filter(titleQuery, v, tags, includePlaceholders, includeOrphans);
    }

    public Filter withTags(Set<String> t) {
      return new Filter(titleQuery, vaultIds, t, includePlaceholders, includeOrphans);
    }

    public Filter withPlaceholders(boolean p) {
      return new Filter(titleQuery, vaultIds, tags, p, includeOrphans);
    }

    public Filter withOrphans(boolean o) {
      return new Filter(titleQuery, vaultIds, tags, includePlaceholders, o);
    }

    boolean matches(Node n) {
      if (titleQuery != null && !titleQuery.isBlank()
          && !n.title().toLowerCase(Locale.ROOT).contains(titleQuery.trim().toLowerCase(Locale.ROOT))) return false;
      if (vaultIds != null && !vaultIds.isEmpty() && vaultIds.stream().noneMatch(v -> v.equalsIgnoreCase(n.vaultId()))) return false;
      if (tags != null && !tags.isEmpty()) {
        boolean any = false;
        for (String t : tags) any |= n.tags().contains(t.toLowerCase(Locale.ROOT).replaceFirst("^#", ""));
        if (!any) return false;
      }
      return true;
    }
  }

  private final List<Node> nodes;
  private final Map<String, Node> byId;
  private final List<Edge> edges;
  private final Map<String, Set<String>> adjacency;

  private GraphModel(List<Node> nodes, List<Edge> edges) {
    this.nodes = List.copyOf(nodes);
    this.edges = List.copyOf(edges);
    Map<String, Node> m = new LinkedHashMap<>();
    for (Node n : nodes) m.put(n.id(), n);
    this.byId = Collections.unmodifiableMap(m);
    Map<String, Set<String>> adj = new HashMap<>();
    for (Node n : nodes) adj.put(n.id(), new LinkedHashSet<>());
    for (Edge e : edges) {
      if (e.from().equals(e.to())) continue;
      adj.get(e.from()).add(e.to());
      adj.get(e.to()).add(e.from());
    }
    this.adjacency = adj;
  }

  /** Build from a snapshot, applying {@code filter}. */
  public static GraphModel build(LinkIndex.Snapshot snap, Filter filter) {
    GraphModel full = full(snap, filter.includePlaceholders());
    return full.filtered(filter, null);
  }

  /**
   * Local graph: nodes within {@code depth} link hops of {@code center} (undirected), then the
   * filter (the centre always stays). Empty graph if the centre is unknown.
   */
  public static GraphModel local(LinkIndex.Snapshot snap, NoteKey center, int depth, Filter filter) {
    GraphModel full = full(snap, filter.includePlaceholders());
    String c = center.id();
    if (!full.byId.containsKey(c)) return new GraphModel(List.of(), List.of());
    Set<String> keep = full.within(c, depth);
    GraphModel sub = full.induced(keep);
    return sub.filtered(filter.withOrphans(true), c);
  }

  private static GraphModel full(LinkIndex.Snapshot snap, boolean placeholders) {
    Map<String, String> vaultNames = new HashMap<>();
    snap.vaults().forEach(v -> vaultNames.put(v.id().toLowerCase(Locale.ROOT), v.name()));
    List<Node> nodes = new ArrayList<>(snap.notes().size());
    Set<String> ids = new HashSet<>();
    for (LinkIndex.NoteInfo n : snap.notes()) {
      String vid = n.key().vaultId();
      nodes.add(new Node(n.key().id(), Kind.NOTE, n.key(), n.key().title(), vid,
          vaultNames.getOrDefault(vid.toLowerCase(Locale.ROOT), vid), n.tags()));
      ids.add(n.key().id());
    }
    Map<String, int[]> edgeWeights = new LinkedHashMap<>();
    for (LinkIndex.Edge e : snap.edges()) {
      if (!ids.contains(e.from().id()) || !ids.contains(e.to().id())) continue;
      edgeWeights.computeIfAbsent(e.from().id() + "\u0000" + e.to().id(), k -> new int[1])[0] += e.count();
    }
    if (placeholders) {
      for (LinkIndex.BrokenLink b : snap.problems()) {
        if (b.reason() != LinkIndex.Reason.UNRESOLVED && b.reason() != LinkIndex.Reason.VAULT_NOT_OPEN) continue;
        if (!ids.contains(b.from().id())) continue;
        boolean closed = b.reason() == LinkIndex.Reason.VAULT_NOT_OPEN;
        String vid = closed ? "" : b.from().vaultId();
        String vname = closed ? b.ref().vaultName() : vaultNames.getOrDefault(vid.toLowerCase(Locale.ROOT), vid);
        String title = b.ref().target().isEmpty() ? b.ref().raw() : b.ref().target();
        String id = (closed ? "closed:" + vname : "unresolved:" + vid).toLowerCase(Locale.ROOT) + "|" + title.toLowerCase(Locale.ROOT);
        if (ids.add(id)) nodes.add(new Node(id, closed ? Kind.CLOSED_VAULT : Kind.UNRESOLVED, null, title, vid, vname, Set.of()));
        edgeWeights.computeIfAbsent(b.from().id() + "\u0000" + id, k -> new int[1])[0]++;
      }
    }
    List<Edge> edges = new ArrayList<>(edgeWeights.size());
    edgeWeights.forEach((k, w) -> {
      int i = k.indexOf('\u0000');
      edges.add(new Edge(k.substring(0, i), k.substring(i + 1), w[0]));
    });
    return new GraphModel(nodes, edges);
  }

  private GraphModel filtered(Filter f, String alwaysKeep) {
    Set<String> keep = new HashSet<>();
    for (Node n : nodes) {
      if (n.id().equals(alwaysKeep) || f.matches(n)) keep.add(n.id());
    }
    GraphModel g = induced(keep);
    if (f.includeOrphans()) return g;
    Set<String> connected = new HashSet<>();
    for (Node n : g.nodes) {
      if (!g.adjacency.get(n.id()).isEmpty() || n.id().equals(alwaysKeep)) connected.add(n.id());
    }
    return g.induced(connected);
  }

  private GraphModel induced(Set<String> keep) {
    if (keep.size() == nodes.size()) return this;
    List<Node> ns = nodes.stream().filter(n -> keep.contains(n.id())).toList();
    List<Edge> es = edges.stream().filter(e -> keep.contains(e.from()) && keep.contains(e.to())).toList();
    return new GraphModel(ns, es);
  }

  /** Node ids within {@code depth} undirected hops (including the start). */
  public Set<String> within(String start, int depth) {
    Set<String> seen = new LinkedHashSet<>();
    if (!byId.containsKey(start)) return seen;
    ArrayDeque<String> q = new ArrayDeque<>();
    Map<String, Integer> dist = new HashMap<>();
    q.add(start);
    dist.put(start, 0);
    seen.add(start);
    while (!q.isEmpty()) {
      String cur = q.poll();
      int d = dist.get(cur);
      if (d >= depth) continue;
      for (String nb : adjacency.get(cur)) {
        if (seen.add(nb)) {
          dist.put(nb, d + 1);
          q.add(nb);
        }
      }
    }
    return seen;
  }

  public List<Node> nodes() {
    return nodes;
  }

  public List<Edge> edges() {
    return edges;
  }

  public Node node(String id) {
    return byId.get(id);
  }

  public boolean contains(String id) {
    return byId.containsKey(id);
  }

  /** Direct neighbours (undirected, excluding self) - for highlighting. */
  public Set<String> neighbours(String id) {
    return Collections.unmodifiableSet(adjacency.getOrDefault(id, Set.of()));
  }

  /** Number of direct neighbours, without creating a view of the neighbour set. */
  public int degree(String id) {
    return adjacency.getOrDefault(id, Set.of()).size();
  }

  /** Node ids that differ between two models (added, removed, or with changed edges). */
  public static Set<String> changedNodes(GraphModel before, GraphModel after) {
    Set<String> changed = new HashSet<>();
    for (Node n : after.nodes) {
      if (!before.byId.containsKey(n.id()) || !before.adjacency.get(n.id()).equals(after.adjacency.get(n.id()))) changed.add(n.id());
    }
    for (Node n : before.nodes) if (!after.byId.containsKey(n.id())) changed.add(n.id());
    return changed;
  }
}
