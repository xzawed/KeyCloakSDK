package io.github.xzawed.keycloak.admin;

import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.keycloak.admin.client.CreatedResponseUtil;

/**
 * The id a create's answer names — registry admin-create-relative-location and admin-created-id-encoding-divergent, the
 * same rule in the eight SDKs whose creates return an id (PHP's return nothing). admin-client's
 * {@link CreatedResponseUtil#getCreatedId} takes everything after the last {@code /} of the decoded path of the
 * {@code Location} as it came: a relative one is not resolved, another collection's id comes back as this one's, a trailing
 * {@code /} gives an empty id, and {@code %20} comes back decoded.
 */
final class CreatedIds {
  private CreatedIds() {}

  /**
   * The {@code Location} value (SP and HTAB trimmed at both ends) resolved against {@code sentTo} — the URL the create was
   * sent to (RFC 9110 §10.2.2 — a relative one too) — then the last segment of the resolved path (still encoded; one
   * trailing {@code /} ignored), whose segment before it must be the collection the create posted to. Never the query or
   * the fragment. Null — no id, as for an answer without a {@code Location} — when the value is absent, empty or does not
   * parse, or the resolved path names no id in that collection (another collection's id included). An answer other than
   * 201 fails as admin-client's does.
   *
   * <p>When it names one, the id returned is that segment percent-decoded as UTF-8 ({@link #decoded}). Users and groups
   * take this form: Keycloak refuses a sent user id (400) and reads a sent group id as a move, so it never stores one.
   */
  static String of(Response response, URI sentTo) {
    return of(response, sentTo, null);
  }

  /**
   * {@link #of(Response, URI)} for a create that can carry its own id — clients only: the id returned is {@code sentId} when
   * that is a non-empty string (Keycloak stores a sent client id verbatim, and its {@code Location} keeps valid {@code %XX}
   * triples while encoding the rest, so only the sent value is exact), otherwise the decoded segment. Every check is the
   * same; only the value returned on success differs.
   */
  static String of(Response response, URI sentTo, String sentId) {
    if (!response.getStatusInfo().equals(Response.Status.CREATED)) {
      return CreatedResponseUtil.getCreatedId(response); // throws, as it always did
    }
    String value = trimSpHtab(Objects.toString(response.getHeaderString(HttpHeaders.LOCATION), ""));
    if (value.isEmpty()) {
      return null;
    }
    URI resolved;
    try {
      resolved = sentTo.resolve(new URI(value));
    } catch (URISyntaxException e) {
      return null;
    }
    // 불투명 URI(`mailto:x`)의 경로는 null 이다 — 조각이 없다
    String[] named = lastSegments(Objects.toString(resolved.getRawPath(), ""));
    String id = named[1];
    if (id.isEmpty() || !lastSegments(sentTo.getRawPath())[1].equals(named[0])) {
      return null;
    }
    return sentId != null && !sentId.isEmpty() ? sentId : decoded(id);
  }

  /**
   * {@code segment} percent-decoded: each {@code %} followed by two hex digits (either case) becomes one byte and nothing
   * else changes ({@code +} stays {@code +}); the bytes must be valid UTF-8 (no overlong or surrogate form). When they are
   * not, or a {@code %} is not followed by two hex digits, {@code segment} comes back unchanged — never a new failure.
   * Not {@link java.net.URLDecoder}: it turns {@code +} into a space.
   */
  static String decoded(String segment) {
    if (segment.indexOf('%') < 0) {
      return segment;
    }
    ByteArrayOutputStream bytes = new ByteArrayOutputStream(segment.length());
    int run = 0; // 아직 옮기지 않은 `%` 아닌 글자의 시작
    for (int i = 0; i < segment.length(); i++) {
      if (segment.charAt(i) != '%') {
        continue;
      }
      int hi = i + 2 < segment.length() ? hex(segment.charAt(i + 1)) : -1;
      int lo = hi < 0 ? -1 : hex(segment.charAt(i + 2));
      if (lo < 0 || !copyUtf8(segment.substring(run, i), bytes)) {
        return segment;
      }
      bytes.write(hi << 4 | lo);
      i += 2;
      run = i + 1;
    }
    if (!copyUtf8(segment.substring(run), bytes)) {
      return segment;
    }
    try {
      return StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes.toByteArray()))
          .toString();
    } catch (CharacterCodingException e) {
      return segment;
    }
  }

  /** The value of an ASCII hex digit, -1 for anything else ({@link Character#digit} also takes non-ASCII digits). */
  private static int hex(char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'a' && c <= 'f') {
      return c - 'a' + 10;
    }
    if (c >= 'A' && c <= 'F') {
      return c - 'A' + 10;
    }
    return -1;
  }

  /** Appends the UTF-8 bytes of {@code text} — false when it has none (an unpaired surrogate). */
  private static boolean copyUtf8(String text, ByteArrayOutputStream out) {
    try {
      ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .encode(CharBuffer.wrap(text));
      out.write(encoded.array(), encoded.arrayOffset() + encoded.position(), encoded.remaining());
      return true;
    } catch (CharacterCodingException e) {
      return false;
    }
  }

  /**
   * {@code s} without SP and HTAB at either end — a loop, not a regex: {@code [ \t]+$} retries from every position of a long
   * inner run and goes quadratic.
   */
  private static String trimSpHtab(String s) {
    int start = 0;
    int end = s.length();
    while (start < end && (s.charAt(start) == ' ' || s.charAt(start) == '\t')) {
      start++;
    }
    while (end > start && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
      end--;
    }
    return s.substring(start, end);
  }

  /** The last two segments of a URI path, one trailing {@code /} ignored — the first null when it has one only. */
  private static String[] lastSegments(String path) {
    String p = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    int last = p.lastIndexOf('/');
    if (last < 0) {
      return new String[] {null, p};
    }
    String head = p.substring(0, last);
    return new String[] {head.substring(head.lastIndexOf('/') + 1), p.substring(last + 1)};
  }
}
