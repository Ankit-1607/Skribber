package skrib.gesture;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Rolling latency samples per metric (last {@value #CAPACITY}), for Diagnostics and the latency
 * report. Values are milliseconds. Thread-safe. Contains timings only, never content.
 */
public final class LatencyStats {
  public static final int CAPACITY = 256;

  public record Summary(String metric, int count, double p50, double p95, double max) {
    @Override public String toString() {
      return String.format("%s: n=%d p50=%.1f p95=%.1f max=%.1f ms", metric, count, p50, p95, max);
    }
  }

  private static final class Ring {
    final double[] v = new double[CAPACITY];
    int n;
    int next;

    void add(double x) {
      v[next] = x;
      next = (next + 1) % CAPACITY;
      if (n < CAPACITY) n++;
    }

    double[] values() { return Arrays.copyOf(v, n); }
  }

  private final Map<String, Ring> rings = new TreeMap<>();

  public synchronized void record(String metric, double ms) {
    if (Double.isNaN(ms) || ms < 0 || Double.isInfinite(ms)) return;
    rings.computeIfAbsent(metric, k -> new Ring()).add(ms);
  }

  public void recordNanos(String metric, long fromNanos, long toNanos) {
    if (fromNanos > 0 && toNanos >= fromNanos) record(metric, (toNanos - fromNanos) / 1e6);
  }

  public synchronized void clear() { rings.clear(); }

  public synchronized Map<String, Summary> summaries() {
    Map<String, Summary> out = new LinkedHashMap<>();
    rings.forEach((k, r) -> out.put(k, summarize(k, r.values())));
    return out;
  }

  public synchronized Summary summary(String metric) {
    Ring r = rings.get(metric);
    return r == null ? null : summarize(metric, r.values());
  }

  static Summary summarize(String metric, double[] v) {
    double[] s = v.clone();
    Arrays.sort(s);
    return new Summary(metric, s.length, pct(s, 0.50), pct(s, 0.95), s.length == 0 ? 0 : s[s.length - 1]);
  }

  /** Nearest-rank percentile. */
  static double pct(double[] sorted, double p) {
    if (sorted.length == 0) return 0;
    int rank = (int) Math.ceil(p * sorted.length);
    return sorted[Math.max(0, Math.min(sorted.length - 1, rank - 1))];
  }
}
