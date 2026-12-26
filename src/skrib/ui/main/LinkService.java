package skrib.ui.main;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.logging.Logger;
import skrib.app.Log;
import skrib.links.LinkIndex;
import skrib.links.NoteKey;
import skrib.links.NoteScanner;
import skrib.links.NoteText;
import skrib.workspace.Workspace;

/**
 * Keeps the {@link LinkIndex} in step with the open vaults, off the FX thread.
 *
 * <ul>
 *   <li>{@link #sync} lists a vault and re-reads only notes whose size/modification time changed
 *       (first sync = full read, with progress). Creates, deletes, renames and external edits are
 *       all picked up by the next sync.</li>
 *   <li>{@link #noteSaved} updates one note immediately from the editor content.</li>
 *   <li>Work runs on one daemon thread ("skrib-links"), never on the note I/O thread, so a long
 *       first index never delays saving. Syncs are cancellable; a cancelled sync leaves the index
 *       as it was and is retried by the next sync.</li>
 * </ul>
 * The index uses {@link Workspace.Vault#key()} as vault id: no files are written into the vault.
 */
public final class LinkService implements AutoCloseable {
  private static final Logger LOG = Log.get(LinkService.class);
  /** Above this many changed files a sync reports progress and indexes in bulk. */
  static final int BULK = 40;

  public interface Listener {
    /** The index changed (FX thread). */
    default void indexChanged() { }

    /** Indexing progress (FX thread); {@code finished} once per bulk sync (also when cancelled). */
    default void progress(String vaultName, int done, int total, boolean finished, boolean cancelled) { }
  }

  private final LinkIndex index = new LinkIndex();
  private final Executor ui;
  private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "skrib-links");
    t.setDaemon(true);
    return t;
  });
  /** vault id -> (note -> stamp); only touched on the links thread. */
  private final Map<String, Map<NoteKey, Long>> stamps = new HashMap<>();
  private final Map<String, AtomicLong> generations = new ConcurrentHashMap<>();
  private final Set<String> bulkRunning = ConcurrentHashMap.newKeySet();
  private volatile boolean closed;
  private volatile Listener listener = new Listener() { };

  public LinkService(Executor ui) {
    this.ui = ui;
  }

  public LinkIndex index() { return index; }

  public void setListener(Listener l) { listener = l; }

  public NoteKey key(Workspace.Vault v, Path file) {
    return new NoteKey(v.key(), v.root().relativize(file).toString());
  }

  /** True while a bulk (first or large) sync is running for any vault. */
  public boolean isIndexing() { return !bulkRunning.isEmpty(); }

  private final Set<String> indexed = ConcurrentHashMap.newKeySet();

  /** True once the vault has been indexed at least once in this session (any thread). */
  public boolean isIndexed(String vaultId) {
    return indexed.contains(vaultId);
  }

  private AtomicLong gen(String id) {
    return generations.computeIfAbsent(id, k -> new AtomicLong());
  }

  /** Bring a vault's index up to date (also registers it and applies a changed display name). */
  public void sync(Workspace.Vault v) {
    if (closed) return;
    String id = v.key();
    long g = gen(id).incrementAndGet();
    String name = v.name();
    Path root = v.root();
    submit(() -> {
      BooleanSupplier cancelled = () -> closed || gen(id).get() != g;
      if (cancelled.getAsBoolean()) return;
      index.openVault(id, name, root);
      boolean bulk = false;
      try {
        List<Path> files = NoteScanner.listNotes(root, cancelled);
        Map<NoteKey, Long> known = stamps.getOrDefault(id, Map.of());
        Map<NoteKey, Long> now = new HashMap<>();
        List<Path> changedFiles = new ArrayList<>();
        List<NoteKey> changedKeys = new ArrayList<>();
        for (Path f : files) {
          NoteKey k = new NoteKey(id, root.relativize(f).toString());
          long st = stamp(f);
          now.put(k, st);
          if (!Objects.equals(known.get(k), st)) {
            changedFiles.add(f);
            changedKeys.add(k);
          }
        }
        Set<NoteKey> removed = new HashSet<>(known.keySet());
        removed.removeAll(now.keySet());
        bulk = changedFiles.size() > BULK;
        if (bulk) {
          bulkRunning.add(id);
          progress(name, 0, changedFiles.size(), false, false);
        }
        List<LinkIndex.NoteInfo> infos = new ArrayList<>(changedFiles.size());
        List<String> texts = new ArrayList<>(changedFiles.size());
        for (int i = 0; i < changedFiles.size(); i++) {
          if (cancelled.getAsBoolean()) throw new CancellationException();
          Path f = changedFiles.get(i);
          String text;
          try {
            text = NoteText.extract(f.getFileName().toString(), NoteScanner.read(f));
          } catch (IOException e) {
            text = ""; // unreadable: still a node, links unknown
          }
          if (bulk) infos.add(LinkIndex.parse(changedKeys.get(i), text));
          else texts.add(text);
          if (bulk && (i % 50 == 49)) progress(name, i + 1, changedFiles.size(), false, false);
        }
        if (cancelled.getAsBoolean()) throw new CancellationException();
        for (NoteKey k : removed) index.remove(k);
        if (bulk) index.putAll(infos);
        else for (int i = 0; i < changedKeys.size(); i++) index.put(changedKeys.get(i), texts.get(i));
        stamps.put(id, now);
        indexed.add(id);
        if (!removed.isEmpty() || !changedKeys.isEmpty()) changed();
        if (bulk) progress(name, changedFiles.size(), changedFiles.size(), true, false);
      } catch (CancellationException e) {
        if (bulk) progress(name, 0, 0, true, true);
      } catch (IOException | RuntimeException e) {
        LOG.warning("link index sync failed: " + e.getClass().getSimpleName());
        if (bulk) progress(name, 0, 0, true, true);
      } finally {
        if (bulk) bulkRunning.remove(id);
      }
    });
  }

  /** Cancel running syncs (the index keeps its previous state; the next sync retries). */
  public void cancelIndexing() {
    generations.values().forEach(AtomicLong::incrementAndGet);
  }

  public void closeVault(Workspace.Vault v) {
    String id = v.key();
    gen(id).incrementAndGet();
    submit(() -> {
      stamps.remove(id);
      indexed.remove(id);
      index.closeVault(id);
      changed();
    });
  }

  /** The editor content was saved: update that note now (no disk read). */
  public void noteSaved(Workspace.Vault v, Path file, String content) {
    NoteKey k = key(v, file);
    String name = file.getFileName().toString();
    submit(() -> {
      if (index.vault(k.vaultId()).isEmpty()) return;
      index.put(k, NoteText.extract(name, content));
      Map<NoteKey, Long> m = stamps.get(k.vaultId());
      if (m != null) {
        try {
          m.put(k, stamp(file));
        } catch (IOException e) {
          m.remove(k);
        }
      }
      changed();
    });
  }

  /** Run on the links thread and wait (for refactorings that need a consistent index). */
  public <T> CompletableFuture<T> call(java.util.concurrent.Callable<T> c) {
    CompletableFuture<T> f = new CompletableFuture<>();
    submit(() -> {
      try {
        f.complete(c.call());
      } catch (Throwable t) {
        f.completeExceptionally(t);
      }
    });
    return f;
  }

  /** Notify listeners after an external change to the index made through {@link #call}. */
  public void fireChanged() {
    changed();
  }

  private void submit(Runnable r) {
    if (closed) return;
    try {
      exec.execute(r);
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // shutting down
    }
  }

  private void changed() {
    Listener l = listener;
    ui.execute(l::indexChanged);
  }

  private void progress(String vault, int done, int total, boolean finished, boolean cancelled) {
    Listener l = listener;
    ui.execute(() -> l.progress(vault, done, total, finished, cancelled));
  }

  private static long stamp(Path f) throws IOException {
    BasicFileAttributes a = Files.readAttributes(f, BasicFileAttributes.class);
    return a.lastModifiedTime().toMillis() * 31 + a.size();
  }

  @Override
  public void close() {
    closed = true;
    cancelIndexing();
    exec.shutdownNow();
    try {
      exec.awaitTermination(2, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
