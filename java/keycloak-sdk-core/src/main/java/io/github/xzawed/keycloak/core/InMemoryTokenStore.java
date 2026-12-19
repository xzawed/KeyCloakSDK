package io.github.xzawed.keycloak.core;
import java.util.Optional;
/**
 * In-memory {@link TokenStore}.
 *
 * @deprecated Unused: no SDK path reads or writes a {@link TokenStore}. Removed in 2.0 together with
 *     {@link TokenStore} — keep tokens in your own storage.
 */
@Deprecated(since = "1.4.0", forRemoval = true)
@SuppressWarnings("removal") // implements 절의 TokenStore — 둘은 함께 지운다.
public final class InMemoryTokenStore implements TokenStore {
  private volatile TokenSet current;
  @Override public void save(TokenSet tokens) { this.current = tokens; }
  @Override public Optional<TokenSet> load() { return Optional.ofNullable(current); }
  @Override public void clear() { this.current = null; }
}
