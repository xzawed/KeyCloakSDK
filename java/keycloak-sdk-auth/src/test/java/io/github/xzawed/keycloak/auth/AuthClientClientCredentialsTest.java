package io.github.xzawed.keycloak.auth;
import static org.junit.jupiter.api.Assertions.*;
import com.nimbusds.oauth2.sdk.token.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class AuthClientClientCredentialsTest {
  @Test void mapsBearerTokensToTokenSet() {
    BearerAccessToken at = new BearerAccessToken("acc", 300, null); // expires_in=300
    Tokens tokens = new Tokens(at, null);
    io.github.xzawed.keycloak.core.TokenSet ts = AuthClient.toTokenSet(tokens, 1000L);
    assertEquals("acc", ts.getAccessToken());
    assertEquals(Instant.ofEpochSecond(1300), ts.getExpiresAt());
    assertEquals("Bearer", ts.getTokenType());
  }

  // 터무니없는 expires_in 은 원시 DateTimeException 으로 샜다(더하기가 넘치면 과거로 감겼다) — 먼 미래로 포화한다. 그 값은
  // 소비자가 toEpochMilli 로 옮길 수 있는 마지막 초다.
  @Test void expires_in_overflow_saturates() {
    long now = Instant.now().getEpochSecond();
    Instant latest = Instant.ofEpochSecond(Long.MAX_VALUE / 1000);
    for (long lifetime : new long[] {Long.MAX_VALUE, Long.MAX_VALUE - now, 99_999_999_999_999_999L, Long.MAX_VALUE / 1000 - now + 1}) {
      var ts = AuthClient.toTokenSet(new Tokens(new BearerAccessToken("acc", lifetime, null), null), now);
      assertEquals(latest, ts.getExpiresAt(), "expires_in " + lifetime);
      assertTrue(ts.getExpiresAt().toEpochMilli() > 0);
      assertFalse(ts.isExpired(java.time.Clock.systemUTC(), java.time.Duration.ofSeconds(30)));
    }
    var last = AuthClient.toTokenSet(new Tokens(new BearerAccessToken("acc", Long.MAX_VALUE / 1000 - now, null), null), now);
    assertEquals(latest, last.getExpiresAt());
    var negative = AuthClient.toTokenSet(new Tokens(new BearerAccessToken("acc", Long.MIN_VALUE, null), null), now);
    assertTrue(negative.isExpired(java.time.Clock.systemUTC(), java.time.Duration.ZERO));
  }
}
