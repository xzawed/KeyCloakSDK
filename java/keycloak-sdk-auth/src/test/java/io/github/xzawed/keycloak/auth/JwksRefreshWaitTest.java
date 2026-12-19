package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.*;

import com.nimbusds.jose.jwk.source.CachingJWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/**
 * 다른 호출의 JWKS 조회 뒤에서 기다리는 호출자의 대기 상한(등록부 audit-1218-hardcoding (d)).
 *
 * <p>Nimbus 캐시는 조회를 하나만 내보내고 나머지 호출자를 {@code cacheRefreshTimeout} 동안 잠금에서 기다리게 한다. 그 값이
 * Nimbus 기본(15초)이면 설정의 connect + read 타임아웃(기본 40초)이 허용하는 조회가 끝나기 전에 기다리던 호출자가 「Timeout
 * while waiting for cache refresh」 로 실패한다. 그래서 대기 상한은 connect + read 다 — 조회 하나가 쓸 수 있는 최대 시간.
 *
 * <p>⚠️ 기대값은 <b>리터럴</b>이다 — 설정에서 파생하면 배선을 지운 변이와 같은 식을 계산해 초록으로 남는다. 15초를 기다리는
 * 느린 서버 시험 대신 체인 맨 위 캐시의 값을 직접 읽는다(빠르고 결정적이다).
 */
class JwksRefreshWaitTest {

  private static long refreshWaitOf(KeycloakConfig cfg) {
    JWKSetSource<?> top = assertInstanceOf(JWKSetBasedJWKSource.class,
        JwtValidator.forRealm(OidcMetadata.forRealm(cfg), cfg, "app").jwkSource()).getJWKSetSource();
    return assertInstanceOf(CachingJWKSetSource.class, top).getCacheRefreshTimeout();
  }

  private static KeycloakConfig.Builder base() {
    return KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app");
  }

  @Test
  void jwksRefreshWait_isConnectPlusReadTimeout() {
    KeycloakConfig cfg = base().connectTimeout(Duration.ofSeconds(7)).readTimeout(Duration.ofSeconds(20)).build();
    assertEquals(27_000L, refreshWaitOf(cfg), "기다리는 호출자가 조회 하나의 최대 시간(connect + read)보다 먼저 포기한다");
  }

  @Test
  void jwksRefreshWait_defaultsToFortySeconds_notNimbusFifteen() {
    assertEquals(40_000L, refreshWaitOf(base().build()), "기본 connect 10초 + read 30초");
  }

  /**
   * 상한 270초 — Nimbus 는 refresh-ahead(30초) + 대기 상한이 캐시 TTL(300초)을 넘으면 {@code build()} 에서
   * IllegalArgumentException 을 던진다(경계가 잡지 않아 공개 API 로 샌다). 그래서 270초에서 자른다 — 정확히 270초는 그대로,
   * 1 ms 넘으면 270초, 두 타임아웃이 각각 int 최대여도(합이 int 를 넘는다) 270초다.
   */
  @Test
  void jwksRefreshWait_isCappedAt270s_belowTheCacheLifetime() {
    assertEquals(270_000L, refreshWaitOf(
        base().connectTimeout(Duration.ofSeconds(100)).readTimeout(Duration.ofSeconds(170)).build()));
    assertEquals(270_000L, refreshWaitOf(
        base().connectTimeout(Duration.ofSeconds(100)).readTimeout(Duration.ofMillis(170_001)).build()));
    Duration max = Duration.ofMillis(Integer.MAX_VALUE);
    assertEquals(270_000L, refreshWaitOf(base().connectTimeout(max).readTimeout(max).build()));
  }
}
