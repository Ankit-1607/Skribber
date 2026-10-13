package skrib.links;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Writes realistic synthetic vaults for tests and benchmarks: nested folders, HTML and TXT notes,
 * 3-8 links per note (incl. display text, headings, path-qualified), duplicate titles, unresolved
 * and cross-vault links, tags, and a few large notes. Deterministic for a given seed.
 */
public final class VaultFixtures {
  public record Fixture(Path root, List<String> relPaths, long bytes) {}

  private VaultFixtures() {}

  public static Fixture write(Path root, int notes, String otherVaultName, long seed) throws IOException {
    Files.createDirectories(root);
    java.util.Map<String, String> m = generate(notes, otherVaultName, seed);
    long bytes = 0;
    for (var e : m.entrySet()) {
      Path f = root.resolve(e.getKey());
      Files.createDirectories(f.getParent());
      byte[] b = e.getValue().getBytes(StandardCharsets.UTF_8);
      Files.write(f, b);
      bytes += b.length;
    }
    return new Fixture(root, new ArrayList<>(m.keySet()), bytes);
  }

  /** Same content as {@link #write}, in memory: relPath -> file content (insertion ordered). */
  public static java.util.Map<String, String> generate(int notes, String otherVaultName, long seed) {
    Random r = new Random(seed);
    java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
    int folders = Math.max(1, notes / 50);
    List<String> rel = new ArrayList<>(notes);
    List<String> titles = new ArrayList<>(notes);
    for (int i = 0; i < notes; i++) {
      String folder = "Area " + (i % 10) + "/Topic " + (i % folders);
      String title = i % 97 == 0 && i > 0 ? "Duplicate " + (i % 5) : "Note " + i;
      String ext = i % 10 < 7 ? ".html" : ".txt";
      rel.add(folder + "/" + title + ext);
      titles.add(title);
    }
    for (int i = 0; i < notes; i++) {
      boolean html = rel.get(i).endsWith(".html");
      StringBuilder body = new StringBuilder();
      int links = 3 + r.nextInt(6);
      for (int l = 0; l < links; l++) {
        int t = r.nextInt(notes);
        double p = r.nextDouble();
        String link;
        if (p < 0.02) link = "[[Missing " + r.nextInt(1000) + "]]";
        else if (p < 0.03 && otherVaultName != null) link = "[[" + otherVaultName + ":Note " + r.nextInt(100) + "]]";
        else if (p < 0.10) link = "[[" + titles.get(t) + "|see this]]";
        else if (p < 0.15) link = "[[" + titles.get(t) + "#Section " + r.nextInt(3) + "]]";
        else if (p < 0.20) link = "[[" + rel.get(t).replaceFirst("\\.(html|txt)$", "") + "]]";
        else link = "[[" + titles.get(t) + "]]";
        body.append(html ? "<p>" : "").append("Paragraph ").append(l).append(" about ").append(link)
            .append(" with words ").append(lorem(r, 20)).append(html ? "</p>\n" : "\n");
      }
      int tags = 1 + r.nextInt(3);
      for (int tg = 0; tg < tags; tg++) body.append(html ? "<p>" : "").append("#tag").append(r.nextInt(50)).append(html ? "</p>" : "\n");
      if (i % 100 == 7) body.append(html ? "<p>" : "").append(lorem(r, 30_000)).append(html ? "</p>" : ""); // ~200 KB note
      String content = html ? "<html><head><title>x</title></head><body>" + body + "</body></html>" : body.toString();
      out.put(rel.get(i), content);
    }
    return out;
  }

  private static final String[] WORDS = {"alpha", "beta", "gamma", "delta", "notes", "idea", "plan", "café", "日本", "data", "graph", "link"};

  private static String lorem(Random r, int words) {
    StringBuilder sb = new StringBuilder(words * 6);
    for (int i = 0; i < words; i++) sb.append(WORDS[r.nextInt(WORDS.length)]).append(' ');
    return sb.toString();
  }
}
