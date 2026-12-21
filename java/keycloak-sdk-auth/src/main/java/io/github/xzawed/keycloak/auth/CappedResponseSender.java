package io.github.xzawed.keycloak.auth;

import com.nimbusds.common.contenttype.ContentType;
import com.nimbusds.oauth2.sdk.http.HTTPRequest;
import com.nimbusds.oauth2.sdk.http.HTTPResponse;
import io.github.xzawed.keycloak.core.ResponseLimits;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSocketFactory;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpEntityEnclosingRequestBase;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.entity.ByteArrayEntity;

/**
 * Nimbus {@code HTTPRequest.send()} 와 같은 일을 하되 응답 본문을 {@link ResponseLimits#MAX_TOKEN_RESPONSE_BYTES} 까지만 읽는
 * 송신 — {@link AuthClient} 의 토큰(세 그랜트)·introspection·logout 요청이 전부 {@link #send} 로 나간다.
 *
 * <p>왜: Nimbus 의 {@code send()} 는 본문을 readLine 고리로 끝까지 담는다(크기 설정이 없다) — 쓸 수 있는 토큰 뒤에 JSON 공백
 * 32 MiB 를 붙인 응답을 다섯 레인이 받아들였고 호출 하나가 약 235 MB 를 할당했다(실측 — {@code TokenResponseCapTest}). 오류
 * 상태의 본문도 같은 고리였다.
 *
 * <p>운송은 {@link BoundedTransport} 다 — JDK 의 HttpURLConnection 은 트레일러에 한도가 없었고 상한을 넘은 청크 본문을 닫으며 쌓인
 * 바이트를 제곱 비용으로 풀었다(그 클래스 설명). 요청은 Nimbus 가 이 요청으로 HttpURLConnection 에 실었을 그대로 만든다({@link
 * #toApache}): 메서드·URL·헤더 표(제한 헤더는 HttpURLConnection 처럼 버린다)·POST/PUT 의 Content-Type 과 본문(플랫폼 기본 문자셋 —
 * Nimbus 의 {@code OutputStreamWriter} 와 같다)·연결/읽기 타임아웃. TLS 근원은 이 요청의 소켓 팩토리(설정한 {@code sslContext} 가
 * 있으면 {@code AuthClient.applyTimeouts} 가 건다)와 검증기이고, 없으면 Nimbus 의
 * 기본값이다({@code HTTPRequest.getDefaultSSLSocketFactory()} — Nimbus 가 클래스 초기화 때 잡아 둔 값, 오늘 그대로). ⚠️ 리다이렉트는
 * 요청의 플래그와 무관하게 따르지 않는다 — 모든 호출부가 {@code AuthClient.applyTimeouts} 로 끄는 값이고(SSRF 하드닝), 이 송신은
 * 그것을 따르는 길을 아예 두지 않는다. 요청의 프록시({@code HTTPRequest.setProxy})는 보지 않는다 — SDK 가 설정하지 않는 값이고,
 * 시스템 프록시({@code http(s).proxyHost})는 따른다.
 *
 * <p>상한 안의 본문은 Nimbus 와 같은 문자열로 만든다({@link #asNimbusReadsIt}) — 파서가 받는 입력이 지금과 같다. 그 본문은 EOF 까지
 * 읽으므로 연결은 운송의 풀로 돌아가 다음 호출이 다시 쓴다(HttpURLConnection 의 keep-alive 처럼). 상한을 넘으면 나머지를 읽지 않고
 * <b>그 연결을 끊은 뒤</b>(풀에 돌려주지 않는다 — 평문은 그 자리에서 끝나고, HTTPS 는 JSSE 가 닫으며 이미 도착한 바이트를 버린다)
 * {@link TooLarge} 를 던지고, 호출부가 그 레인의 {@code KeycloakTransportException} 으로 바꾼다. SDK 가 요청하고 쥐는 것은 상한+1
 * 바이트까지다({@link #readWithinCap}). 운송은 내용 코딩을 요청하지도 풀지도 않으므로 센 바이트가 받은 바이트다. 그 본문을 읽는 동안
 * 연결에서 받는 틀(청크 머리·트레일러 포함)은 상한의 8 배까지다({@code BoundedTransport.wireBounded}).
 *
 * <p>인스턴스 상태가 없다 — 호출 하나의 스택에만 사는 값(연결·본문)을 필드로 쥐지 않는다.
 */
final class CappedResponseSender {
  private CappedResponseSender() {}

  /** Nimbus 가 본문을 쓰는 메서드({@code toHttpURLConnection} 의 {@code setDoOutput(true)}) — 나머지는 본문 없이 보낸다. */
  private static final Set<HTTPRequest.Method> WITH_BODY = EnumSet.of(HTTPRequest.Method.POST, HTTPRequest.Method.PUT);

  /** {@code request.send()} 대신 — 같은 요청·같은 응답이되 본문은 상한까지만 읽는다. {@code what} 은 넘침 메시지의 주어다. */
  static HTTPResponse send(HTTPRequest request, String what) throws IOException {
    return request.send(sameRequest -> receive(request, what, false));
  }

  /**
   * {@link #send} 와 같되 본문을 <b>쓸 수 있는가</b>를 판정한다({@link #unusable} — UTF-8 이 아니다 · JSON 텍스트가 아니다 · 짝 없는
   * 서로게이트의 이스케이프 · 같은 멤버 이름을 두 번 쓴 객체). 미디어 타입이 {@code application/json} 인 200 의 쓸 수 없는 본문은
   * {@link NotUtf8}(끝까지 온 응답을 쓸 수 없다 — 호출부가 그 레인의 인증 오류로 바꾼다 — JSON 텍스트가 아닌 본문만은
   * {@link TokenResponses} 가 JSON 이 아닌 본문과 같은 거부로 보낸다)이고, 그 밖의 응답은 판정을 실은 {@link Judged} 다 — 다른 미디어 타입의 200 은
   * {@link TokenResponses} 가 Content-Type 으로 거부하고(본문이 무엇이든 — 묶음 r 계약 R3), 오류 상태의 쓸 수 없는 본문은 코드를 싣지
   * 않는다(R2 — 판정은 상태가 한다, 사유 문구는 지금처럼 읽는다). 토큰(세 그랜트)·introspection 이 이것을 지난다 — 그 200 본문은 JSON 이고
   * RFC 8259 §8.1 은 UTF-8 이다. ⚠️ Nimbus 와 같은 디코딩({@link #asNimbusReadsIt})은 잘못된 바이트를 U+FFFD 로 바꿔 <b>받아들였다</b> —
   * IdP 가 내지 않은 토큰(ok · U+FFFD 둘 · vc)·바뀐 클레임이 성공으로 나갔다(실측 — {@code TokenResponseClassTest}). 이름을 두 번 쓴
   * 본문은 json-smart 가 마지막 값을 써 받아들였고, 그 400 은 마지막 {@code error} 를 코드로 실었다(main aa0a5339 —
   * {@code RepeatedMemberNameTest}). 200 이 아닌 2xx 도 오류 상태다(토큰 응답의 성공은 200 하나 — 등록부
   * token-success-status-range-divergent): 같은 본문의 400 과 같은 판정이다(등록부 token-response-residual-divergence C). 선언된
   * charset 도 보지 않는다(RFC 8259 §11 — application/json 에는 효과가 없다). logout 은 본문을 쓰지 않으므로 {@link #send} 다. 유효한
   * UTF-8 은 지금과 같은 문자열이다.
   *
   * <p>⚠️ Nimbus 의 {@code HTTPRequest.send(HTTPRequestSender)} 를 지나지 않는다 — 그것은 송신의 응답을 새 {@link HTTPResponse} 에
   * 옮겨(상태 · 메시지 · 헤더 · 본문) {@link Judged} 의 판정을 잃는다. 옮기는 값은 {@link #toNimbus} 가 이미 그대로 담은 것이다.
   */
  static HTTPResponse sendStrict(HTTPRequest request, String what) throws IOException {
    return receive(request, what, true);
  }

  private static HTTPResponse receive(HTTPRequest request, String what, boolean strict) throws IOException {
    SSLSocketFactory tls = request.getSSLSocketFactory() != null
        ? request.getSSLSocketFactory() : HTTPRequest.getDefaultSSLSocketFactory();
    HostnameVerifier verifier = request.getHostnameVerifier() != null
        ? request.getHostnameVerifier() : HTTPRequest.getDefaultHostnameVerifier();
    return BoundedTransport.exchange(toApache(request), tls, verifier, request.getConnectTimeout(), request.getReadTimeout(),
        ResponseLimits.MAX_TOKEN_RESPONSE_BYTES, (head, body) -> toNimbus(head, body, what, strict));
  }

  /**
   * Nimbus {@code toHttpURLConnection()} 이 HttpURLConnection 에 싣는 그대로의 요청. ⚠️ 본문을 싣는 요청에 Content-Type 이 없을 때
   * HttpURLConnection 이 덧붙이는 {@code application/x-www-form-urlencoded} 는 따라하지 않는다 — SDK 의 요청은 모두 그것을 단다.
   */
  static HttpRequestBase toApache(HTTPRequest request) {
    String method = request.getMethod().name();
    boolean withBody = WITH_BODY.contains(request.getMethod());
    HttpRequestBase out;
    if (withBody) {
      HttpEntityEnclosingRequestBase enclosing = new HttpEntityEnclosingRequestBase() {
        @Override public String getMethod() {
          return method;
        }
      };
      // 본문이 없어도 본문을 싣는 요청이다 — HttpURLConnection 처럼 Content-Length: 0
      if (request.getBody() != null) enclosing.setEntity(new ByteArrayEntity(request.getBody().getBytes(Charset.defaultCharset())));
      out = enclosing;
    } else {
      out = new HttpRequestBase() {
        @Override public String getMethod() {
          return method;
        }
      };
    }
    out.setURI(URI.create(request.getURL().toString()));
    BoundedTransport.addHeaders(out, request.getHeaderMap());
    if (withBody) {
      ContentType type = request.getEntityContentType();
      if (type != null) out.setHeader("Content-Type", type.toString()); // Nimbus 의 setRequestProperty — 표의 값을 대신한다
    }
    BoundedTransport.addJdkDefaults(out, request.getURL());
    return out;
  }

  private static HTTPResponse toNimbus(HttpResponse head, InputStream in, String what, boolean strict) throws IOException {
    byte[] body = readWithinCap(in);
    if (body == null) throw new TooLarge(what);
    int status = head.getStatusLine().getStatusCode();
    String text = asNimbusReadsIt(body);
    String unusable = strict ? unusable(body, text) : null;
    HTTPResponse response = strict ? new Judged(status, unusable) : new HTTPResponse(status);
    response.setStatusMessage(head.getStatusLine().getReasonPhrase());
    for (Map.Entry<String, List<String>> header : BoundedTransport.grouped(head).entrySet()) {
      response.setHeader(header.getKey(), header.getValue().toArray(new String[0]));
    }
    // JSON 텍스트가 아닌 본문(NOT_JSON_TEXT)은 여기서 거부하지 않는다 — TokenResponses 가 JSON 이 아닌 본문과 같은 거부로 보낸다
    if (unusable != null && !NOT_JSON_TEXT.equals(unusable) && status == HTTPResponse.SC_OK
        && TokenResponses.isJsonMediaType(TokenResponses.contentType(response))) {
      throw new NotUtf8(what, unusable);
    }
    response.setBody(text);
    return response;
  }

  /**
   * 본문이 JSON 텍스트가 아닌 까닭({@link #unusable} — 맨 앞 BOM · 0x00 바이트). 메시지에 쓰지 않는다: 200 {@code application/json} 이면
   * JSON 이 아닌 본문과 같은 거부(그 레인의 「… request error」)이고, 그 밖의 상태는 JSON 이 아닌 본문처럼 코드도 설명도 없다
   * ({@link TokenResponses#tokenError}).
   */
  static final String NOT_JSON_TEXT = "is not JSON text";

  /**
   * 본문을 쓸 수 없는 까닭(메시지의 끝 — 본문을 인용하지 않는다), 쓸 수 있으면 null. 순서가 정해져 있다 — 둘에 걸리면 앞의 것이다: UTF-8
   * 이 아니다 → JSON 텍스트가 아니다({@link #NOT_JSON_TEXT} — 맨 앞 BOM · 0x00 바이트) → 짝 없는 서로게이트의 이스케이프
   * ({@link #holdsUnpairedSurrogate}) → 같은 멤버 이름을 두 번 쓴 객체({@link TokenResponses#namesAMemberTwice} — {@code text} 는 Nimbus
   * 가 해석할 바로 그 문자열이다).
   */
  static String unusable(byte[] body, String text) {
    if (!isUtf8(body)) return "is not valid UTF-8";
    if (startsWithBom(body) || holdsNul(body)) return NOT_JSON_TEXT;
    if (holdsUnpairedSurrogate(body)) return "holds an unpaired surrogate escape";
    if (TokenResponses.namesAMemberTwice(text)) return TokenResponses.REPEATED_NAME;
    return null;
  }

  /**
   * 맨 앞 세 바이트가 UTF-8 BOM(EF BB BF)인가 — JSON 텍스트는 BOM 으로 시작하지 않는다(RFC 8259 §8.1). json-smart 도 그 본문을 해석하지
   * 않지만 판정은 여기서 한다 — 그래야 순서(맨 앞 BOM → 짝 없는 서로게이트)가 선다. admin 가드 {@code TokenResponseGuard.startsWithBom}
   * 이 쌍둥이다.
   */
  static boolean startsWithBom(byte[] body) {
    return body.length >= 3 && (((body[0] & 0xFF) << 16) | ((body[1] & 0xFF) << 8) | (body[2] & 0xFF)) == 0xEFBBBF;
  }

  /**
   * 0x00 바이트를 품는가 — UTF-8 에서 U+0000 은 0x00 바이트뿐이고, JSON 텍스트는 그것을 날것으로 싣지 못한다(RFC 8259 §7 — 문자열 안에서는
   * 이스케이프다). ⚠️ json-smart 는 값 뒤의 0x00 을 받아들였다 — 그 200 의 토큰 · active=true 를 썼고 그 400 은 코드를 실었다(3058c486
   * 실측 — {@code RepeatedMemberNameTest} 의 nul 칸). admin 가드 {@code TokenResponseGuard.holdsNul} 이 쌍둥이다.
   */
  static boolean holdsNul(byte[] body) {
    for (byte b : body) {
      if (b == 0) return true;
    }
    return false;
  }

  /**
   * 상한+1 바이트까지만 읽는다(넘침을 알아챌 한 바이트) — 넘치면 null. {@code readNBytes(int)} 는 남은 길이 너머를 요청하지 않고 JDK
   * 기본 조각(17: 8 KiB · 21: 16 KiB)으로 <b>읽은 만큼만</b> 할당한다 — 작은 본문은 작은 배열이고, 넘치는 본문도 상한의 약 두
   * 배(읽은 조각 + 그것을 이은 배열)다. 상한만 한 버퍼를 미리 잡지 않는다(그러면 요청 하나하나가 상한을 할당한다).
   */
  static byte[] readWithinCap(InputStream in) throws IOException {
    byte[] body = in.readNBytes(ResponseLimits.MAX_TOKEN_RESPONSE_BYTES + 1);
    return body.length > ResponseLimits.MAX_TOKEN_RESPONSE_BYTES ? null : body;
  }

  /**
   * Nimbus {@code send()} 가 본문을 만드는 그대로 — UTF-8 로 줄 단위로 읽어 줄마다 {@code line.separator} 를 붙인다(마지막 줄
   * 뒤에도). 빈 본문은 null(본문 없음). 그래서 상한 안의 본문은 파서에 예전과 같은 문자열로 간다({@code CappedResponseSenderTest} 가
   * Nimbus 의 {@code send()} 와 대조한다).
   */
  static String asNimbusReadsIt(byte[] body) throws IOException {
    BufferedReader reader = new BufferedReader(new InputStreamReader(new ByteArrayInputStream(body), StandardCharsets.UTF_8));
    String separator = System.getProperty("line.separator");
    StringBuilder text = new StringBuilder();
    for (String line = reader.readLine(); line != null; line = reader.readLine()) {
      text.append(line).append(separator);
    }
    return text.length() == 0 ? null : text.toString();
  }

  /**
   * 엄격한 UTF-8 인가 — 잘못된 바이트(끝에서 잘린 열 · 겹침 꼴 · 서로게이트 포함)를 대체하지 않고 보고하는 디코더로 잰다. 입력의 끝을
   * 알리고 디코딩하므로 잘린 마지막 열도 여기서 보고된다(UTF-8 디코더는 비울 상태가 없다). 디코딩한 글자는 버린다(고정 4 KiB 버퍼 —
   * 본문만 한 글자 배열을 따로 잡지 않는다). BOM 은 UTF-8 의 유효한 바이트다(지금처럼 파서가 판정한다). ASCII 뿐인 본문(토큰 응답은
   * 대개 그렇다)은 디코더도 버퍼도 잡지 않고 참이다. admin 가드 {@code TokenResponseGuard.isUtf8} 이 쌍둥이다(두 모듈은 서로를 모른다).
   */
  static boolean isUtf8(byte[] body) {
    if (isAscii(body)) return true;
    CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT);
    ByteBuffer in = ByteBuffer.wrap(body);
    CharBuffer out = CharBuffer.allocate(4096);
    CoderResult result;
    do {
      out.clear(); // 넘침 — 디코딩한 글자는 쓰지 않는다
      result = decoder.decode(in, out, true);
    } while (result.isOverflow());
    return !result.isError();
  }

  private static boolean isAscii(byte[] body) {
    for (byte b : body) {
      if (b < 0) return false;
    }
    return true;
  }

  /**
   * JSON 텍스트가 짝 없는 UTF-16 서로게이트의 {@code \\u} 이스케이프를 품는가 — 문자열 값이든 멤버 이름이든(RFC 8259 §8.2 의 문법은
   * 싣지만 I-JSON §2.1 은 금한다). 그 값은 어떤 UTF-8 로도 보낼 수 없다: 받아 둔 refresh token 을 다시 보내면 {@code ?}({@code %3F})로
   * 바뀌어 나갔다(등록부 token-response-class-residue 판정 Q2, 2026-11-11 실측). 엄격한 UTF-8 인 바이트를 그대로 훑는다 — 이스케이프는
   * ASCII 이고 여러 바이트 글자의 바이트는 {@code "} 나 {@code \} 와 겹치지 않는다. 이스케이프된 역슬래시 뒤의 {@code u} 는 이스케이프가
   * 아니다. 형식이 틀린 이스케이프는 여기서 판정하지 않는다(파서가 거부한다). admin 가드 {@code TokenResponseGuard} 가 쌍둥이다.
   */
  static boolean holdsUnpairedSurrogate(byte[] json) {
    boolean inString = false;
    for (int i = 0; i < json.length; i++) {
      byte b = json[i];
      if (!inString) {
        inString = b == '"';
      } else if (b == '"') {
        inString = false;
      } else if (b == '\\' && i + 1 < json.length) {
        if (json[i + 1] != 'u') {
          i++; // 두 글자 이스케이프 — 이스케이프된 글자를 건너뛴다
          continue;
        }
        int unit = hex4(json, i + 2);
        if (unit < 0) {
          i++; // 형식이 틀린 이스케이프 — 파서의 몫이다. 거기서 멈추면 뒤의 짝 없는 서로게이트를 못 본다(Grok 레그)
          continue;
        }
        i += 5;
        if (unit >= 0xDC00 && unit <= 0xDFFF) return true; // 앞에 높은 서로게이트가 없는 낮은 서로게이트
        if (unit >= 0xD800 && unit <= 0xDBFF) {
          int low = i + 2 < json.length && json[i + 1] == '\\' && json[i + 2] == 'u' ? hex4(json, i + 3) : -1;
          if (low < 0xDC00 || low > 0xDFFF) return true;
          i += 6;
        }
      }
    }
    return false;
  }

  /** {@code at} 의 16진 넷(대소문자 무관)의 값, 아니면 -1. */
  private static int hex4(byte[] json, int at) {
    if (at + 4 > json.length) return -1;
    int value = 0;
    for (int k = at; k < at + 4; k++) {
      int digit = Character.digit(json[k], 16);
      if (digit < 0) return -1;
      value = value << 4 | digit;
    }
    return value;
  }

  /** 상한을 넘는 응답 — 메시지는 무엇이 상한을 넘었는지만 말한다(응답을 인용하지 않는다). */
  static final class TooLarge extends IOException {
    private static final long serialVersionUID = 1L;

    TooLarge(String what) {
      super(what + " response exceeds " + ResponseLimits.MAX_TOKEN_RESPONSE_BYTES + " bytes");
    }
  }

  /**
   * {@link #sendStrict} 의 응답 — 본문을 쓸 수 있는가({@link #unusable})를 싣는다. 쓸 수 없는 본문의 {@code error} 는 세지 않는다
   * ({@link TokenResponses#tokenError} — 200 이면 오류 응답이 아니고 그 밖의 상태면 코드가 없다).
   */
  static final class Judged extends HTTPResponse {
    private final boolean usable;
    private final boolean notJson;

    /** {@code unusable} 은 {@link #unusable} 의 판정(쓸 수 있으면 null). */
    Judged(int status, String unusable) {
      super(status);
      this.usable = unusable == null;
      this.notJson = NOT_JSON_TEXT.equals(unusable);
    }

    boolean usable() {
      return usable;
    }

    /** 본문이 JSON 텍스트가 아니다({@link #NOT_JSON_TEXT}) — 해석하지 않는다. */
    boolean notJson() {
      return notJson;
    }
  }

  /**
   * 끝까지 왔으나 미디어 타입이 {@code application/json} 인 200 의 본문을 쓸 수 없는 응답({@link #sendStrict} · {@link #unusable} — 이름이
   * 남은 까닭은 UTF-8 이 첫 판정이었기 때문이다) — 전송 실패가 아니다(그 레인의 인증 오류다). 메시지는 무엇이 왜 쓸 수 없는지만 말한다(응답을
   * 인용하지 않는다).
   */
  static final class NotUtf8 extends IOException {
    private static final long serialVersionUID = 1L;

    NotUtf8(String what) {
      this(what, "is not valid UTF-8");
    }

    NotUtf8(String what, String why) {
      super(what + " response " + why);
    }
  }
}
