package skrib.graph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Deterministic force-directed layout (Fruchterman–Reingold forces, Barnes–Hut repulsion with an
 * array quadtree, O(n log n) per iteration). Pure computation for a background thread:
 * bounded by an iteration count and a time budget, cancellable, and warm-startable from previous
 * positions. With a fixed seed and an iteration bound (time budget not reached) the result is
 * identical between runs.
 *
 * <p>Disconnected components are packed into rows (largest first); isolated nodes form a grid
 * block after them. For incremental updates pass {@link Options#movable} so only changed nodes
 * (and their neighbours) move; packing is skipped then so the rest of the picture stays put.
 */
public final class ForceLayout {

  public record Point(double x, double y) {}

  /**
   * @param maxIterations hard iteration bound
   * @param timeBudgetMs stop after this many milliseconds (0 = no limit)
   * @param seed random seed for initial placement
   * @param movable node ids allowed to move (null = all)
   * @param edgeLength ideal edge length (layout units)
   * @param pack pack components after the simulation
   */
  public record Options(int maxIterations, long timeBudgetMs, long seed, Set<String> movable, double edgeLength, boolean pack) {
    public static Options defaults() {
      return new Options(300, 3000, 42L, null, 40, true);
    }

    /** Few iterations, only {@code changed} nodes move, no packing. */
    public static Options incremental(Set<String> changed) {
      return new Options(60, 500, 42L, changed, 40, false);
    }

    public Options withIterations(int it) {
      return new Options(it, timeBudgetMs, seed, movable, edgeLength, pack);
    }

    public Options withBudget(long ms) {
      return new Options(maxIterations, ms, seed, movable, edgeLength, pack);
    }
  }

  public record Result(Map<String, Point> positions, int iterations, boolean converged, boolean cancelled, long millis) {}

  private static final double THETA = 0.9;

  private ForceLayout() {}

  public static Result layout(GraphModel g, Map<String, Point> previous, Options o, BooleanSupplier cancelled) {
    long t0 = System.nanoTime();
    List<GraphModel.Node> nodes = g.nodes();
    int n = nodes.size();
    Map<String, Integer> index = new HashMap<>(n * 2);
    for (int i = 0; i < n; i++) index.put(nodes.get(i).id(), i);
    List<int[]> edgeList = new ArrayList<>();
    for (GraphModel.Edge e : g.edges()) {
      Integer a = index.get(e.from());
      Integer b = index.get(e.to());
      if (a != null && b != null && !a.equals(b)) edgeList.add(new int[] {a, b, e.weight()});
    }
    int m = edgeList.size();
    int[] es = new int[m];
    int[] ed = new int[m];
    double[] ew = new double[m];
    for (int i = 0; i < m; i++) {
      es[i] = edgeList.get(i)[0];
      ed[i] = edgeList.get(i)[1];
      ew[i] = 1 + Math.log(edgeList.get(i)[2]);
    }
    double k = o.edgeLength();
    double[] x = new double[n];
    double[] y = new double[n];
    boolean[] fixed = new boolean[n];
    Random rnd = new Random(o.seed());
    double spread = k * Math.sqrt(Math.max(n, 1));
    boolean[] placed = new boolean[n];
    int warm = 0;
    for (int i = 0; i < n; i++) {
      Point p = previous == null ? null : previous.get(nodes.get(i).id());
      if (p != null) {
        x[i] = p.x();
        y[i] = p.y();
        placed[i] = true;
        warm++;
      }
      fixed[i] = o.movable() != null && !o.movable().contains(nodes.get(i).id()) && placed[i];
    }
    // new nodes: next to already placed neighbours if possible, else random
    List<List<Integer>> adj = new ArrayList<>(n);
    for (int i = 0; i < n; i++) adj.add(new ArrayList<>(2));
    for (int j = 0; j < m; j++) {
      adj.get(es[j]).add(ed[j]);
      adj.get(ed[j]).add(es[j]);
    }
    for (int i = 0; i < n; i++) {
      if (placed[i]) continue;
      double ax = 0;
      double ay = 0;
      int c = 0;
      for (int other : adj.get(i)) {
        if (placed[other]) {
          ax += x[other];
          ay += y[other];
          c++;
        }
      }
      if (c > 0) {
        x[i] = ax / c + (rnd.nextDouble() - 0.5) * k;
        y[i] = ay / c + (rnd.nextDouble() - 0.5) * k;
      } else {
        x[i] = (rnd.nextDouble() - 0.5) * spread;
        y[i] = (rnd.nextDouble() - 0.5) * spread;
      }
      placed[i] = true;
    }
    double temp = warm > n / 2 ? k : spread / 10;
    double minTemp = k * 0.01;
    double[] fx = new double[n];
    double[] fy = new double[n];
    QuadTree qt = new QuadTree(Math.max(n, 1));
    int it = 0;
    boolean converged = n <= 1;
    boolean wasCancelled = false;
    while (!converged && it < o.maxIterations()) {
      if (cancelled != null && cancelled.getAsBoolean()) {
        wasCancelled = true;
        break;
      }
      if (o.timeBudgetMs() > 0 && (System.nanoTime() - t0) / 1_000_000 >= o.timeBudgetMs()) break;
      java.util.Arrays.fill(fx, 0);
      java.util.Arrays.fill(fy, 0);
      qt.build(x, y, n);
      double k2 = k * k;
      for (int i = 0; i < n; i++) {
        if (!fixed[i]) qt.repulse(i, x[i], y[i], k2, fx, fy);
      }
      for (int j = 0; j < m; j++) {
        int a = es[j];
        int b = ed[j];
        double dx = x[a] - x[b];
        double dy = y[a] - y[b];
        double d = Math.sqrt(dx * dx + dy * dy) + 1e-9;
        double f = d * d / k * ew[j] / d;
        fx[a] -= dx * f;
        fy[a] -= dy * f;
        fx[b] += dx * f;
        fy[b] += dy * f;
      }
      double moved = 0;
      int movers = 0;
      for (int i = 0; i < n; i++) {
        if (fixed[i]) continue;
        // weak gravity keeps components from drifting apart before packing
        fx[i] -= x[i] * 0.01;
        fy[i] -= y[i] * 0.01;
        double f = Math.sqrt(fx[i] * fx[i] + fy[i] * fy[i]) + 1e-9;
        double step = Math.min(f, temp);
        x[i] += fx[i] / f * step;
        y[i] += fy[i] / f * step;
        moved += step;
        movers++;
      }
      temp = Math.max(minTemp, temp * 0.95);
      it++;
      if (movers == 0 || moved / movers < k * 0.005) converged = true;
    }
    if (o.pack() && o.movable() == null && !wasCancelled) pack(x, y, n, es, ed, k);
    Map<String, Point> out = new LinkedHashMap<>(n * 2);
    for (int i = 0; i < n; i++) out.put(nodes.get(i).id(), new Point(x[i], y[i]));
    return new Result(Collections.unmodifiableMap(out), it, converged, wasCancelled, (System.nanoTime() - t0) / 1_000_000);
  }

  /** Shelf-pack connected components (largest first), then isolated nodes as a grid. */
  private static void pack(double[] x, double[] y, int n, int[] es, int[] ed, double k) {
    if (n == 0) return;
    int[] parent = new int[n];
    for (int i = 0; i < n; i++) parent[i] = i;
    for (int j = 0; j < es.length; j++) union(parent, es[j], ed[j]);
    Map<Integer, List<Integer>> comps = new LinkedHashMap<>();
    for (int i = 0; i < n; i++) comps.computeIfAbsent(find(parent, i), r -> new ArrayList<>()).add(i);
    List<List<Integer>> multi = new ArrayList<>();
    List<Integer> singles = new ArrayList<>();
    for (List<Integer> c : comps.values()) {
      if (c.size() == 1) singles.add(c.get(0));
      else multi.add(c);
    }
    multi.sort(Comparator.<List<Integer>>comparingInt(List::size).reversed().thenComparingInt(c -> c.get(0)));
    double gap = k * 2;
    double totalArea = 0;
    List<double[]> boxes = new ArrayList<>();
    for (List<Integer> c : multi) {
      double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
      for (int i : c) {
        minX = Math.min(minX, x[i]);
        minY = Math.min(minY, y[i]);
        maxX = Math.max(maxX, x[i]);
        maxY = Math.max(maxY, y[i]);
      }
      boxes.add(new double[] {minX, minY, maxX - minX, maxY - minY});
      totalArea += (maxX - minX + gap) * (maxY - minY + gap);
    }
    double rowWidth = Math.max(Math.sqrt(totalArea + singles.size() * k * k * 4) * 1.3, k * 10);
    double cx = 0;
    double cy = 0;
    double rowH = 0;
    for (int c = 0; c < multi.size(); c++) {
      double[] b = boxes.get(c);
      if (cx > 0 && cx + b[2] > rowWidth) {
        cx = 0;
        cy += rowH + gap;
        rowH = 0;
      }
      for (int i : multi.get(c)) {
        x[i] = x[i] - b[0] + cx;
        y[i] = y[i] - b[1] + cy;
      }
      cx += b[2] + gap;
      rowH = Math.max(rowH, b[3]);
    }
    if (!singles.isEmpty()) {
      double top = multi.isEmpty() ? 0 : cy + rowH + gap;
      int cols = Math.max(1, (int) Math.ceil(Math.sqrt(singles.size())));
      Collections.sort(singles);
      for (int s = 0; s < singles.size(); s++) {
        x[singles.get(s)] = (s % cols) * k;
        y[singles.get(s)] = top + (s / cols) * k;
      }
    }
  }

  private static int find(int[] p, int i) {
    while (p[i] != i) {
      p[i] = p[p[i]];
      i = p[i];
    }
    return i;
  }

  private static void union(int[] p, int a, int b) {
    int ra = find(p, a);
    int rb = find(p, b);
    if (ra != rb) p[Math.max(ra, rb)] = Math.min(ra, rb);
  }

  /** Array-based Barnes–Hut quadtree, rebuilt each iteration. */
  static final class QuadTree {
    private int cap;
    private double[] cx, cy, half, mass, mx, my;
    private int[] child; // 4 per cell, -1 = none
    private int[] body; // body index for leaves with exactly one body, -1 otherwise
    private int count;

    QuadTree(int n) {
      alloc(Math.max(16, n * 4));
    }

    private void alloc(int c) {
      cap = c;
      cx = new double[c];
      cy = new double[c];
      half = new double[c];
      mass = new double[c];
      mx = new double[c];
      my = new double[c];
      child = new int[c * 4];
      body = new int[c];
    }

    private int newCell(double x, double y, double h) {
      if (count == cap) {
        int old = cap;
        double[][] d = {cx, cy, half, mass, mx, my};
        int[] ch = child;
        int[] bd = body;
        alloc(old * 2);
        System.arraycopy(d[0], 0, cx, 0, old);
        System.arraycopy(d[1], 0, cy, 0, old);
        System.arraycopy(d[2], 0, half, 0, old);
        System.arraycopy(d[3], 0, mass, 0, old);
        System.arraycopy(d[4], 0, mx, 0, old);
        System.arraycopy(d[5], 0, my, 0, old);
        System.arraycopy(ch, 0, child, 0, old * 4);
        System.arraycopy(bd, 0, body, 0, old);
      }
      int c = count++;
      cx[c] = x;
      cy[c] = y;
      half[c] = h;
      mass[c] = 0;
      mx[c] = 0;
      my[c] = 0;
      body[c] = -1;
      child[c * 4] = child[c * 4 + 1] = child[c * 4 + 2] = child[c * 4 + 3] = -1;
      return c;
    }

    private double[] px, py;

    void build(double[] x, double[] y, int n) {
      px = x;
      py = y;
      count = 0;
      double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
      for (int i = 0; i < n; i++) {
        minX = Math.min(minX, x[i]);
        minY = Math.min(minY, y[i]);
        maxX = Math.max(maxX, x[i]);
        maxY = Math.max(maxY, y[i]);
      }
      double h = Math.max(maxX - minX, maxY - minY) / 2 + 1;
      int root = newCell((minX + maxX) / 2, (minY + maxY) / 2, h);
      for (int i = 0; i < n; i++) insert(root, i);
    }

    private void insert(int root, int i) {
      int c = root;
      double x = px[i];
      double y = py[i];
      while (true) {
        double m = mass[c];
        mx[c] = (mx[c] * m + x) / (m + 1);
        my[c] = (my[c] * m + y) / (m + 1);
        mass[c] = m + 1;
        if (m == 0) {
          body[c] = i;
          return;
        }
        if (half[c] < 1e-3) return; // coincident points: aggregate into this leaf
        if (body[c] >= 0) {
          int b = body[c];
          body[c] = -1;
          int q = quadrant(c, px[b], py[b]);
          int ch = child(c, q);
          mx[ch] = px[b];
          my[ch] = py[b];
          mass[ch] = 1;
          body[ch] = b;
        }
        c = child(c, quadrant(c, x, y));
      }
    }

    private int quadrant(int c, double x, double y) {
      return (x >= cx[c] ? 1 : 0) + (y >= cy[c] ? 2 : 0);
    }

    private int child(int c, int q) {
      int ch = child[c * 4 + q];
      if (ch < 0) {
        double h = half[c] / 2;
        ch = newCell(cx[c] + ((q & 1) == 1 ? h : -h), cy[c] + ((q & 2) == 2 ? h : -h), h);
        child[c * 4 + q] = ch;
      }
      return ch;
    }

    private int[] stack = new int[256];

    void repulse(int i, double x, double y, double k2, double[] fx, double[] fy) {
      int sp = 0;
      stack[sp++] = 0;
      while (sp > 0) {
        int c = stack[--sp];
        if (mass[c] == 0 || body[c] == i) continue;
        double dx = x - mx[c];
        double dy = y - my[c];
        double d2 = dx * dx + dy * dy;
        boolean leaf = child[c * 4] < 0 && child[c * 4 + 1] < 0 && child[c * 4 + 2] < 0 && child[c * 4 + 3] < 0;
        double s = half[c] * 2;
        if (leaf || s * s < THETA * THETA * d2) {
          if (d2 < 1e-6) {
            // coincident: deterministic small push
            dx = ((i * 7919) % 13 - 6) * 0.01 + 0.01;
            dy = ((i * 104729) % 11 - 5) * 0.01 + 0.01;
            d2 = dx * dx + dy * dy;
          }
          double f = k2 * mass[c] / d2; // k^2/d along unit vector => k^2/d^2 * (dx,dy)
          fx[i] += dx * f;
          fy[i] += dy * f;
        } else {
          if (sp + 4 >= stack.length) stack = java.util.Arrays.copyOf(stack, stack.length * 2);
          for (int q = 0; q < 4; q++) {
            int ch = child[c * 4 + q];
            if (ch >= 0) stack[sp++] = ch;
          }
        }
      }
    }
  }
}
