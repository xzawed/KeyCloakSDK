package io.github.xzawed.keycloak.admin;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * mTLS 시험 재료 — {@code scripts/test/gen-test-tls.sh} 가 만든 {@code src/test/resources/tls} 의 PEM(시험 CA · localhost/127.0.0.1 서버 ·
 * 클라이언트, EC P-256 PKCS#8)으로 서버와 클라이언트의 {@link SSLContext} 를 짓는다. 키 파일의 표식 「TESTING KEY」 는 메모리에서
 * 「PRIVATE KEY」 로 되돌린다(비밀 스캐너가 커밋된 시험 키를 신고하지 않게 — 생성 스크립트의 머리).
 */
final class MtlsFixtures {
  private static final char[] PASSWORD = "changeit".toCharArray();

  private MtlsFixtures() {}

  static X509Certificate cert(String name) throws Exception {
    try (InputStream in = resource(name)) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
  }

  static PrivateKey key(String name) throws Exception {
    String pem;
    try (InputStream in = resource(name)) {
      pem = new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("TESTING KEY", "PRIVATE KEY");
    }
    String body = pem.replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
        .replaceAll("\\s", "");
    return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(body)));
  }

  /** {@code trustCa} 면 시험 CA 만 믿고(기본 신뢰를 대체), {@code identity} 가 있으면 그 이름의 인증서 · 키를 내민다. */
  static SSLContext context(boolean trustCa, String identity) throws Exception {
    KeyManagerFactory kmf = null;
    if (identity != null) {
      KeyStore ks = KeyStore.getInstance("PKCS12");
      ks.load(null, null);
      ks.setKeyEntry(identity, key(identity + "-key.pem"), PASSWORD,
          new Certificate[] {cert(identity + ".pem"), cert("ca.pem")});
      kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
      kmf.init(ks, PASSWORD);
    }
    TrustManagerFactory tmf = null;
    if (trustCa) {
      KeyStore trust = KeyStore.getInstance("PKCS12");
      trust.load(null, null);
      trust.setCertificateEntry("ca", cert("ca.pem"));
      tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      tmf.init(trust);
    }
    SSLContext ctx = SSLContext.getInstance("TLS");
    ctx.init(kmf == null ? null : kmf.getKeyManagers(), tmf == null ? null : tmf.getTrustManagers(), null);
    return ctx;
  }

  /** 시험 CA 가 서명한 클라이언트 인증서를 <b>요구하는</b> 루프백 HTTPS 서버(아직 시작하지 않았다). */
  static HttpsServer server() throws Exception {
    SSLContext tls = context(true, "server");
    HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.setHttpsConfigurator(new HttpsConfigurator(tls) {
      @Override public void configure(HttpsParameters params) {
        SSLParameters p = tls.getDefaultSSLParameters();
        p.setNeedClientAuth(true);
        params.setSSLParameters(p);
      }
    });
    return server;
  }

  /** 이 교환의 TLS 세션이 내민 클라이언트 인증서의 주체 — 없으면 null. */
  static String peer(HttpsExchange ex) {
    try {
      return ((X509Certificate) ex.getSSLSession().getPeerCertificates()[0]).getSubjectX500Principal().getName();
    } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
      return null;
    }
  }

  private static InputStream resource(String name) throws IOException {
    try (InputStream in = MtlsFixtures.class.getResourceAsStream("/tls/" + name)) {
      if (in == null) throw new IOException("missing test fixture tls/" + name);
      return new ByteArrayInputStream(in.readAllBytes());
    }
  }
}
