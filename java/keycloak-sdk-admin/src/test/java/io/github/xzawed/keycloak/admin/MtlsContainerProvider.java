package io.github.xzawed.keycloak.admin;

import java.net.URI;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLContext;
import org.jboss.resteasy.client.jaxrs.spi.ClientConfigProvider;

/**
 * 컨테이너(WildFly Elytron 등)의 {@link ClientConfigProvider} 대역 — 서비스 파일로만 보이게 한다({@code AdminMtlsTest} 가 스레드
 * 문맥 로더에 건다). 그 TLS 정책은 JVM 기본({@link SSLContext#getDefault()} — 시험 CA 를 믿지 않는다)이고, RESTEasy 가 그 정책을
 * 물은 횟수를 센다. 자격 · 토큰은 주지 않는다(null — RESTEasy 의 필터는 아무것도 달지 않는다).
 */
public final class MtlsContainerProvider implements ClientConfigProvider {
  static final AtomicInteger SSL_CONTEXT_CALLS = new AtomicInteger();

  @Override public String getUsername(URI uri) {
    return null;
  }

  @Override public String getPassword(URI uri) {
    return null;
  }

  @Override public String getBearerToken(URI uri) {
    return null;
  }

  @Override public SSLContext getSSLContext(URI uri) {
    SSL_CONTEXT_CALLS.incrementAndGet();
    try {
      return SSLContext.getDefault();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
