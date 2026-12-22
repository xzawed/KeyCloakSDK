package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.xzawed.keycloak.core.KeycloakConfig;
import io.github.xzawed.keycloak.core.exception.KeycloakAdminException;
import io.github.xzawed.keycloak.core.exception.KeycloakNotFoundException;
import io.github.xzawed.keycloak.core.exception.KeycloakTransportException;
import jakarta.ws.rs.ProcessingException;
import jakarta.ws.rs.client.ResponseProcessingException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.keycloak.representations.idm.GroupRepresentation;
import org.keycloak.representations.idm.UserRepresentation;

/**
 * An admin facade 2xx JSON body is read as UTF-8 JSON text whatever {@code charset} its Content-Type names, and never by
 * guessing an encoding from the bytes (registry {@code ruby-admin-rest-charset} — python's
 * {@code test_admin_rest_charset.py} is the reference, this is the java twin). RFC 8259 §8.1: JSON between systems is UTF-8;
 * §11: {@code application/json} has no charset parameter, adding one has no effect.
 *
 * <p>A body that is not UTF-8 JSON text — a leading EF BB BF, a 0x00 byte anywhere, bytes that are not well-formed UTF-8
 * anywhere (in a member the target type does not bind too) — gets exactly what the lane gives a 2xx {@code not json} body:
 * {@link KeycloakTransportException} {@value #NOT_JSON_MESSAGE}, no part of the body in any message of its cause chain.
 * {@code raw()} keeps its behaviour, and so does the body of an error status.
 *
 * <p>Measured on main 91e6f67a (this class, before the fix): 15 of 27 refused cells were used, the same five on each surface —
 * RESTEasy's Jackson provider sniffed UTF-16 from the 0x00 pattern (n2 · n4 · n7 · utf-16be) and skipped a leading BOM (n5) —
 * and gzip of UTF-16LE was used on all three; the facade read the UTF-16LE {@code []} that {@code raw()} reads. Already refused there, and pinned
 * here: bad UTF-8 in a bound or an unbound member and every ill-formed vector below — jackson-core 2.23.0 validates UTF-8 in
 * the strings it skips as well — and a 0x00 inside a string (an unescaped control character).
 *
 * <p>Batch v: the body is used only under media type {@code application/json} and only when it is not empty — else exactly
 * the error of the {@code not json} control on the same surface. Measured on main f43ec4f5 (this class, before the fix): 15
 * cells wrong, five on each surface — {@code application/problem+json} was used (RESTEasy's Jackson provider takes
 * {@code +json}), {@code application/json, text/plain} escaped as a raw {@link IllegalArgumentException} (RESTEasy cannot parse
 * it), a 0-byte and a whitespace-only body gave null ({@code search}) or a raw {@link NullPointerException} ({@code get}), and
 * {@code application/json ;charset=utf-8} was refused. Already the control's error there: {@code text/plain} (with a charset
 * too), no Content-Type and {@code application/jsonx} (no reader). {@code APPLICATION/JSON} was already used.
 */
class AdminRestCharsetTest {
  private static final String TOKEN_PATH = "/realms/r/protocol/openid-connect/token";
  private static final byte[] TOKEN = utf8("{\"access_token\":\"eyJhbGciOiJub25lIiwidHlwIjoiSldUIn0.eyJleHAiOjQxMDI0NDQ4MDB9."
      + "c2ln\",\"token_type\":\"Bearer\",\"expires_in\":300}");
  private static final String JSON = "application/json";
  private static final String NOT_JSON_MESSAGE = "admin transport failure";
  /** U+00E9 — the letter a charset-following decoder changes ({@code Ã©} in latin-1). Built from a number, no escape. */
  private static final String E_ACUTE = String.valueOf((char) 0xE9);
  /** The UTF-8 byte order mark. */
  private static final byte[] BOM = bytes(0xEF, 0xBB, 0xBF);
  /** 0xC3 opens a two-byte UTF-8 sequence that 0x28 cannot end. */
  private static final byte[] BAD = bytes(0xC3, 0x28);
  /** The value the media-type and empty-body cells carry (batch v) — a refusal must not quote it. */
  private static final String MARKER = "v-marker";
  /** The value the list-element cells carry (registry admin-list-element-shape-divergent) — a refusal must not quote it. */
  private static final String W_MARKER = "w-marker";
  /** What a refusal must not quote — fragments of every body below (keys, values, the {@code not json} text). */
  private static final List<String> BODY_FRAGMENTS =
      List.of("username", "alice", "u1", "g1", "not json", "'not'", E_ACUTE, "Ã", MARKER, W_MARKER);

  /** A facade read: the JSON text around the one string value it returns, the call, and how its result renders. */
  private record Surface(String name, String open, String close, Function<AdminClient, Object> call,
                         Function<Object, String> render, String id) {
    byte[] text(String value) {
      return utf8(open + value + close);
    }

    byte[] text(String value, Charset charset) {
      return (open + value + close).getBytes(charset);
    }

    /** The text with value {@code alice} and one more member {@code x} the representation does not bind, holding {@code raw}. */
    byte[] unbound(byte[] raw) {
      return concat(utf8(open + "alice\",\"x\":\""), raw, utf8(close));
    }

    String expected(String value) {
      return id + "=" + value;
    }
  }

  private static final List<Surface> SURFACES = List.of(
      new Surface("users.search (a list)", "[{\"id\":\"u1\",\"username\":\"", "\"}]",
          a -> a.users().search("alice", 0, 10), AdminRestCharsetTest::renderUsers, "u1"),
      new Surface("users.get (an object)", "{\"id\":\"u1\",\"username\":\"", "\"}",
          a -> a.users().get("u1"), r -> renderUser(((Optional<?>) r).orElseThrow()), "u1"),
      new Surface("groups.get (another resource's object)", "{\"id\":\"g1\",\"name\":\"", "\"}",
          a -> a.groups().get("g1"), r -> renderGroup(((Optional<?>) r).orElseThrow()), "g1"));

  /** A cell: the Content-Type and the body bytes for a surface. */
  private record Cell(String id, String type, Function<Surface, byte[]> body) {}

  /** The value is returned — {@code é} included. */
  private static final List<Cell> USED_CELLS = List.of(
      new Cell("n1 charset=utf-16 over UTF-8", JSON + "; charset=utf-16", s -> s.text(E_ACUTE)),
      new Cell("n3 charset=utf-32 over UTF-8", JSON + "; charset=utf-32", s -> s.text(E_ACUTE)),
      new Cell("n9 charset=iso-8859-1 over UTF-8", JSON + "; charset=iso-8859-1", s -> s.text(E_ACUTE)),
      new Cell("charset=utf-16le over UTF-8", JSON + "; charset=utf-16le", s -> s.text(E_ACUTE)),
      new Cell("control: no charset, UTF-8", JSON, s -> s.text(E_ACUTE)),
      new Cell("control: charset=utf-8", JSON + "; charset=utf-8", s -> s.text(E_ACUTE)));

  /** The lane's {@code not json} error. */
  private static final List<Cell> REFUSED_CELLS = List.of(
      new Cell("n2 charset=utf-16le over UTF-16LE", JSON + "; charset=utf-16le",
          s -> s.text(E_ACUTE, StandardCharsets.UTF_16LE)),
      new Cell("n4 no charset over UTF-16LE", JSON, s -> s.text(E_ACUTE, StandardCharsets.UTF_16LE)),
      new Cell("n7 no charset over UTF-16BE", JSON, s -> s.text(E_ACUTE, StandardCharsets.UTF_16BE)),
      new Cell("charset=utf-16be over UTF-16BE", JSON + "; charset=utf-16be", s -> s.text(E_ACUTE, StandardCharsets.UTF_16BE)),
      new Cell("n5 a leading UTF-8 BOM", JSON, s -> concat(BOM, s.text(E_ACUTE))),
      new Cell("n6 bytes that are not UTF-8 (C3 28 for é)", JSON, s -> concat(utf8(s.open()), BAD, utf8(s.close()))),
      new Cell("bad UTF-8 (C3 28) in a member the type does not bind", JSON, s -> s.unbound(BAD)),
      new Cell("one 0x00 inside a UTF-8 string value", JSON,
          s -> concat(utf8(s.open() + "a"), bytes(0x00), utf8("b" + s.close()))),
      new Cell("control: not json", JSON, s -> utf8("not json")));

  /** The {@code not json} control the media-type and empty-body cells are compared with — on the same surface, in the same test. */
  private static final Cell NOT_JSON_CONTROL = new Cell("not json control", JSON, s -> utf8("not json"));

  /**
   * A media type that is not {@code application/json} — the body perfect JSON — and the lane's {@code not json} error. A null type
   * sends no Content-Type at all.
   */
  private static final List<Cell> MEDIA_REFUSED_CELLS = List.of(
      new Cell("text/plain", "text/plain", s -> s.text(MARKER)),
      new Cell("text/plain; charset=utf-8", "text/plain; charset=utf-8", s -> s.text(MARKER)),
      new Cell("no Content-Type", null, s -> s.text(MARKER)),
      new Cell("application/problem+json", "application/problem+json", s -> s.text(MARKER)),
      new Cell("application/jsonx", "application/jsonx", s -> s.text(MARKER)),
      new Cell("application/json, text/plain (one line)", "application/json, text/plain", s -> s.text(MARKER)));

  /** {@code application/json} in another case or with OWS before the {@code ;} — the value is returned. */
  private static final List<Cell> MEDIA_USED_CELLS = List.of(
      new Cell("APPLICATION/JSON", "APPLICATION/JSON", s -> s.text(MARKER)),
      new Cell("application/json ;charset=utf-8", JSON + " ;charset=utf-8", s -> s.text(MARKER)));

  /** An {@code application/json} body that is not JSON text (RFC 8259 §2: {@code ws value ws}) — the lane's {@code not json} error. */
  private static final List<Cell> EMPTY_CELLS = List.of(
      new Cell("a 0-byte body (Content-Length: 0)", JSON, s -> new byte[0]),
      new Cell("a body of only SP HTAB CR LF SP", JSON, s -> utf8(" \t\r\n ")));

  /**
   * A 204 on a facade read — no body at all. RESTEasy returns null for it without a read ({@code BuiltResponse.readEntity}), so no
   * reader or interceptor sees it; the read itself refuses the null (batch v, JVM-only cells beyond the shared set).
   */
  private static final List<Cell> NO_CONTENT_CELLS = List.of(
      new Cell("204 No Content, no Content-Type", null, s -> new byte[0]),
      new Cell("204 No Content, application/json", JSON, s -> new byte[0]));

  /**
   * A JSON {@code null} — JSON text, but no representation: Jackson decodes it to null, which {@code search} returned and
   * {@code get} met with a raw {@link NullPointerException} on main. A facade read has no null value, so it is refused like the
   * 204 (JVM-only cell beyond the shared set — the side effect of refusing a null read).
   */
  private static final Cell JSON_NULL = new Cell("a JSON null body", JSON, s -> utf8("null"));

  /** An error status on a facade read, and the lane's error for it. */
  private record ErrorStatus(Surface surface, int status, Class<? extends KeycloakAdminException> type) {}

  private static final List<ErrorStatus> ERROR_STATUSES = List.of(
      new ErrorStatus(SURFACES.get(1), 404, KeycloakNotFoundException.class),
      new ErrorStatus(SURFACES.get(0), 400, KeycloakAdminException.class),
      new ErrorStatus(SURFACES.get(0), 500, KeycloakAdminException.class));

  /** An error body that is not UTF-8 JSON text, and the text the lane reads from it (UTF-8 decoding, as on main). */
  private record ErrorBody(String id, Reply reply, String read) {}

  private static final String ERROR_TEXT = "{\"error\":\"x\"}";
  /** U+FFFD — what a UTF-8 decoder puts for a C3 that 0x28 cannot end. Built from a number, no escape. */
  private static final String REPLACEMENT = String.valueOf((char) 0xFFFD);

  private static final List<ErrorBody> ERROR_BODIES = List.of(
      new ErrorBody("UTF-16LE " + ERROR_TEXT, new Reply(JSON, null, ERROR_TEXT.getBytes(StandardCharsets.UTF_16LE)),
          eachThenNul(ERROR_TEXT)),
      new ErrorBody("C3 28 in the error value", new Reply(JSON, null, concat(utf8("{\"error\":\""), BAD, utf8("\"}"))),
          "{\"error\":\"" + REPLACEMENT + "(\"}"));

  private HttpServer server;
  private ExecutorService handlers;
  private volatile Reply reply;
  /** The status every admin GET answers — 200 unless an error-status cell sets it. */
  private volatile int status = 200;

  /** What every admin GET answers — {@link #status}, this Content-Type, this Content-Encoding (null: none), these bytes. */
  private record Reply(String type, String encoding, byte[] body) {}

  @BeforeEach void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    handlers = Executors.newCachedThreadPool();
    server.setExecutor(handlers);
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach void stop() {
    server.stop(0);
    handlers.shutdownNow();
  }

  private void handle(HttpExchange ex) throws IOException {
    ex.getRequestBody().readAllBytes();
    String path = ex.getRequestURI().getPath();
    if ("POST".equals(ex.getRequestMethod()) && path.equals(TOKEN_PATH)) {
      send(ex, 200, JSON, null, TOKEN);
    } else if (path.startsWith("/admin/")) {
      Reply r = reply;
      send(ex, status, r.type(), r.encoding(), r.body());
    } else {
      send(ex, 404, JSON, null, utf8("{\"error\":\"not found\"}"));
    }
  }

  /** {@code type} null sends no Content-Type; an empty body is sent as Content-Length: 0 (the server's -1 — 0 would be chunked). */
  private static void send(HttpExchange ex, int status, String type, String encoding, byte[] body) throws IOException {
    if (type != null) ex.getResponseHeaders().add("Content-Type", type);
    if (encoding != null) ex.getResponseHeaders().add("Content-Encoding", encoding);
    ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }

  private AdminClient admin() {
    return new AdminClient(KeycloakConfig.builder().serverUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .realm("r").clientId("app").clientSecret("s3cret".toCharArray())
        .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(5)).build());
  }

  /** One facade call against {@code r} — its rendered value, or the exception it threw. */
  private Object attempt(Surface s, Reply r) {
    reply = r;
    try (AdminClient admin = admin()) {
      return s.render().apply(s.call().apply(admin));
    } catch (RuntimeException e) {
      return e;
    }
  }

  /** The verdict for a cell whose value must be returned — null when right. */
  private static String used(Object got, String expected) {
    if (got instanceof Throwable t) return "must be used (" + expected + ") — threw " + t;
    return expected.equals(got) ? null : "must read " + expected + " — read " + got;
  }

  /** The verdict for a cell that must be the lane's {@code not json} error — null when right. */
  private static String refused(Object got) {
    if (!(got instanceof Throwable t)) return "must be refused — used: " + got;
    if (t.getClass() != KeycloakTransportException.class) return "must be KeycloakTransportException — " + t;
    if (!NOT_JSON_MESSAGE.equals(t.getMessage())) return "message must be 「" + NOT_JSON_MESSAGE + "」 — " + t.getMessage();
    return quotesTheBody(t);
  }

  /** Whether the refusal {@code t} lets the body out — a message of its cause chain, or the judgement's own exception; null when not. */
  private static String quotesTheBody(Throwable t) {
    for (Throwable link : chain(t)) {
      // The judgement's own exception stays out of the SDK exception's reach (FacadeDumpTest exempts it on that ground).
      if (link instanceof AdminJsonBody.NotUtf8Json) return "the original refusal is reachable from the SDK exception — " + link;
      String message = String.valueOf(link.getMessage());
      for (String fragment : BODY_FRAGMENTS) {
        if (message.contains(fragment)) return "a message in the cause chain quotes the body (" + fragment + "): " + message;
      }
    }
    return null;
  }

  /**
   * The verdict for a cell that must fail exactly as the {@code not json} control did on the same surface — the same class and
   * the same message (compared with the captured control, not a second copy of it), no body text in the cause chain — null
   * when right.
   */
  private static String likeTheControl(Object control, Object got) {
    if (!(control instanceof Throwable c)) return "the not json control must fail — used: " + control;
    if (!(got instanceof Throwable t)) return "must fail like the not json control — used: " + got;
    if (t.getClass() != c.getClass()) return "must be " + c.getClass().getName() + " like the not json control — " + t;
    if (!Objects.equals(c.getMessage(), t.getMessage())) {
      return "message must be the not json control's 「" + c.getMessage() + "」 — " + t.getMessage();
    }
    return quotesTheBody(t);
  }

  /** The verdict for an error status: the lane's error for it, with the body read as on main — null when right. */
  private static String errorStatus(Object got, ErrorStatus e, String read) {
    String type = e.type().getSimpleName();
    if (!(got instanceof KeycloakAdminException x)) return "must be " + type + " — got " + got;
    if (x.getClass() != e.type()) return "must be " + type + " — " + x;
    if (x.getStatus() != e.status()) return "status must be " + e.status() + " — " + x.getStatus();
    String message = "Keycloak admin error (HTTP " + e.status() + ")";
    if (!message.equals(x.getMessage())) return "message must be 「" + message + "」 — " + x.getMessage();
    if (!read.equals(x.getKeycloakError())) {
      return "keycloakError must be the body read as text, as on main (" + visible(read) + ") — " + visible(x.getKeycloakError());
    }
    return null;
  }

  @Test void adminRestCharset_usedCells_returnTheValue_whateverTheCharset() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Surface s : SURFACES) {
      for (Cell c : USED_CELLS) {
        String bad = used(attempt(s, new Reply(c.type(), null, c.body().apply(s))), s.expected(E_ACUTE));
        record(table, wrong, s.name() + " · " + c.id(), bad);
      }
    }
    report("used", table, wrong);
  }

  @Test void adminRestCharset_refusedCells_areTheNotJsonError_onEverySurface() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Surface s : SURFACES) {
      for (Cell c : REFUSED_CELLS) {
        record(table, wrong, s.name() + " · " + c.id(), refused(attempt(s, new Reply(c.type(), null, c.body().apply(s)))));
      }
    }
    report("refused", table, wrong);
  }

  /**
   * Batch v — a facade read uses a 2xx body only under media type {@code application/json} (the token-response judge
   * {@link TokenResponseGuard#isJsonMediaType}: all Content-Type lines joined, a comma anywhere is not, the text before the
   * first {@code ;} trimmed of SP and HTAB, ASCII case ignored; no Content-Type is not) and only when it is JSON text — an empty
   * or whitespace-only body is not. Each refusal is exactly the {@code not json} control's error on the same surface.
   */
  @Test void adminRestCharset_otherMediaTypesAndEmptyBodies_failLikeNotJson_onEverySurface() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Surface s : SURFACES) {
      Object control = attempt(s, new Reply(NOT_JSON_CONTROL.type(), null, NOT_JSON_CONTROL.body().apply(s)));
      record(table, wrong, s.name() + " · " + NOT_JSON_CONTROL.id(),
          control instanceof Throwable t ? quotesTheBody(t) : "the not json control must fail — used: " + control);
      for (Cell c : MEDIA_REFUSED_CELLS) {
        record(table, wrong, s.name() + " · " + c.id(),
            likeTheControl(control, attempt(s, new Reply(c.type(), null, c.body().apply(s)))));
      }
      for (Cell c : EMPTY_CELLS) {
        record(table, wrong, s.name() + " · " + c.id(),
            likeTheControl(control, attempt(s, new Reply(c.type(), null, c.body().apply(s)))));
      }
      for (Cell c : NO_CONTENT_CELLS) {
        status = 204;
        Object got = attempt(s, new Reply(c.type(), null, c.body().apply(s)));
        status = 200;
        record(table, wrong, s.name() + " · " + c.id(), likeTheControl(control, got));
      }
      record(table, wrong, s.name() + " · " + JSON_NULL.id(),
          likeTheControl(control, attempt(s, new Reply(JSON_NULL.type(), null, JSON_NULL.body().apply(s)))));
    }
    report("media type · empty body", table, wrong);
  }

  /**
   * Registry {@code admin-list-element-shape-divergent} — a list read uses its top-level array only when every element is a JSON
   * object (not null, not an array). An element of any other shape is exactly the {@code not json} control's error on the same
   * read; {@code []}, {@code [{}]} and an object holding only a member the type does not bind are used. Measured on main
   * 66ff862a (this test, before the fix) — see the commit that adds it.
   */
  @Test void adminRestCharset_listReadElements_mustBeObjects_onEveryListRead() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (ListRead r : LIST_READS) {
      Object control = attemptList(r, utf8("not json"));
      record(table, wrong, r.name() + " · not json control",
          control instanceof Throwable t ? quotesTheBody(t) : "the not json control must fail — used: " + control);
      for (String[] e : ELEMENT_REFUSED) {
        record(table, wrong, r.name() + " · " + e[0], likeTheControl(control, attemptList(r, utf8(e[1]))));
      }
      for (String[] e : ELEMENT_USED) {
        record(table, wrong, r.name() + " · " + e[0], used(attemptList(r, utf8(e[1])), e[2].replace("T", r.type())));
      }
    }
    report("list element shape", table, wrong);
  }

  /** A facade list read — its name, the call, and the simple name of the representation its elements are. */
  private record ListRead(String name, Function<AdminClient, List<?>> call, String type) {}

  private static final List<ListRead> LIST_READS = List.of(
      new ListRead("users.search", a -> a.users().search("alice", 0, 10), "UserRepresentation"),
      new ListRead("clients.findByClientId", a -> a.clients().findByClientId("c1"), "ClientRepresentation"),
      new ListRead("groups.list", a -> a.groups().list(0, 10), "GroupRepresentation"),
      new ListRead("roles.list", a -> a.roles().list(), "RoleRepresentation"),
      new ListRead("realms.list", a -> a.realms().list(), "RealmRepresentation"),
      new ListRead("users.realmRoles", a -> a.users().realmRoles("u1"), "RoleRepresentation"),
      new ListRead("users.groups", a -> a.users().groups("u1", 0, 10), "GroupRepresentation"),
      new ListRead("groups.members", a -> a.groups().members("g1", 0, 10), "UserRepresentation"),
      new ListRead("clients.roles", a -> a.clients().roles("c1"), "RoleRepresentation"),
      new ListRead("users.clientRoles", a -> a.users().clientRoles("u1", "c1"), "RoleRepresentation"),
      new ListRead("users.credentials", a -> a.users().credentials("u1"), "CredentialRepresentation"),
      new ListRead("users.sessions", a -> a.users().sessions("u1"), "UserSessionRepresentation"));

  /** A top-level array with one element that is not a JSON object — {cell, body}. */
  private static final List<String[]> ELEMENT_REFUSED = List.of(
      new String[] {"[null]", "[null]"},
      new String[] {"[1]", "[1]"},
      new String[] {"[\"" + W_MARKER + "\"]", "[\"" + W_MARKER + "\"]"},
      new String[] {"[true]", "[true]"},
      new String[] {"[[]]", "[[]]"},
      new String[] {"[[{}]] (an array holding one object)", "[[{}]]"},
      new String[] {"[\"\"] (an empty string)", "[\"\"]"},
      new String[] {"an object then null", "[{},null]"});

  /** A top-level array whose elements are all objects — {cell, body, rendering with T for the read's type}. */
  private static final List<String[]> ELEMENT_USED = List.of(
      new String[] {"[]", "[]", "[]"},
      new String[] {"[{}]", "[{}]", "[T]"},
      new String[] {"[{\"" + W_MARKER + "\":1}]", "[{\"" + W_MARKER + "\":1}]", "[T]"});

  /** One facade list read against {@code body} (200 {@code application/json}) — its elements' class names, or what it threw. */
  private Object attemptList(ListRead r, byte[] body) {
    reply = new Reply(JSON, null, body);
    try (AdminClient admin = admin()) {
      List<String> out = new ArrayList<>();
      for (Object e : r.call().apply(admin)) out.add(e == null ? "null" : e.getClass().getSimpleName());
      return out.toString();
    } catch (RuntimeException e) {
      return e;
    }
  }

  /** Batch v — {@code application/json} in any ASCII case, OWS before the {@code ;} included, is used. */
  @Test void adminRestCharset_applicationJsonInAnyCase_isUsed_onEverySurface() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Surface s : SURFACES) {
      for (Cell c : MEDIA_USED_CELLS) {
        record(table, wrong, s.name() + " · " + c.id(),
            used(attempt(s, new Reply(c.type(), null, c.body().apply(s))), s.expected(MARKER)));
      }
    }
    report("media type used", table, wrong);
  }

  /**
   * The rule is the 2xx body's — an error status keeps the lane's error for it, its body read as it is on main, not judged as
   * UTF-8 JSON text (review of #1315: with the 2xx condition dropped every other cell here still passed). Measured on main
   * 91e6f67a (a probe on this harness): users.get 404 → KeycloakNotFoundException, users.search 400 · 500 →
   * KeycloakAdminException, message 「Keycloak admin error (HTTP n)」, keycloakError the body decoded as UTF-8 — the UTF-16LE text
   * keeps a 0x00 after each character, C3 28 reads as U+FFFD then 「(」. None is the transport (not json) error.
   */
  @Test void adminRestCharset_errorStatusBodies_areOutsideTheUtf8Rule() {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (ErrorStatus e : ERROR_STATUSES) {
      for (ErrorBody b : ERROR_BODIES) {
        status = e.status();
        Object got = attempt(e.surface(), b.reply());
        record(table, wrong, e.surface().name() + " · " + e.status() + " · " + b.id(), errorStatus(got, e, b.read()));
      }
    }
    report("error status", table, wrong);
  }

  /**
   * The judgement reads the bytes Jackson reads — after the content-coding is undone ({@code resteasy.allowGzip} →
   * GZIPDecodingInterceptor). A gzip stream carries 0x00 bytes of its own, so a judgement of the bytes on the wire would refuse
   * the UTF-8 cell.
   */
  @Test void adminRestCharset_judgesTheDecodedBytes_underGzip() throws IOException {
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    System.setProperty("resteasy.allowGzip", "true");
    try {
      for (Surface s : SURFACES) {
        record(table, wrong, s.name() + " · gzip of UTF-8",
            used(attempt(s, new Reply(JSON, "gzip", gzip(s.text(E_ACUTE)))), s.expected(E_ACUTE)));
        record(table, wrong, s.name() + " · gzip of UTF-16LE",
            refused(attempt(s, new Reply(JSON, "gzip", gzip(s.text(E_ACUTE, StandardCharsets.UTF_16LE))))));
      }
    } finally {
      System.clearProperty("resteasy.allowGzip");
    }
    report("gzip", table, wrong);
  }

  /** Well-formed UTF-8 in a member the representation does not bind — used. */
  private static final List<Object[]> WELL_FORMED = List.of(
      new Object[] {"U+0080 C2 80", bytes(0xC2, 0x80)},
      new Object[] {"U+07FF DF BF", bytes(0xDF, 0xBF)},
      new Object[] {"U+0800 E0 A0 80", bytes(0xE0, 0xA0, 0x80)},
      new Object[] {"U+1000 E1 80 80", bytes(0xE1, 0x80, 0x80)},
      new Object[] {"U+D7FF ED 9F BF", bytes(0xED, 0x9F, 0xBF)},
      new Object[] {"U+E000 EE 80 80", bytes(0xEE, 0x80, 0x80)},
      new Object[] {"U+FEFF EF BB BF not leading", bytes(0xEF, 0xBB, 0xBF)},
      new Object[] {"U+FFFF EF BF BF", bytes(0xEF, 0xBF, 0xBF)},
      new Object[] {"U+10000 F0 90 80 80", bytes(0xF0, 0x90, 0x80, 0x80)},
      new Object[] {"U+40000 F1 80 80 80", bytes(0xF1, 0x80, 0x80, 0x80)},
      new Object[] {"U+10FFFF F4 8F BF BF", bytes(0xF4, 0x8F, 0xBF, 0xBF)});

  /** Bytes that are not well-formed UTF-8 (RFC 3629), and 0x00, in a member the representation does not bind — refused. */
  private static final List<Object[]> ILL_FORMED = List.of(
      new Object[] {"stray continuation 80", bytes(0x80)},
      new Object[] {"stray continuation BF", bytes(0xBF)},
      new Object[] {"overlong C0 80", bytes(0xC0, 0x80)},
      new Object[] {"overlong C1 BF", bytes(0xC1, 0xBF)},
      new Object[] {"overlong E0 80 80", bytes(0xE0, 0x80, 0x80)},
      new Object[] {"overlong E0 9F BF", bytes(0xE0, 0x9F, 0xBF)},
      new Object[] {"overlong F0 80 80 80", bytes(0xF0, 0x80, 0x80, 0x80)},
      new Object[] {"overlong F0 8F BF BF", bytes(0xF0, 0x8F, 0xBF, 0xBF)},
      new Object[] {"surrogate ED A0 80", bytes(0xED, 0xA0, 0x80)},
      new Object[] {"surrogate ED BF BF", bytes(0xED, 0xBF, 0xBF)},
      new Object[] {"above U+10FFFF F4 90 80 80", bytes(0xF4, 0x90, 0x80, 0x80)},
      new Object[] {"F5 80 80 80", bytes(0xF5, 0x80, 0x80, 0x80)},
      new Object[] {"FF", bytes(0xFF)},
      new Object[] {"truncated E2 82 before the quote", bytes(0xE2, 0x82)},
      new Object[] {"truncated F0 9F 98 before the quote", bytes(0xF0, 0x9F, 0x98)},
      new Object[] {"a lead byte where a continuation is owed C2 C2 80", bytes(0xC2, 0xC2, 0x80)},
      new Object[] {"0x00", bytes(0x00)});

  @Test void adminRestCharset_judgesEveryByte_ofAMemberTheTypeDoesNotBind() {
    Surface list = SURFACES.get(0);
    List<String> table = new ArrayList<>();
    List<String> wrong = new ArrayList<>();
    for (Object[] v : WELL_FORMED) {
      record(table, wrong, "well-formed " + v[0],
          used(attempt(list, new Reply(JSON, null, list.unbound((byte[]) v[1]))), list.expected("alice")));
    }
    for (Object[] v : ILL_FORMED) {
      record(table, wrong, "ill-formed " + v[0], refused(attempt(list, new Reply(JSON, null, list.unbound((byte[]) v[1])))));
    }
    // the body ends inside a sequence — the sequence is owed past the end
    byte[] cut = concat(utf8(list.open() + "alice\",\"x\":\""), bytes(0xC3));
    record(table, wrong, "truncated C3 at the end of the body", refused(attempt(list, new Reply(JSON, null, cut))));
    report("unbound member", table, wrong);
  }

  /**
   * {@code raw()} keeps its behaviour — the same UTF-16LE {@code []} it reads as an empty list is refused through the facade,
   * on the same client (one RESTEasy client serves both).
   */
  @Test void adminRestCharset_rawIsLeftAlone() {
    reply = new Reply(JSON, null, "[]".getBytes(StandardCharsets.UTF_16LE));
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      List<UserRepresentation> viaRaw = admin.raw().realm("r").users().search("alice", 0, 10);
      if (!viaRaw.isEmpty()) wrong.add("raw() must read the UTF-16LE [] as an empty list — read " + viaRaw);
      Object viaFacade;
      try {
        viaFacade = admin.users().search("alice", 0, 10);
      } catch (RuntimeException e) {
        viaFacade = e;
      }
      String bad = refused(viaFacade);
      if (bad != null) wrong.add("facade: " + bad);
      List<UserRepresentation> again = admin.raw().realm("r").users().search("alice", 0, 10);
      if (!again.isEmpty()) wrong.add("raw() after a facade refusal must still read [] — read " + again);
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  /**
   * Batch v — {@code raw()} keeps its behaviour under another media type too. Measured on main f43ec4f5 (a probe on this
   * harness): {@code text/plain} + JSON through {@code raw()} throws {@link ResponseProcessingException} around a
   * {@link ProcessingException} 「RESTEASY003145: Unable to find a MessageBodyReader of content-type text/plain …」 — RESTEasy
   * has no reader for it. The facade on the same client fails like its {@code not json} control.
   */
  @Test void adminRestCharset_rawIsLeftAlone_underAnotherMediaType() {
    List<String> wrong = new ArrayList<>();
    try (AdminClient admin = admin()) {
      reply = new Reply(JSON, null, utf8("not json"));
      Object control = facadeSearch(admin);
      reply = new Reply("text/plain", null, SURFACES.get(0).text(MARKER));
      String bad = rawAsOnMain(admin);
      if (bad != null) wrong.add("raw(): " + bad);
      bad = likeTheControl(control, facadeSearch(admin));
      if (bad != null) wrong.add("facade: " + bad);
      bad = rawAsOnMain(admin);
      if (bad != null) wrong.add("raw() after the facade call: " + bad);
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  private static Object facadeSearch(AdminClient admin) {
    try {
      return admin.users().search("alice", 0, 10);
    } catch (RuntimeException e) {
      return e;
    }
  }

  /** {@code raw()} users.search under {@code text/plain} — RESTEasy's no-reader failure, as on main; null when so. */
  private static String rawAsOnMain(AdminClient admin) {
    try {
      return "must fail as on main (no reader for text/plain) — read " + admin.raw().realm("r").users().search("alice", 0, 10);
    } catch (RuntimeException e) {
      if (e.getClass() != ResponseProcessingException.class) return "must be ResponseProcessingException as on main — " + e;
      Throwable cause = e.getCause();
      if (cause == null || cause.getClass() != ProcessingException.class
          || !String.valueOf(cause.getMessage()).startsWith(NO_TEXT_PLAIN_READER)) {
        return "the cause must be RESTEasy's 「" + NO_TEXT_PLAIN_READER + " …」 as on main — " + cause;
      }
      return null;
    }
  }

  /** RESTEasy's message when no reader takes {@code text/plain} — what {@code raw()} gives on main. */
  private static final String NO_TEXT_PLAIN_READER =
      "RESTEASY003145: Unable to find a MessageBodyReader of content-type text/plain";

  private static void record(List<String> table, List<String> wrong, String cell, String bad) {
    table.add(cell + (bad == null ? " ok" : " WRONG — " + bad));
    if (bad != null) wrong.add(cell + ": " + bad);
  }

  private static void report(String what, List<String> table, List<String> wrong) {
    System.out.println("[AdminRestCharsetTest " + what + "]\n  " + String.join("\n  ", table));
    assertTrue(wrong.isEmpty(), () -> wrong.size() + " cells wrong:\n" + String.join("\n", wrong));
  }

  /** Every throwable in the cause chain, suppressed ones too (a cycle is walked once). */
  private static List<Throwable> chain(Throwable root) {
    List<Throwable> out = new ArrayList<>();
    Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    List<Throwable> todo = new ArrayList<>(List.of(root));
    while (!todo.isEmpty()) {
      Throwable t = todo.remove(todo.size() - 1);
      if (!seen.add(t)) continue;
      out.add(t);
      if (t.getCause() != null) todo.add(t.getCause());
      todo.addAll(List.of(t.getSuppressed()));
    }
    return out;
  }

  private static String renderUsers(Object r) {
    List<String> out = new ArrayList<>();
    for (Object u : (List<?>) r) out.add(renderUser(u));
    return out.size() == 1 ? out.get(0) : out.toString();
  }

  private static String renderUser(Object u) {
    UserRepresentation user = (UserRepresentation) u;
    return user.getId() + "=" + user.getUsername();
  }

  private static String renderGroup(Object g) {
    GroupRepresentation group = (GroupRepresentation) g;
    return group.getId() + "=" + group.getName();
  }

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  /** {@code s} with a U+0000 after each character — its UTF-16LE bytes read one byte per character. */
  private static String eachThenNul(String s) {
    StringBuilder out = new StringBuilder();
    for (char c : s.toCharArray()) out.append(c).append((char) 0);
    return out.toString();
  }

  /** {@code s} with each character outside printable ASCII as {@code <U+XXXX>} — a failure line stays readable. */
  private static String visible(String s) {
    if (s == null) return "null";
    StringBuilder out = new StringBuilder();
    for (char c : s.toCharArray()) out.append(c >= 0x20 && c < 0x7F ? String.valueOf(c) : String.format("<U+%04X>", (int) c));
    return out.toString();
  }

  private static byte[] bytes(int... values) {
    byte[] out = new byte[values.length];
    for (int i = 0; i < values.length; i++) out[i] = (byte) values[i];
    return out;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) out.writeBytes(p);
    return out.toByteArray();
  }

  private static byte[] gzip(byte[] plain) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (GZIPOutputStream z = new GZIPOutputStream(out)) {
      z.write(plain);
    }
    return out.toByteArray();
  }
}
