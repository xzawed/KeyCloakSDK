package io.github.xzawed.keycloak.admin;

import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import org.keycloak.admin.client.Keycloak;

/**
 * 호출자 값을 URL 경로 조각 하나로 바꾸는 자리 — 값을 경로에 넣는 파사드 메서드 열다섯(get · update · delete × users · clients · groups ·
 * roles(이름) · realms(realm 이름))이 모두 이것을 지난다(묶음 w, 아홉 언어 공통 계약). 세 가지를 함께 한다:
 * <ol>
 *   <li>값 {@code .} · {@code ..}(정확히 그 문자열)는 admin 요청 전에 {@link KeycloakTransportException}({@link #DOT_SEGMENT}, 원인
 *       없음 — 값을 인용하지 않는다)이다. 다른 레인에서는 HTTP 클라이언트가 점 조각을 풀어 {@code users.delete("..")} 가
 *       {@code DELETE /admin/realms/<realm>/} 이 되었고 실 Keycloak 26.6 이 그 realm 을 지웠다.</li>
 *   <li>UTF-8 로 인코딩할 수 없는 값(짝 없는 서로게이트)도 admin 요청 전에 같은 예외({@link #UNENCODABLE_SEGMENT}, 원인 없음)이다.</li>
 *   <li>그 밖의 값은 정확히 <b>한</b> 조각이다 — UTF-8 바이트 중 RFC 3986 unreserved({@code A-Z a-z 0-9 - . _ ~}) 밖은 전부 대문자
 *       {@code %XX}.</li>
 * </ol>
 *
 * <p>⚠️ 인코딩한 조각을 admin-client 의 {@code @PathParam} 에 넘기면 안 된다 — RESTEasy 6.2 의 클라이언트 프록시는 그 값을
 * {@code Encode.encodePath(Segment)AsIs} 로 다시 인코딩해 {@code %} 가 {@code %25} 가 되고(이중 인코딩), sub-delims
 * ({@code ! $ & ' ( ) * + , ; =})와 {@code : @} 는 날것으로 둔다({@code ;} 는 서버에서 행렬 매개변수의 시작이다). 게다가 하위 자원
 * 로케이터({@code get(id)})는 {@code /} 를 인코딩하지만 직접 메서드({@code delete(id)} · {@code deleteRole(name)})는 {@code @Encoded}
 * 여부를 encodeSlashInPath 자리에 넘겨 {@code /} 를 날것으로 보냈다({@code ProcessorFactory} → {@code PathParamProcessor}). 그래서
 * 대상 URL 을 여기서 지어({@link #items}) admin-client 의 공개 {@link Keycloak#proxy(Class, URI)} 로 그 자원 프록시를 얻는다 — 같은
 * 클라이언트 · 같은 토큰 필터이고, 날것 URI 는 엔진까지 그대로 간다({@code AdminPathSegmentTest} 가 서버가 받은 날것 대상으로 잰다).
 */
final class AdminPath {
  static final String DOT_SEGMENT = "admin request failed: a path segment cannot be \".\" or \"..\"";
  static final String UNENCODABLE_SEGMENT = "admin request failed: a path segment has no valid UTF-8 encoding";
  static final String NULL_SEGMENT = "admin request failed: a path segment cannot be null";

  /** RFC 3986 unreserved — 그대로 나가는 바이트는 이것뿐이다. */
  private static final String UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~";

  private static final char[] HEX = "0123456789ABCDEF".toCharArray();

  private AdminPath() {}

  /**
   * {@code value} 를 경로 조각 하나로 — {@code .} · {@code ..} 와 UTF-8 로 인코딩할 수 없는 값(짝 없는 서로게이트)은
   * {@link KeycloakTransportException}이고 null 도 같은 예외({@link #NULL_SEGMENT})다. 요청은 아무것도 나가지 않는다. ({@code getBytes} 는 짝 없는 서로게이트를 {@code ?} 로 바꿔
   * {@code %3F} 로 나갔다.)
   */
  static String segment(String value) {
    // null 은 CharBuffer.wrap 의 JDK NullPointerException 으로 공개 API 에 샜다(§4) — 다른 거부와 같은 레인 · 같은 모양이다.
    if (value == null) {
      throw new KeycloakTransportException(NULL_SEGMENT, null);
    }
    if (".".equals(value) || "..".equals(value)) {
      throw new KeycloakTransportException(DOT_SEGMENT, null);
    }
    byte[] bytes;
    try {
      ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .encode(CharBuffer.wrap(value));
      bytes = new byte[encoded.remaining()];
      encoded.get(bytes);
    } catch (CharacterCodingException e) {
      throw new KeycloakTransportException(UNENCODABLE_SEGMENT, null);
    }
    return percentEncode(bytes, false);
  }

  /**
   * {@code bytes} 중 RFC 3986 unreserved({@code A-Z a-z 0-9 - . _ ~}) — {@code keepApostrophe} 면 {@code '} 도 — 는 그대로, 나머지는
   * 대문자 {@code %XX}. admin 경로 조각({@link #segment})과 레인 issuer 의 realm 조각({@code ClientAssertionFilter.issuer})이 함께 쓰는
   * 이 모듈의 하나뿐인 인코더다 — 둘은 {@code '} 하나만 다르다.
   */
  static String percentEncode(byte[] bytes, boolean keepApostrophe) {
    StringBuilder out = new StringBuilder(bytes.length * 3);
    for (byte b : bytes) {
      int c = b & 0xFF;
      if (UNRESERVED.indexOf(c) >= 0 || (keepApostrophe && c == '\'')) {
        out.append((char) c);
      } else {
        out.append('%').append(HEX[c >> 4]).append(HEX[c & 0xF]);
      }
    }
    return out.toString();
  }

  /**
   * {@code collection} 아래 한 자원 — {@link #segment} 가 낸 조각 하나를 받아 {@code <collection>/<조각>} 에 겨눈 admin-client 프록시를
   * 돌려준다. 프록시를 짓는 것은 요청을 보내지 않는다(요청은 그 프록시의 메서드가 보낸다). 받는 값은 {@link #segment} 가 낸 조각들을 상수
   * 조각으로 이은 것일 수도 있다 — 그룹 가입({@link GroupMembership})의 {@code <사용자 조각>/groups/<그룹 조각>}, 클라이언트 역할의
   * {@code <클라이언트 조각>/roles/<역할 조각>} 처럼 값이 둘인 경로가 그렇다.
   */
  static <T> Function<String, T> items(Keycloak keycloak, URI collection, Class<T> type) {
    return new Items<>(keycloak, collection.toString(), type);
  }

  /**
   * {@link #items} 의 함수 — 람다가 아니라 이름 있는 클래스다. 파사드가 이것을 필드로 쥐므로 {@code FacadeDumpTest} 의 걷기가 닿고,
   * {@code HostilePathMatrixTest} 가 닿은 타입을 이름으로 다시 읽는다 — 람다의 숨은 클래스({@code AdminPath$$Lambda/0x…})는 그 이름으로
   * 읽히지 않는다(실측: {@code ClassNotFoundException}).
   */
  private static final class Items<T> implements Function<String, T> {
    private final Keycloak keycloak;
    private final String base;
    private final Class<T> type;

    Items(Keycloak keycloak, String base, Class<T> type) {
      this.keycloak = keycloak;
      this.base = base;
      this.type = type;
    }

    @Override
    public T apply(String segment) {
      return keycloak.proxy(type, URI.create(base + "/" + segment));
    }
  }
}
