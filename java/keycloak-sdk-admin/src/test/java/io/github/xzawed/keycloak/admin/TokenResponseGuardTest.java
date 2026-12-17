package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientRequestContext;
import jakarta.ws.rs.client.ClientResponseContext;
import jakarta.ws.rs.client.ClientResponseFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ReaderInterceptor;
import jakarta.ws.rs.ext.ReaderInterceptorContext;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * {@link TokenResponseGuard} 단위 — 무엇을 쓸 수 있는 {@code access_token} 으로 보는가(JSON 모양)와 어느 응답을 보는가(범위).
 * 끝에서 끝까지의 계약(admin 요청 0 건 · 예외 타입 · 갱신)은 {@link AdminTokenResponseTest} 가 진다.
 *
 * <p>모양 표의 적대 항목 일부는 독립 레그(Grok)가 낸 것이다 — 중복 키(결합은 마지막 값), 중첩, 대소문자, UTF-16.
 */
class TokenResponseGuardTest {

  private static boolean usable(String json) {
    return usable(json.getBytes(StandardCharsets.UTF_8));
  }

  private static boolean usable(byte[] body) {
    return TokenResponseGuard.carriesUsableAccessToken(body);
  }

  @Test void usableShapes() {
    List<String> wrong = new ArrayList<>();
    for (String json : List.of(
        "{\"access_token\":\"AT\",\"token_type\":\"Bearer\",\"expires_in\":300}",
        "{\"access_token\":\"12345\"}",                         // 따옴표 친 숫자는 진짜 문자열이다
        "{\"x\":{\"access_token\":1},\"y\":[1,{\"a\":[2]}],\"access_token\":\"AT\"}", // 중첩은 결합되지 않는다
        "{\"access_token\":\"A\",\"access_token\":\"B\"}",       // 중복이어도 전부 문자열이면 된다
        "{\"access\\u005ftoken\":\"AT\"}",                      // 이스케이프된 키도 같은 이름이다
        "{\"access_token\":\"AT\"} trailing")) {                // 뒤따르는 내용은 결합(Jackson)이 판정한다
      if (!usable(json)) wrong.add("거부했다: " + json);
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  @Test void unusableShapes() {
    List<String> wrong = new ArrayList<>();
    for (String json : List.of(
        "{\"access_token\":12345}", "{\"access_token\":1.5}", "{\"access_token\":-0}",
        "{\"access_token\":true}", "{\"access_token\":false}", "{\"access_token\":null}",
        "{\"access_token\":\"\"}", "{\"access_token\":{\"v\":\"x\"}}", "{\"access_token\":[]}",
        "{\"access_token\":[\"x\"]}",
        "{\"access_token\":\" \"}",                             // b64token 이 아니다(아홉 언어 공통 규칙 — BearerTokenGrammarTest)
        "{\"token_type\":\"Bearer\",\"expires_in\":300}", "{}",                       // 누락
        "{\"x\":{\"access_token\":\"AT\"}}",                                           // 중첩만 있다 — 누락이다
        "{\"access_token\":\"AT\",\"access_token\":12345}",                           // 결합은 마지막 값(숫자)을 쓴다
        "{\"access_token\":12345,\"access_token\":\"AT\"}",                           // 어느 것이 결합될지는 파서 설정 몫
        "{\"access\\u005ftoken\":true}",
        "{\"ACCESS_TOKEN\":\"AT\"}", "{\"Access_Token\":\"AT\",\"access_token\":1}",   // 결합은 대소문자를 가린다
        "[{\"access_token\":\"AT\"}]", "\"AT\"", "12345", "null", "", "   ",          // 최상위가 객체가 아니다
        "{\"access_token\":\"AT\"", "{\"access_token\":\"AT\",", "{\"access_token\":",  // 잘린 JSON
        "Zcanary-0123456789abcdef", "{'access_token':'AT'}")) {                       // JSON 이 아니다
      if (usable(json)) wrong.add("받아들였다: " + json);
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /** Jackson 결합과 같은 자동 인코딩 감지 — 다시 디코딩하지 않는다(UTF-16 본문을 UTF-8 로 읽으면 거짓 거부다). */
  @Test void detectsEncodingLikeTheBinding() {
    assertTrue(usable("{\"access_token\":\"AT\"}".getBytes(StandardCharsets.UTF_16LE)));
    assertFalse(usable("{\"access_token\":12345}".getBytes(StandardCharsets.UTF_16BE)));
  }

  private static byte[] bytes(String head, byte[] bad, String tail) {
    byte[] h = head.getBytes(StandardCharsets.UTF_8);
    byte[] t = tail.getBytes(StandardCharsets.UTF_8);
    byte[] out = Arrays.copyOf(h, h.length + bad.length + t.length);
    System.arraycopy(bad, 0, out, h.length, bad.length);
    System.arraycopy(t, 0, out, h.length + bad.length, t.length);
    return out;
  }

  /**
   * {@link TokenResponseGuard#isUtf8} — 잘못된 꼴(이음 바이트 아님 · UTF-8 에 없는 바이트 · 겹침 꼴 둘 · 서로게이트 · U+10FFFF 너머)은
   * 앞에 한 글자가 있든 디코더의 4 KiB 버퍼를 넘긴 5,000 글자가 있든 거짓이고(첫 버퍼만 재는 검사는 뒤의 것을 놓친다), 끝에서 잘린 열도
   * 거짓이다. 유효한 꼴(비 ASCII · 4 바이트 · BOM · 여러 버퍼 · 빈 본문)은 참이다. auth 레인의 쌍둥이와 같은 표다.
   */
  @Test void isUtf8_reportsAMalformedByteAnywhereInTheBody() {
    List<String> wrong = new ArrayList<>();
    byte[][] malformed = {
        {(byte) 0xC3, (byte) 0x28}, {(byte) 0xFF, (byte) 0xFE}, {(byte) 0xC0, (byte) 0xAF}, {(byte) 0xC1, (byte) 0x81},
        {(byte) 0xED, (byte) 0xA0, (byte) 0x80}, {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}};
    for (byte[] bad : malformed) {
      for (String head : new String[] {"a", "é".repeat(5_000)}) {
        if (TokenResponseGuard.isUtf8(bytes("{\"access_token\":\"" + head, bad, "\"}"))) {
          wrong.add("받아들였다: " + head.length() + " 글자 뒤 " + Arrays.toString(bad));
        }
      }
    }
    if (TokenResponseGuard.isUtf8(bytes("{\"a\":\"b\"}", new byte[] {(byte) 0xE2, (byte) 0x82}, ""))) {
      wrong.add("받아들였다: 끝에서 잘린 열");
    }
    for (byte[] ok : List.of("{\"username\":\"sévc 😀\"}".getBytes(StandardCharsets.UTF_8),
        bytes("", new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, "{}"),
        ("\"" + "é".repeat(5_000) + "\"").getBytes(StandardCharsets.UTF_8), new byte[0])) {
      if (!TokenResponseGuard.isUtf8(ok)) wrong.add("거부했다: " + ok.length + " bytes");
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  // ───────────── 범위 — 어느 응답을 보는가 ─────────────

  private static ClientRequestContext request(String method, String uri) {
    ClientRequestContext req = mock(ClientRequestContext.class);
    when(req.getMethod()).thenReturn(method);
    when(req.getUri()).thenReturn(URI.create(uri));
    return req;
  }

  private static ClientResponseContext response(Response.Status status, InputStream body) {
    ClientResponseContext res = mock(ClientResponseContext.class);
    when(res.getStatusInfo()).thenReturn(status);
    when(res.getStatus()).thenReturn(status.getStatusCode()); // 가드는 200 만 판정한다 — 목의 기본값 0 은 200 이 아니다
    when(res.getEntityStream()).thenReturn(body);
    return res;
  }

  private static InputStream bytes(String s) {
    return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
  }

  private static final String TOKEN = "http://kc/auth/realms/r/protocol/openid-connect/token";
  private static final String NUMBER = "{\"access_token\":12345}";

  @Test void leavesEveryOtherResponseUntouched() throws IOException {
    TokenResponseGuard guard = new TokenResponseGuard();
    List<Object[]> others = List.of(
        new Object[] {"GET", TOKEN, Response.Status.OK},                                       // 토큰 요청은 POST 다
        new Object[] {"POST", "http://kc/admin/realms/r/users", Response.Status.CREATED},      // admin 자원
        new Object[] {"GET", "http://kc/admin/realms/r/users/x", Response.Status.OK},
        // ⚠️ 원시 경로로 본다 — 렐름 이름의 %2F 가 경로 조각을 지어내지 못한다
        new Object[] {"POST", "http://kc/admin/realms/a%2Fprotocol%2Fopenid-connect%2Ftoken", Response.Status.OK},
        new Object[] {"POST", "http://kc/admin/realms/r/users", Response.Status.BAD_REQUEST},  // admin 자원의 오류는 상한 밖
        new Object[] {"POST", TOKEN + "/introspect", Response.Status.OK});
    for (Object[] o : others) {
      ClientRequestContext req = request((String) o[0], (String) o[1]);
      ClientResponseContext res = response((Response.Status) o[2], bytes(NUMBER));
      when(res.getMediaType()).thenReturn(MediaType.APPLICATION_JSON_TYPE);
      guard.filter(req, res);
      verify(res, never()).getEntityStream();
      verify(res, never()).setEntityStream(any());
      verify(req, never()).setProperty(any(), any()); // 표시가 없으면 ReaderInterceptor 도 그 엔티티를 보지 않는다
    }
  }

  /**
   * 토큰 엔드포인트의 오류 상태는 판정하지 않고 TokenManager 에 넘긴다(갱신 400 → client_credentials 재부여의 복구 경로) — 그래도
   * 본문은 상한까지만 읽는다. 상한 안이면 같은 바이트를 그대로 넘기고(쓸 수 없는 토큰 모양이어도 — 오류 본문이다) 판정 표시를 달지
   * 않는다. 상한을 넘으면 상한+1 바이트까지만 읽고 스트림을 닫은 뒤 응답을 인용하지 않는 거부를 던진다. 엔티티 스트림이 없으면 아무것도
   * 하지 않는다. 수정 전에는 RESTEasy 가 오류 본문을 통째로 버퍼에 담았다(32 MiB → 약 107 MB 할당 — {@code TokenResponseCapTest}).
   * 2xx 가 아닌 상태는 모두 같다 — 3xx·5xx 도(4xx 만 재면 상태 묶음에 따라 다르게 읽는 가드가 통과한다).
   */
  @Test void tokenErrorStatus_isHandedOnWithinTheCap_andRejectedAboveIt() throws IOException {
    TokenResponseGuard guard = new TokenResponseGuard();
    for (Response.Status status : List.of(Response.Status.BAD_REQUEST, Response.Status.UNAUTHORIZED, Response.Status.FOUND,
        Response.Status.INTERNAL_SERVER_ERROR, Response.Status.SERVICE_UNAVAILABLE)) {
      byte[] atCap = padded(CAP);
      byte[] number = NUMBER.getBytes(StandardCharsets.UTF_8);
      for (byte[] body : List.of(number, atCap)) {
        ClientRequestContext req = request("POST", TOKEN);
        ClientResponseContext res = response(status, new ByteArrayInputStream(body));
        guard.filter(req, res);
        ArgumentCaptor<InputStream> handed = ArgumentCaptor.forClass(InputStream.class);
        verify(res).setEntityStream(handed.capture());
        assertArrayEquals(body, handed.getValue().readAllBytes(), status + ": 같은 바이트를 넘겨야 한다");
        verify(req, never()).setProperty(any(), any());
      }
      EndlessBody endless = new EndlessBody(CAP + 1L);
      ClientResponseContext over = response(status, endless);
      IOException e = assertThrows(IOException.class, () -> guard.filter(request("POST", TOKEN), over));
      assertEquals("token endpoint response exceeds 1048576 bytes", e.getMessage());
      assertNull(e.getCause());
      assertFalse(endless.overread);
      assertEquals(CAP + 1L, endless.served, "넘침을 알아챌 한 바이트까지 읽어야 한다");
      verify(over, never()).setEntityStream(any());

      FaultyCloseBody faulty = new FaultyCloseBody();
      ClientResponseContext closeFault = response(status, faulty);
      e = assertThrows(IOException.class, () -> guard.filter(request("POST", TOKEN), closeFault));
      assertEquals("token endpoint response exceeds 1048576 bytes", e.getMessage());
      assertEquals(0, e.getSuppressed().length);
      assertEquals(1, faulty.closes, "거부 전에 스트림을 한 번 닫아야 한다");

      ClientResponseContext empty = response(status, null);
      guard.filter(request("POST", TOKEN), empty);
      verify(empty, never()).setEntityStream(any());
    }
  }

  /**
   * 범위 안이고 미디어 타입이 있으면 응답 필터는 엔티티를 읽지 않고 표시만 단다 — 결합은 ReaderInterceptor 사슬(gzip 해제
   * 등)을 거친 바이트를 읽으므로 판정은 가장 안쪽 ReaderInterceptor({@link TokenResponseGuard#aroundReadFrom}) 몫이다.
   */
  @Test void tokenResponseWithMediaType_isMarkedForTheReader_notReadByTheFilter() throws IOException {
    ClientRequestContext req = request("POST", TOKEN);
    ClientResponseContext res = response(Response.Status.OK, bytes(NUMBER));
    when(res.getMediaType()).thenReturn(MediaType.APPLICATION_JSON_TYPE);
    when(res.getStatus()).thenReturn(200);
    new TokenResponseGuard().filter(req, res);
    verify(req).setProperty(TokenResponseGuard.JUDGE_ENTITY, Boolean.TRUE);
    verify(req).setProperty(TokenResponseGuard.STATUS, 200); // ReaderInterceptor 는 상태를 모른다 — 거부가 그것을 싣는다
    verify(res, never()).getEntityStream();
    verify(res, never()).setEntityStream(any());
  }

  // ⚠️ 아래 두 테스트의 응답 목은 미디어 타입이 없다(목의 기본값 null) — 결합이 아예 읽지 않는 2xx 라 응답 필터가 원시
  // 바이트로 판정하는 자리다(RESTEasy extractResult 는 미디어 타입이 없으면 엔티티를 읽지 않는다 — 200 이면
  // ResponseProcessingException, 그 밖의 2xx 면 null). 오류를 싣지 않은 200 은 Content-Type 이 없으니 토큰이 아니다(NotJson —
  // 묶음 q 계약 C-G, auth 레인의 규칙. 전: Unusable(UNBOUND) · 쓸 수 없는 본문은 Unusable(REJECTED) — 등록부
  // token-response-class-residue). 바이트 그대로 넘기는 것은 결합이 읽는 자리({@link #reader_handsAUsableMarkedEntityOnByteForByte})가
  // 잰다.
  @Test void usableTokenResponseWithoutAMediaType_isNotJson() throws IOException {
    String body = "{\"access_token\":\"AT\",\"expires_in\":300,\"refresh_token\":\"RT\",\"x\":[1]}";
    ClientResponseContext res = response(Response.Status.OK, bytes(body));
    when(res.getStatus()).thenReturn(200);
    TokenResponseGuard.NotJson e = assertThrows(TokenResponseGuard.NotJson.class,
        () -> new TokenResponseGuard().filter(request("POST", TOKEN), res));
    assertEquals(TokenResponseGuard.NOT_JSON, e.getMessage());
    assertNull(e.getCause());
    verify(res, never()).setEntityStream(any());
  }

  /**
   * 200 이 아닌 2xx 는 판정하지 않고 그 상태의 오류 응답으로 거부한다 — 토큰 응답의 성공은 200 뿐이다(RFC 6749 §5.1, 아홉 언어의 규칙).
   * 쓸 수 있는 토큰 · 빈 본문 · 엔티티 없음 모두 같고(본문이 없는 204 · 205 는 결합이 읽지 않는 자리이기도 하다 — 전에는 표시만 달면
   * TokenManager 가 null 로 NPE 를 냈다), 미디어 타입과 무관하다. 오류 상태처럼 그 본문의 OAuth 코드는 보낸 비밀에 대어 싣는다. 결합에
   * 표시를 달지 않고(판정할 엔티티가 없다) 거부 전에 스트림을 닫는다.
   */
  @Test void non200SuccessTokenResponse_failsAsItsStatus() throws IOException {
    for (Response.Status status : List.of(Response.Status.CREATED, Response.Status.ACCEPTED, Response.Status.NO_CONTENT,
        Response.Status.RESET_CONTENT, Response.Status.PARTIAL_CONTENT)) {
      for (MediaType type : new MediaType[] {MediaType.APPLICATION_JSON_TYPE, null}) {
        for (String body : new String[] {null, "", USABLE, "{\"error\":\"invalid_grant\",\"access_token\":\"AT\"}"}) {
          ClientRequestContext req = request("POST", TOKEN);
          InputStream in = body == null ? null : spy(bytes(body));
          ClientResponseContext res = response(status, in);
          when(res.getMediaType()).thenReturn(type);
          TokenResponseGuard.OAuthErrorResponse e = assertThrows(TokenResponseGuard.OAuthErrorResponse.class,
              () -> new TokenResponseGuard().filter(req, res));
          String label = status + " " + type + " " + body;
          assertEquals(status.getStatusCode(), e.status(), label);
          assertEquals(body != null && body.contains("invalid_grant") ? "invalid_grant" : null, e.code(), label);
          assertEquals("token endpoint answered a status other than 200", e.getMessage(), label);
          assertNull(e.getCause(), label);
          verify(req, never()).setProperty(any(), any());
          verify(res, never()).setEntityStream(any());
          if (in != null) verify(in).close();
        }
      }
    }
  }

  @Test void unusableTokenResponse_isRejectedWithoutQuotingIt() {
    for (InputStream body : new InputStream[] {bytes(NUMBER), bytes("{\"access_token\":\"\"}"), null}) {
      ClientResponseContext res = response(Response.Status.OK, body);
      // 끝까지 온 응답을 쓸 수 없다 — 그 타입이 계급을 정한다(AdminExceptions 가 인증 오류로 바꾼다). 미디어 타입이 없으니 토큰
      // 판정 전에 NotJson 이다(auth 레인의 순서 — error · Content-Type · 토큰. 전: Unusable(REJECTED) — 쓸 수 있는 access_token 이
      // 없다는 거부는 결합이 읽는 자리가 잰다: reader_rejectsAnUnusableMarkedEntityWithoutQuotingIt)
      TokenResponseGuard.NotJson e = assertThrows(TokenResponseGuard.NotJson.class,
          () -> new TokenResponseGuard().filter(request("POST", TOKEN), res));
      assertEquals(TokenResponseGuard.NOT_JSON, e.getMessage());
      assertNull(e.getCause());
      verify(res, never()).setEntityStream(any());
    }
  }

  /**
   * 미디어 타입이 있는 200 은 그 Content-Type 의 판정({@link TokenResponseGuard#isJsonMediaType} — 원시 헤더로)을 표시와 함께 단다 —
   * ReaderInterceptor 는 원시 헤더를 모른다. 매개변수 안의 {@code application/json} 은 미디어 타입이 아니다.
   */
  @Test void adminGrantContentType_theFilterMarksTheVerdictForTheReader() throws IOException {
    for (Object[] row : new Object[][] {{"application/json", true}, {"application/json; charset=utf-8", true},
        {"APPLICATION/JSON", true}, {"text/plain", false}, {"text/plain;charset=application/json", false},
        {"application/jsonx", false}}) {
      ClientRequestContext req = request("POST", TOKEN);
      ClientResponseContext res = response(Response.Status.OK, bytes(USABLE));
      when(res.getMediaType()).thenReturn(MediaType.valueOf((String) row[0]));
      when(res.getHeaderString(jakarta.ws.rs.core.HttpHeaders.CONTENT_TYPE)).thenReturn((String) row[0]);
      when(res.getStatus()).thenReturn(200);
      new TokenResponseGuard().filter(req, res);
      verify(req).setProperty(TokenResponseGuard.JSON_TYPED, row[1]);
      verify(res, never()).getEntityStream();
    }
  }

  /**
   * 결합이 읽는 자리 — Content-Type 의 판정이 참이 아니면(없으면 아니다) 쓸 수 있는 토큰이어도 {@link TokenResponseGuard.NotJson} 이고
   * 결합은 읽지 않는다. 그 판정은 {@code error} 판정 뒤다 — {@code error} 를 실은 본문은 Content-Type 과 무관하게 그 코드로
   * 실패한다(묶음 q 계약 C-G — 미디어 타입 거부를 {@code error} 판정 앞으로 옮기지 않는다).
   */
  @Test void adminGrantContentType_theReaderRefusesANonJsonEntity_afterTheErrorCheck() throws IOException {
    for (Object typed : new Object[] {null, Boolean.FALSE, "true"}) {
      ReaderInterceptorContext ctx = readContext(Boolean.TRUE, bytes(USABLE));
      when(ctx.getProperty(TokenResponseGuard.JSON_TYPED)).thenReturn(typed);
      TokenResponseGuard.NotJson e = assertThrows(TokenResponseGuard.NotJson.class,
          () -> new TokenResponseGuard().aroundReadFrom(ctx));
      assertEquals(TokenResponseGuard.NOT_JSON, e.getMessage());
      verify(ctx, never()).proceed();
      verify(ctx, never()).setInputStream(any());

      ReaderInterceptorContext error = readContext(Boolean.TRUE, bytes("{\"error\":\"invalid_client\",\"access_token\":\"AT\"}"));
      when(error.getProperty(TokenResponseGuard.JSON_TYPED)).thenReturn(typed);
      when(error.getProperty(TokenResponseGuard.STATUS)).thenReturn(200);
      TokenResponseGuard.OAuthErrorResponse failed = assertThrows(TokenResponseGuard.OAuthErrorResponse.class,
          () -> new TokenResponseGuard().aroundReadFrom(error));
      assertEquals("invalid_client", failed.code());
      verify(error, never()).proceed();
    }
  }

  // ───────────── ReaderInterceptor — 결합이 읽을 바이트를 판정한다 ─────────────

  /** 표시가 달린 엔티티의 문맥 — 필터는 표시와 함께 Content-Type 의 판정을 단다: 여기 응답은 {@code application/json} 이다. */
  private static ReaderInterceptorContext readContext(Object mark, InputStream body) throws IOException {
    ReaderInterceptorContext ctx = mock(ReaderInterceptorContext.class);
    when(ctx.getProperty(TokenResponseGuard.JUDGE_ENTITY)).thenReturn(mark);
    when(ctx.getProperty(TokenResponseGuard.JSON_TYPED)).thenReturn(Boolean.TRUE);
    when(ctx.getInputStream()).thenReturn(body);
    when(ctx.proceed()).thenReturn("bound");
    return ctx;
  }

  @Test void reader_leavesUnmarkedEntitiesUntouched() throws IOException {
    for (Object mark : new Object[] {null, Boolean.FALSE, "true"}) {
      ReaderInterceptorContext ctx = readContext(mark, bytes(NUMBER));
      assertEquals("bound", new TokenResponseGuard().aroundReadFrom(ctx));
      verify(ctx, never()).getInputStream();
      verify(ctx, never()).setInputStream(any());
    }
  }

  @Test void reader_handsAUsableMarkedEntityOnByteForByte() throws IOException {
    String body = "{\"access_token\":\"AT\",\"expires_in\":300,\"refresh_token\":\"RT\",\"x\":[1]}";
    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, bytes(body));
    assertEquals("bound", new TokenResponseGuard().aroundReadFrom(ctx));
    ArgumentCaptor<InputStream> handed = ArgumentCaptor.forClass(InputStream.class);
    verify(ctx).setInputStream(handed.capture());
    assertEquals(body, new String(handed.getValue().readAllBytes(), StandardCharsets.UTF_8));
  }

  @Test void reader_rejectsAnUnusableMarkedEntityWithoutQuotingIt() throws IOException {
    for (InputStream body : new InputStream[] {bytes(NUMBER), bytes("{\"access_token\":\"\"}"), null}) {
      ReaderInterceptorContext ctx = readContext(Boolean.TRUE, body);
      when(ctx.getProperty(TokenResponseGuard.STATUS)).thenReturn(200);
      TokenResponseGuard.Unusable e = assertThrows(TokenResponseGuard.Unusable.class,
          () -> new TokenResponseGuard().aroundReadFrom(ctx));
      assertEquals("token endpoint response carries no usable access_token", e.getMessage());
      assertEquals(200, e.status());
      assertNull(e.getCause());
      verify(ctx, never()).proceed();
      verify(ctx, never()).setInputStream(any());
    }
  }

  /**
   * 통과한 바이트를 결합이 쓰지 못하면(Jackson 의 형식 오류 · 결합기 없음) {@link TokenResponseGuard.Unusable} 이다 — 본문은 이미 다
   * 읽어 메모리에 있으므로 그 실패는 운송이 아니라 끝까지 온 응답의 것이다(등록부 token-response-class-divergent). 결합의 예외는
   * 원인으로만 단다(메시지는 상수 — 결합의 메시지는 응답을 인용한다). 대조: 결합이 성공하면 그 값이 그대로 나간다(위 시험).
   */
  @Test void reader_turnsABindingFailureIntoUnusable() throws IOException {
    String body = "{\"access_token\":\"AT\",\"expires_in\":\"soon\"}";
    List<Exception> failures = List.of(new IOException("Cannot deserialize value of type `long` from String \"soon\""),
        new jakarta.ws.rs.ProcessingException("RESTEASY003145: Unable to find a MessageBodyReader"));
    for (Exception failure : failures) {
      ReaderInterceptorContext ctx = readContext(Boolean.TRUE, bytes(body));
      when(ctx.getProperty(TokenResponseGuard.STATUS)).thenReturn(200);
      when(ctx.proceed()).thenThrow(failure);
      TokenResponseGuard.Unusable e = assertThrows(TokenResponseGuard.Unusable.class,
          () -> new TokenResponseGuard().aroundReadFrom(ctx));
      assertEquals("token endpoint response does not bind as a token response", e.getMessage());
      assertEquals(200, e.status());
      assertSame(failure, e.getCause());
    }
  }

  // ───────────── 크기 상한 — 판정이 읽고 쥐는 바이트 ─────────────

  /**
   * 가드의 상한 — auth 레인과 함께 쓰는 {@link io.github.xzawed.keycloak.core.ResponseLimits#MAX_TOKEN_RESPONSE_BYTES}. 아래 경계
   * 시험은 이 값으로 상한·상한+1 을 잰다 — 리터럴로 고정한다(SDK 상수를 빌리면 그 값이 바뀌어도 시험이 따라 움직인다). 값의
   * 아래쪽은 서버가 받아들이는 가장 큰 토큰이 정하고 {@link AdminTokenResponseTest} 의 65,459 바이트 Bearer 시험이 지킨다 — 위쪽은
   * 아래의 16 MiB 거부 시험이 지킨다.
   */
  private static final int CAP = 1_048_576;

  @Test void theGuardUsesTheSharedCap() {
    assertEquals(CAP, io.github.xzawed.keycloak.core.ResponseLimits.MAX_TOKEN_RESPONSE_BYTES);
  }
  private static final String USABLE = "{\"access_token\":\"AT\",\"expires_in\":300}";

  /** 쓸 수 있는 토큰 뒤를 JSON 공백으로 채워 정확히 {@code size} 바이트로 — 결합에게는 여전히 쓸 수 있는 본문이다. */
  private static byte[] padded(int size) {
    byte[] body = new byte[size];
    Arrays.fill(body, (byte) ' ');
    byte[] head = USABLE.getBytes(StandardCharsets.UTF_8);
    System.arraycopy(head, 0, body, 0, head.length);
    return body;
  }

  /**
   * 끝없는 본문 — 쓸 수 있는 토큰 뒤에 JSON 공백이 끝없이 온다. 가드가 {@code limit} 바이트 너머를 <b>요청하기만 해도</b>
   * 시험을 깬다(실제 소켓이라면 그만큼 읽혔을 것이다). OOM 에 기대지 않고 「본문 크기에 비례해 읽는가」를 잰다.
   */
  private static final class EndlessBody extends InputStream {
    private final byte[] head = USABLE.getBytes(StandardCharsets.UTF_8);
    private final long limit;
    long served;
    boolean overread;

    EndlessBody(long limit) {
      this.limit = limit;
    }

    @Override public int read() {
      byte[] one = new byte[1];
      read(one, 0, 1);
      return one[0] & 0xff;
    }

    @Override public int read(byte[] b, int off, int len) {
      if (len == 0) return 0;
      if (len > limit - served) {
        overread = true;
        throw new AssertionError("가드가 " + served + " 바이트 뒤에서 " + len + " 바이트를 더 요청했다 — 상한+1 = " + limit);
      }
      for (int i = 0; i < len; i++, served++) b[off + i] = served < head.length ? head[(int) served] : (byte) ' ';
      return len;
    }
  }

  /**
   * 상한을 넘는 본문은 쓸 수 있는 토큰이 들어 있어도 상한의 거부({@link TokenResponseGuard#TOO_LARGE} — 오류 상태의 상한과 같은
   * 메시지)로 거부하고, 그 판정을 위해 상한+1 바이트까지만 읽는다 — 두 진입점 모두(미디어 타입 없는 응답 필터 · 결합 직전
   * ReaderInterceptor). 다 읽지 않은 응답이라 {@link TokenResponseGuard.Unusable} 이 아니다 — 전송 실패 그대로다(등록부
   * token-response-class-divergent — 쓸 수 없는 토큰은 인증 오류로 갈라졌다).
   */
  @Test void bodyAboveTheCap_isRejectedWithoutReadingPastCapPlusOne() throws IOException {
    EndlessBody raw = new EndlessBody(CAP + 1L);
    ClientResponseContext res = response(Response.Status.OK, raw);
    IOException filtered = assertThrows(IOException.class,
        () -> new TokenResponseGuard().filter(request("POST", TOKEN), res));
    assertEquals("token endpoint response exceeds 1048576 bytes", filtered.getMessage());
    assertFalse(filtered instanceof TokenResponseGuard.Unusable, "다 읽지 않은 응답이다");
    assertNull(filtered.getCause());
    assertFalse(raw.overread);
    assertEquals(CAP + 1L, raw.served, "넘침을 알아챌 한 바이트까지 읽어야 한다");
    verify(res, never()).setEntityStream(any());

    EndlessBody decoded = new EndlessBody(CAP + 1L);
    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, decoded);
    IOException read = assertThrows(IOException.class, () -> new TokenResponseGuard().aroundReadFrom(ctx));
    assertEquals("token endpoint response exceeds 1048576 bytes", read.getMessage());
    assertFalse(read instanceof TokenResponseGuard.Unusable, "다 읽지 않은 응답이다");
    assertNull(read.getCause());
    assertFalse(decoded.overread);
    assertEquals(CAP + 1L, decoded.served, "넘침을 알아챌 한 바이트까지 읽어야 한다");
    verify(ctx, never()).proceed();
    verify(ctx, never()).setInputStream(any());
  }

  /**
   * 거부 전에 스트림을 닫는다 — 닫기의 실패는 버리고 거부는 그대로다(두 진입점). 실제 연결에서 닫기는 읽지 않은 나머지를
   * 비우고(HttpCore), 응답 필터가 거부한 뒤 RESTEasy 가 try/catch 없이 닫으면 그 비우기의 실패가 이 거부를 대신해 걸러지지
   * 않은 사슬로 나갔다 — 먼저 닫아 두면 뒤의 닫기는 아무것도 하지 않는다(실제 연결로는 {@code AdminTokenResponseTest} 가 잰다).
   */
  @Test void bodyAboveTheCap_isClosedBeforeTheRejection_aCloseFaultDoesNotReplaceIt() throws IOException {
    FaultyCloseBody raw = new FaultyCloseBody();
    ClientResponseContext res = response(Response.Status.OK, raw);
    IOException filtered = assertThrows(IOException.class,
        () -> new TokenResponseGuard().filter(request("POST", TOKEN), res));
    assertEquals("token endpoint response exceeds 1048576 bytes", filtered.getMessage());
    assertNull(filtered.getCause());
    assertEquals(0, filtered.getSuppressed().length);
    assertEquals(1, raw.closes, "거부 전에 스트림을 한 번 닫아야 한다");
    verify(res, never()).setEntityStream(any());

    FaultyCloseBody decoded = new FaultyCloseBody();
    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, decoded);
    IOException read = assertThrows(IOException.class, () -> new TokenResponseGuard().aroundReadFrom(ctx));
    assertEquals("token endpoint response exceeds 1048576 bytes", read.getMessage());
    assertNull(read.getCause());
    assertEquals(0, read.getSuppressed().length);
    assertEquals(1, decoded.closes, "거부 전에 스트림을 한 번 닫아야 한다");
    verify(ctx, never()).proceed();
  }

  /** 끝없는 본문({@link EndlessBody}) — 닫으면 연결 해제의 실패처럼 응답 바이트를 인용하는 IOException 을 던지고, 횟수를 센다. */
  private static final class FaultyCloseBody extends InputStream {
    private final EndlessBody body = new EndlessBody(CAP + 1L);
    int closes;

    @Override public int read() {
      return body.read();
    }

    @Override public int read(byte[] b, int off, int len) {
      return body.read(b, off, len);
    }

    @Override public void close() throws IOException {
      closes++;
      throw new IOException("Bad chunk header: \"refresh_token\":\"ZadminRT-0123456789abcdef\"");
    }
  }

  /**
   * 길이가 있는 읽기에 0 을 돌려주는 스트림(InputStream 계약 위반) — 수정 전 {@code readNBytes} 는 그 앞에서 조각을 새로 할당하며 끝없이
   * 돌았다(등록부 {@code jvm-admin-token-guard-residuals} (2)). 네 진입점(오류 상태 · 200 이 아닌 2xx · 미디어 타입 없는 200 · 결합 앞)
   * 모두 상수 메시지로 거부하고, 그 전에 교환을 끊고 스트림을 한 번 닫는다.
   */
  @Test void aStreamThatReadsZeroBytes_isRejectedNotSpunOn() throws IOException {
    for (Response.Status status : List.of(Response.Status.BAD_REQUEST, Response.Status.ACCEPTED, Response.Status.OK)) {
      ZeroReadBody body = new ZeroReadBody();
      org.apache.http.client.methods.HttpPost post = new org.apache.http.client.methods.HttpPost(TOKEN);
      ClientRequestContext req = request("POST", TOKEN);
      when(req.getProperty(AdminEngine.EXCHANGE)).thenReturn(new AdminEngine.Exchange(post, 1000));
      IOException e = assertThrows(IOException.class, () -> new TokenResponseGuard().filter(req, response(status, body)));
      assertEquals(TokenResponseGuard.NO_PROGRESS, e.getMessage(), status.toString());
      assertNull(e.getCause());
      assertTrue(body.reads <= 1, status + ": 읽기 " + body.reads + " 번");
      assertTrue(body.closes >= 1, status + ": 거부 전에 스트림을 닫아야 한다");
      assertTrue(post.isAborted(), status + ": 거부 전에 교환을 끊어야 한다");
    }
    ZeroReadBody body = new ZeroReadBody();
    org.apache.http.client.methods.HttpPost post = new org.apache.http.client.methods.HttpPost(TOKEN);
    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, body);
    when(ctx.getProperty(AdminEngine.EXCHANGE)).thenReturn(new AdminEngine.Exchange(post, 1000));
    IOException e = assertThrows(IOException.class, () -> new TokenResponseGuard().aroundReadFrom(ctx));
    assertEquals(TokenResponseGuard.NO_PROGRESS, e.getMessage());
    assertTrue(body.reads <= 1, "읽기 " + body.reads + " 번");
    assertTrue(body.closes >= 1, "거부 전에 스트림을 닫아야 한다");
    assertTrue(post.isAborted(), "거부 전에 교환을 끊어야 한다");
    verify(ctx, never()).proceed();
  }

  /** 길이가 있는 읽기마다 0 — 수정 전의 회전을 시험 실패로 바꾸려고 일정 횟수를 넘으면 던진다. */
  private static final class ZeroReadBody extends InputStream {
    int reads;
    int closes;

    @Override public int read() {
      throw new AssertionError("한 바이트 읽기는 쓰지 않는다");
    }

    @Override public int read(byte[] b, int off, int len) {
      if (len > 0 && ++reads > 10_000) throw new AssertionError("0 을 돌려주는 스트림 앞에서 " + reads + " 번 읽었다");
      return 0;
    }

    @Override public void close() {
      closes++;
    }
  }

  /** 경계 — 정확히 상한인 본문은 바이트 그대로 넘기고, 한 바이트 더 크면 거부한다(두 진입점). */
  @Test void bodyOfExactlyTheCap_isHandedOn_oneByteMoreIsRejected() throws IOException {
    byte[] atCap = padded(CAP);
    ClientResponseContext res = response(Response.Status.OK, new ByteArrayInputStream(atCap));
    // 미디어 타입 없는 자리는 상한을 통과한 뒤 Content-Type 으로 거부한다 — 상한의 거부(TOO_LARGE)가 아니다(전: UNBOUND)
    IOException unbound = assertThrows(IOException.class, () -> new TokenResponseGuard().filter(request("POST", TOKEN), res));
    assertEquals(TokenResponseGuard.NOT_JSON, unbound.getMessage());

    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, new ByteArrayInputStream(atCap));
    assertEquals("bound", new TokenResponseGuard().aroundReadFrom(ctx));
    ArgumentCaptor<InputStream> read = ArgumentCaptor.forClass(InputStream.class);
    verify(ctx).setInputStream(read.capture());
    assertArrayEquals(atCap, read.getValue().readAllBytes());

    ClientResponseContext over = response(Response.Status.OK, new ByteArrayInputStream(padded(CAP + 1)));
    IOException e = assertThrows(IOException.class, () -> new TokenResponseGuard().filter(request("POST", TOKEN), over));
    assertEquals("token endpoint response exceeds 1048576 bytes", e.getMessage());
    verify(over, never()).setEntityStream(any());
    ReaderInterceptorContext overRead = readContext(Boolean.TRUE, new ByteArrayInputStream(padded(CAP + 1)));
    e = assertThrows(IOException.class, () -> new TokenResponseGuard().aroundReadFrom(overRead));
    assertEquals("token endpoint response exceeds 1048576 bytes", e.getMessage());
    verify(overRead, never()).proceed();
  }

  /**
   * 쥐는 메모리도 본문 크기와 무관하다 — 16 MiB 본문을 거부하는 동안 이 스레드가 할당한 바이트가 상한의 세 배 안이다. 상한+1
   * 바이트를 읽는 {@code readNBytes(int)} 는 읽은 조각(합 상한+1)과 그것을 이은 배열(상한+1)을 할당한다 — 두 배이고, 남은 한
   * 배가 목·예외의 몫이다. 본문을 통째로 읽으면({@code readAllBytes}) 본문 전체와 그 사본이다(32 MiB 넘게). HotSpot 의 스레드
   * 할당 계수기로 잰다 — OOM 에 기대지 않는다.
   */
  @Test void rejectingAHugeBody_allocatesIndependentlyOfItsSize() throws IOException {
    com.sun.management.ThreadMXBean threads = allocationCounter();
    int huge = 16 << 20;
    TokenResponseGuard guard = new TokenResponseGuard();
    ClientRequestContext req = request("POST", TOKEN);
    judge(guard, req, response(Response.Status.OK, new SizedBody(huge))); // 데우기 — 클래스 로딩의 할당을 재지 않는다
    ClientResponseContext res = response(Response.Status.OK, new SizedBody(huge));
    long before = threads.getCurrentThreadAllocatedBytes();
    IOException rejected = judge(guard, req, res);
    long allocated = threads.getCurrentThreadAllocatedBytes() - before;
    long limit = 3L * (CAP + 1);
    System.out.println("[TokenResponseGuardTest 할당] " + huge + " 바이트 본문 거부 → " + allocated + " 바이트 (한도 " + limit + ")");
    assertTrue(allocated < limit, () -> huge + " 바이트 본문 하나를 판정하며 " + allocated + " 바이트를 할당했다");
    assertNotNull(rejected, "상한을 넘는 본문을 넘겼다");
  }

  /**
   * 작은 본문은 작게 할당한다 — 상한만 한 버퍼를 본문마다 미리 잡지 않는다(그러면 토큰 요청 하나하나가 상한 1 MiB 를 할당한다).
   * 쓸 수 있는 약 2 KiB 토큰 응답 하나를 판정하며 이 스레드가 할당한 바이트가 64 KiB 안이다 — {@code readNBytes(int)} 는 JDK 의
   * 기본 조각(17: 8 KiB · 21: 16 KiB)으로 읽은 만큼만 잡는다. 먼저 한 번 판정해 데운다(Jackson 의 재활용 버퍼·기호표와 목의 첫
   * 할당을 재지 않는다).
   */
  @Test void judgingASmallBody_allocatesInProportionToIt() throws IOException {
    com.sun.management.ThreadMXBean threads = allocationCounter();
    byte[] small = smallTokenResponse();
    TokenResponseGuard guard = new TokenResponseGuard();
    read(guard, readContext(Boolean.TRUE, new ByteArrayInputStream(small))); // 데우기
    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, new ByteArrayInputStream(small));
    long before = threads.getCurrentThreadAllocatedBytes();
    IOException rejected = read(guard, ctx);
    long allocated = threads.getCurrentThreadAllocatedBytes() - before;
    long limit = 64L * 1024;
    System.out.println("[TokenResponseGuardTest 할당] " + small.length + " 바이트 본문 통과 → " + allocated + " 바이트 (한도 " + limit + ")");
    assertNull(rejected, "쓸 수 있는 작은 본문을 거부했다");
    assertTrue(allocated < limit, () -> small.length + " 바이트 본문 하나를 판정하며 " + allocated + " 바이트를 할당했다");
  }

  /**
   * 중간 크기 본문도 읽은 만큼만 할당한다 — 쓸 수 있는 256 KiB 토큰 응답(토큰 + JSON 공백) 하나를 판정하며 이 스레드가 할당한 바이트가
   * 그 본문의 세 배 안이다. {@code readNBytes(int)} 의 조각과 그것을 이은 배열이 두 배이고, 스트리밍 파서는 공백을 건너뛰며 쥐지
   * 않는다. 상한만 한 버퍼를 미리 잡으면 1 MiB 가 더해져 다섯 배를 넘는다 — 작은 본문만 따로 읽고 그 너머는 상한만 한 버퍼에 읽는 꼴도
   * 그렇다(2 KiB 본문의 시험은 그 꼴을 보지 못한다). 먼저 한 번 판정해 데운다.
   */
  @Test void judgingAMidSizeBody_allocatesInProportionToIt() throws IOException {
    com.sun.management.ThreadMXBean threads = allocationCounter();
    int size = 256 * 1024;
    TokenResponseGuard guard = new TokenResponseGuard();
    read(guard, readContext(Boolean.TRUE, new SizedBody(size))); // 데우기
    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, new SizedBody(size));
    long before = threads.getCurrentThreadAllocatedBytes();
    IOException rejected = read(guard, ctx);
    long allocated = threads.getCurrentThreadAllocatedBytes() - before;
    long limit = 3L * size;
    System.out.println("[TokenResponseGuardTest 할당] " + size + " 바이트 본문 통과 → " + allocated + " 바이트 (한도 " + limit + ")");
    assertNull(rejected, "쓸 수 있는 중간 크기 본문을 거부했다");
    assertTrue(allocated < limit, () -> size + " 바이트 본문 하나를 판정하며 " + allocated + " 바이트를 할당했다");
  }

  /** HotSpot 의 스레드 할당 계수기 — 없는 JVM 에서는 할당 시험을 건너뛴다. */
  private static com.sun.management.ThreadMXBean allocationCounter() {
    java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
    assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "스레드 할당 계수기가 없는 JVM");
    com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) bean;
    assumeTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled());
    return threads;
  }

  /** 쓸 수 있는 약 2 KiB 토큰 응답 — Keycloak client_credentials 응답의 모양(토큰 자리는 가짜 문자다). */
  private static byte[] smallTokenResponse() {
    return ("{\"access_token\":\"" + "A".repeat(1_900) + "\",\"expires_in\":300,\"refresh_expires_in\":0,"
        + "\"token_type\":\"Bearer\",\"not-before-policy\":0,\"scope\":\"profile email\"}").getBytes(StandardCharsets.UTF_8);
  }

  /**
   * 결합이 읽는 자리의 판정 하나 — 거부면 그 예외를, 통과면 null 을 돌려준다(할당을 재는 구간에 단언을 두지 않는다). 쓸 수 있는 본문이
   * 판정되는 것은 이 자리다 — 미디어 타입이 없는 응답 필터 자리는 판정을 통과해도 결합이 읽지 않아 거부한다.
   */
  private static IOException read(TokenResponseGuard guard, ReaderInterceptorContext ctx) {
    try {
      guard.aroundReadFrom(ctx);
      return null;
    } catch (IOException e) {
      return e;
    }
  }

  // ───────────── 끝까지 온 2xx 를 쓸 수 없는 세 자리(등록부 token-response-class-residue, 2026-11-11) ─────────────

  /**
   * 0x00 을 품은 본문(BOM 없는 UTF-16 — 모든 바이트가 UTF-8 이다)을 Jackson 의 바이트 파서와 결합이 인코딩을 짐작해 받아들였다 —
   * UTF-8 JSON 텍스트에는 0x00 이 없다. 짝 없는 서로게이트 이스케이프는 어디에 있든 거부한다(그 값은 Bearer 로 보낼 수 없다).
   * {@code resteasy.allowGzip} 의 해제기가 끝까지 온 본문을 풀지 못하면(ZipException) 쓸 수 없는 응답이다. 셋 다 응답을 인용하지 않는다.
   */
  @Test void reader_rejectsANulASurrogateAndACorruptCoding() throws IOException {
    String usable = "{\"access_token\":\"AT\",\"expires_in\":300}";
    String lone = "\\" + "ud800";
    try (InputStream corrupt = new InputStream() {
          @Override public int read() throws IOException {
            throw new java.util.zip.ZipException("invalid code lengths set");
          }
        }) {
      Object[][] rows = {
          {new ByteArrayInputStream(usable.getBytes(StandardCharsets.UTF_16LE)), TokenResponseGuard.REJECTED},
          {bytes("{\"access_token\":\"AT\",\"x\":\"" + lone + "\"}"), TokenResponseGuard.UNPAIRED_SURROGATE},
          {bytes("{\"access_token\":\"AT\",\"" + lone + "\":1}"), TokenResponseGuard.UNPAIRED_SURROGATE},
          {corrupt, TokenResponseGuard.UNDECODABLE}};
      for (Object[] row : rows) {
        ReaderInterceptorContext ctx = readContext(Boolean.TRUE, (InputStream) row[0]);
        when(ctx.getProperty(TokenResponseGuard.STATUS)).thenReturn(200);
        TokenResponseGuard.Unusable e = assertThrows(TokenResponseGuard.Unusable.class,
            () -> new TokenResponseGuard().aroundReadFrom(ctx));
        assertEquals(row[1], e.getMessage());
        assertEquals(200, e.status());
        assertNull(e.getCause());
        verify(ctx, never()).proceed();
      }
    }
  }

  /**
   * 머리가 깨진 gzip — {@code resteasy.allowGzip} 의 GZIPDecodingInterceptor 는 스트림을 감쌀 때 머리를 읽어, 그 ZipException 은
   * 가장 안쪽 판정에 닿지 않는다. 그 바깥의 {@link TokenResponseGuard.CodingGuard} 가 같은 거부로 바꾸고 스트림을 닫는다. 잘린 머리의
   * EOFException 은 그대로다(끊긴 연결과 가를 수 없다 — 등록부 판정 Q1). 표시가 없는 엔티티(admin 자원)는 건드리지 않는다.
   */
  @Test void codingGuard_turnsAHeaderZipExceptionIntoTheSameRejection() throws IOException {
    FaultyCloseBody raw = new FaultyCloseBody();
    ReaderInterceptorContext ctx = readContext(Boolean.TRUE, raw);
    org.apache.http.client.methods.HttpPost post = new org.apache.http.client.methods.HttpPost(TOKEN);
    when(ctx.getProperty(AdminEngine.EXCHANGE)).thenReturn(new AdminEngine.Exchange(post, 1000));
    when(ctx.getProperty(TokenResponseGuard.STATUS)).thenReturn(200);
    when(ctx.proceed()).thenThrow(new java.util.zip.ZipException("Not in GZIP format"));
    TokenResponseGuard.Unusable e = assertThrows(TokenResponseGuard.Unusable.class,
        () -> new TokenResponseGuard.CodingGuard().aroundReadFrom(ctx));
    assertEquals(TokenResponseGuard.UNDECODABLE, e.getMessage());
    assertEquals(200, e.status());
    assertNull(e.getCause());
    assertEquals(1, raw.closes, "거부 전에 스트림을 닫아야 한다");
    assertTrue(post.isAborted(), "거부 전에 교환을 끊어야 한다 — 닫기만 하면 HttpCore 가 나머지를 EOF 까지 비운다");

    java.io.EOFException cut = new java.io.EOFException("Unexpected end of ZLIB input stream");
    ReaderInterceptorContext truncated = readContext(Boolean.TRUE, bytes("x"));
    when(truncated.proceed()).thenThrow(cut);
    assertSame(cut, assertThrows(java.io.EOFException.class,
        () -> new TokenResponseGuard.CodingGuard().aroundReadFrom(truncated)));

    for (Object mark : new Object[] {null, Boolean.FALSE, "true"}) {
      ReaderInterceptorContext other = readContext(mark, bytes("x"));
      java.util.zip.ZipException admin = new java.util.zip.ZipException("Not in GZIP format");
      when(other.proceed()).thenThrow(admin);
      assertSame(admin, assertThrows(java.util.zip.ZipException.class,
          () -> new TokenResponseGuard.CodingGuard().aroundReadFrom(other)));
    }
    ReaderInterceptorContext bound = readContext(Boolean.TRUE, bytes("x"));
    assertEquals("bound", new TokenResponseGuard.CodingGuard().aroundReadFrom(bound));
    assertTrue(TokenResponseGuard.CODING_PRIORITY < Priorities.ENTITY_CODER, "해제기보다 바깥이어야 한다");
  }

  /** 짝 없는 서로게이트 이스케이프의 판정 — 자리 · 짝 · 이스케이프된 역슬래시 · 대소문자 · 형식이 틀린 이스케이프. */
  @Test void holdsUnpairedSurrogate_judgesEscapesNotText() {
    String u = "\\" + "u";
    for (String json : new String[] {
        "{\"a\":\"" + u + "d800\"}", "{\"a\":\"" + u + "dc00\"}", "{\"" + u + "d800\":1}", "{\"a\":\"x" + u + "D800\"}",
        "{\"a\":\"" + u + "d800" + u + "0041\"}", "{\"a\":\"" + u + "dbff\"}", "{\"a\":[\"ok\",\"" + u + "dfff\"]}",
        // 형식이 틀린 이스케이프 뒤도 훑는다(Grok 레그, 2026-11-11)
        "{\"a\":\"" + u + "ZZZZ\",\"b\":\"" + u + "DC00\"}",
        // 이스케이프된 따옴표가 문자열을 닫지 않는다 — `\\` 만 건너뛰면 여기서 어긋난다(JVM 실행 레그, 2026-11-11)
        "{\"x\":\"a\\\"b\",\"y\":\"" + u + "dc00\"}",
        // Go · node 실행 레그가 살린 편집들(2026-11-11) — 범위 위의 비-low · 짝 뒤 다음 문자열 · 짝 앞의 `\` 와 `u` · 대문자
        "{\"a\":\"" + u + "d800" + u + "e000\"}", "{\"a\":\"" + u + "d83d" + u + "de00\",\"b\":\"" + u + "d800\"}",
        "{\"a\":\"" + u + "d800xudc00\"}", "{\"a\":\"" + u + "d800\\\"dc00\"}", "{\"a\":\"" + u + "d800\\\\dc00\"}",
        "{\"a\":\"" + u + "DBFF\"}", "{\"a\":\"" + u + "DFFF\"}"}) {
      assertTrue(TokenResponseGuard.holdsUnpairedSurrogate(json.getBytes(StandardCharsets.UTF_8)), json);
    }
    for (String json : new String[] {
        "{\"a\":\"" + u + "d83d" + u + "de00\"}", "{\"a\":\"\\\\" + "ud800\"}", "{\"a\":\"" + u + "0041\"}",
        "{\"a\":\"plain\"}", "{\"a\":\"" + u + "zz00\"}", "{\"a\":1} " + u + "d800", "{\"a\":\"\\\"" + u + "d83d" + u + "de00\"}",
        "{\"a\":\"" + u + "d800" + u + "dc00\"}"}) {
      assertFalse(TokenResponseGuard.holdsUnpairedSurrogate(json.getBytes(StandardCharsets.UTF_8)), json);
    }
  }

  /** 응답 필터 판정 하나 — 거부면 그 예외를, 통과면 null 을 돌려준다(할당을 재는 구간에 단언을 두지 않는다). */
  private static IOException judge(TokenResponseGuard guard, ClientRequestContext req, ClientResponseContext res) {
    try {
      guard.filter(req, res);
      return null;
    } catch (IOException e) {
      return e;
    }
  }

  /** 정해진 크기의 본문(쓸 수 있는 토큰 + 공백) — 배경 배열 없이 만들어 시험 자신의 할당을 재지 않는다. */
  private static final class SizedBody extends InputStream {
    private final byte[] head = USABLE.getBytes(StandardCharsets.UTF_8);
    private final long size;
    private long pos;

    SizedBody(long size) {
      this.size = size;
    }

    @Override public int read() {
      byte[] one = new byte[1];
      return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override public int read(byte[] b, int off, int len) {
      if (len == 0) return 0;
      if (pos >= size) return -1;
      int n = (int) Math.min(len, size - pos);
      for (int i = 0; i < n; i++, pos++) b[off + i] = pos < head.length ? head[(int) pos] : (byte) ' ';
      return n;
    }
  }

  /**
   * 배선 — admin 의 JAX-RS 클라이언트에 두 계약으로 등록돼 있어야 한다(TokenManager 의 토큰 요청이 그 클라이언트로 나간다).
   * ReaderInterceptor 는 오름차순으로 돌므로 가장 큰 우선순위 값이 결합 바로 앞이다 — gzip 해제({@code Priorities.ENTITY_CODER})
   * 보다 작아지면 원시 바이트를 판정하게 된다.
   */
  @Test void timeoutClient_registersTheGuard() {
    KeycloakConfig config = KeycloakConfig.builder().serverUrl("https://kc.example.com").realm("r").clientId("app")
        .clientSecret("s3cr3t".toCharArray()).build();
    try (Client client = AdminClient.buildTimeoutClient(config)) {
      assertTrue(client.getConfiguration().isRegistered(TokenResponseGuard.class));
      Map<Class<?>, Integer> contracts = client.getConfiguration().getContracts(TokenResponseGuard.class);
      assertEquals(Priorities.USER, contracts.get(ClientResponseFilter.class));
      assertEquals(Integer.MAX_VALUE, contracts.get(ReaderInterceptor.class));
    }
  }
}
