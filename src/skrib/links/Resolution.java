package skrib.links;

import java.util.List;

/** Result of resolving one {@link LinkRef} from a source note. */
public sealed interface Resolution {

  /**
   * The link points to {@code target}. {@code alternatives} lists other notes with the same title
   * that lost the tie-break (same folder, then shortest path) - non-empty means "duplicate title".
   */
  record Resolved(NoteKey target, List<NoteKey> alternatives) implements Resolution {
    public Resolved {
      alternatives = List.copyOf(alternatives);
    }
  }

  /** Several notes match equally well; the link is not followed until the user disambiguates. */
  record Ambiguous(List<NoteKey> candidates) implements Resolution {
    public Ambiguous {
      candidates = List.copyOf(candidates);
    }
  }

  /** No note with that title/path exists (yet) in the target vault. */
  record Unresolved(String target) implements Resolution {}

  /** Explicit cross-vault link to a vault that is not open. Not a broken link. */
  record VaultNotOpen(String vaultName) implements Resolution {}

  /** A vault qualifier is shared by more than one open vault. */
  record AmbiguousVault(String vaultName) implements Resolution {}

  default boolean isResolved() {
    return this instanceof Resolved;
  }
}
