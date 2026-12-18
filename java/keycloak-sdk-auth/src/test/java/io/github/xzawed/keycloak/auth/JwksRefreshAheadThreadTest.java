package io.github.xzawed.keycloak.auth;

import static org.junit.jupiter.api.Assertions.*;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * JWKS refresh-ahead 스레드 — Nimbus 기본값은 검증기마다 단일 스레드 executor(비데몬 스레드)를 만들고 닫지 않는다(검증기 20개 →
 * 살아 있는 스레드 20개 · JVM 종료가 늦어진다). SDK 는 프로세스 하나의 공유 executor(데몬 · 이름 {@code keycloak-sdk-jwks-refresh-<n>}
 * · 놀면 스레드가 사라진다)를 Nimbus 에 넘긴다. 캐시 TTL 300초와 refresh-ahead 의미는 그대로다({@link JwksMaxAgeTest}).
 *
 * <p>refresh-ahead 는 TTL 의 마지막 30초에 온 검증이 캐시로 통과하면서 백그라운드 조회를 executor 에 넘긴다 — 그래서 검증기마다
 * 가짜 시계로 299초에 한 번 더 검증하고, IdP 가 검증기 수 × 2 번 불릴 때까지 기다린다(백그라운드 조회가 실제로 돌았다는 증거).
 */
class JwksRefreshAheadThreadTest {

  private static final String CERTS = "/realms/r/protocol/openid-connect/certs";
  private static final int VALIDATORS = 20;

  @Test
  void twentyValidators_refreshAhead_leavesNoNonDaemonThread_andThePoolStaysBounded() throws Exception {
    Set<Thread> before = Set.copyOf(Thread.getAllStackTraces().keySet());
    RSAKey k1 = new RSAKeyGenerator(2048).keyID("k1").generate();
    Idp idp = new Idp(k1);
    try {
      KeycloakConfig cfg = KeycloakConfig.builder().serverUrl(idp.baseUrl()).realm("r").clientId("app").build();
      OidcMetadata md = OidcMetadata.forRealm(cfg);
      String token = token(k1, md.getIssuer());
      List<AtomicLong> clocks = new ArrayList<>();
      List<JwtValidator> validators = new ArrayList<>();
      for (int i = 0; i < VALIDATORS; i++) {
        JwtValidator production = JwtValidator.forRealm(md, cfg, Set.of(JWSAlgorithm.RS256), "app");
        AtomicLong now = new AtomicLong(System.currentTimeMillis());
        clocks.add(now);
        validators.add(JwtValidator.withJwkSource(new FakeClockJwkSource(production.jwkSource(), now),
            md.getIssuer(), "app", Set.of(JWSAlgorithm.RS256), cfg.getClockSkew()));
      }
      for (JwtValidator v : validators) assertEquals("k1", v.validate(token).getSubject());
      assertEquals(VALIDATORS, idp.hits.get());
      for (int i = 0; i < VALIDATORS; i++) {
        clocks.get(i).addAndGet(299_000L); // refresh-ahead 창(TTL 의 마지막 30초) 안
        assertEquals("k1", validators.get(i).validate(token).getSubject());
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      while (idp.hits.get() < 2 * VALIDATORS && System.nanoTime() < deadline) Thread.sleep(50);
      assertEquals(2 * VALIDATORS, idp.hits.get(), "검증기마다 백그라운드 조회가 한 번씩 돌아야 한다 — refresh-ahead 가 안 돌면 이 시험은 공허하다");
    } finally {
      idp.close();
    }

    List<Thread> born = Thread.getAllStackTraces().keySet().stream()
        .filter(t -> !before.contains(t) && t.isAlive())
        .collect(Collectors.toList());
    List<String> nonDaemon = born.stream().filter(t -> !t.isDaemon()).map(Thread::getName).collect(Collectors.toList());
    System.out.println("[refresh-ahead] new threads: "
        + born.stream().map(t -> t.getName() + (t.isDaemon() ? "(daemon)" : "")).collect(Collectors.toList()));
    assertEquals(List.of(), nonDaemon, "refresh-ahead 가 비데몬 스레드를 남겼다 — JVM 종료를 막는다");

    // 프로세스 전체에서 센다 — 앞선 시험이 만든 풀 스레드가 keep-alive 안에 살아 있으면 이 시험에서 새로 태어나지 않는다.
    long refresh = Thread.getAllStackTraces().keySet().stream()
        .filter(t -> t.isAlive() && t.getName().startsWith("keycloak-sdk-jwks-refresh-")).count();
    assertTrue(refresh >= 1, "백그라운드 조회가 SDK 공유 executor 에서 돌지 않았다");
    assertTrue(refresh <= JwksRefreshExecutor.MAX_THREADS,
        "공유 풀의 스레드 수가 상한을 넘었다: " + refresh + " > " + JwksRefreshExecutor.MAX_THREADS);
  }

  /** 공유 풀의 모양 — 하나뿐이고(검증기마다 새로 만들지 않는다) 놀면 스레드가 사라진다. */
  @Test
  void theSharedPool_isOneInstance_withIdleTimeout() {
    ThreadPoolExecutor pool = JwksRefreshExecutor.shared();
    assertSame(pool, JwksRefreshExecutor.shared());
    assertTrue(pool.allowsCoreThreadTimeOut(), "놀고 있는 스레드가 사라지지 않는다");
    assertTrue(pool.getKeepAliveTime(TimeUnit.SECONDS) <= 60);
    assertEquals(JwksRefreshExecutor.MAX_THREADS, pool.getMaximumPoolSize());
    assertFalse(pool.isShutdown());
  }

  private static String token(RSAKey key, String issuer) throws Exception {
    SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
        new JWTClaimsSet.Builder().claim("typ", "Bearer").issuer(issuer).audience("app").subject(key.getKeyID())
            .expirationTime(new Date(System.currentTimeMillis() + 600_000)).build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  /** {@link JWKSetBasedJWKSource#get} 를 줄 단위로 옮겼다 — 시각만 {@code now} 에서 읽는다({@link JwksMaxAgeTest} 와 같다). */
  private static final class FakeClockJwkSource implements JWKSource<SecurityContext> {
    private final JWKSetSource<SecurityContext> chain;
    private final AtomicLong now;

    @SuppressWarnings("unchecked")
    FakeClockJwkSource(JWKSource<SecurityContext> production, AtomicLong now) {
      this.chain = assertInstanceOf(JWKSetBasedJWKSource.class, production).getJWKSetSource();
      this.now = now;
    }

    @Override
    public List<JWK> get(JWKSelector jwkSelector, SecurityContext context) throws KeySourceException {
      long currentTime = now.get();
      JWKSet jwkSet = chain.getJWKSet(JWKSetCacheRefreshEvaluator.noRefresh(), currentTime, context);
      List<JWK> select = jwkSelector.select(jwkSet);
      if (select.isEmpty()) {
        JWKSet recentJwkSet =
            chain.getJWKSet(JWKSetCacheRefreshEvaluator.referenceComparison(jwkSet), currentTime, context);
        select = jwkSelector.select(recentJwkSet);
      }
      return select;
    }
  }

  private static final class Idp implements AutoCloseable {
    final AtomicInteger hits = new AtomicInteger();
    private final byte[] body;
    private final com.sun.net.httpserver.HttpServer server;

    Idp(RSAKey key) throws Exception {
      body = new JWKSet(List.<JWK>of(key.toPublicJWK())).toString().getBytes(StandardCharsets.UTF_8);
      server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(CERTS, ex -> {
        hits.incrementAndGet();
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(200, body.length);
        try (java.io.OutputStream os = ex.getResponseBody()) {
          os.write(body);
        }
      });
      server.start();
    }

    String baseUrl() {
      return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
      server.stop(0);
    }
  }
}
