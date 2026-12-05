package io.github.xzawed.keycloak.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link AdminJsonBody.Utf8Only} read the three ways a reader can read it — one byte at a time ({@code read()}, which Jackson
 * does not use), one byte per bulk read (every sequence split across reads), and the whole body in one read. Each way passes
 * well-formed bytes through unchanged and refuses the others with the constant message; a leading BOM is refused, the same
 * bytes later are not, and a body with no byte but JSON whitespace (none at all too) is refused at its end — whitespace around
 * a value is not (batch v). The facade cells ({@code AdminRestCharsetTest}) pin the behaviour end to end.
 */
class AdminRestCharsetStreamTest {
  private static byte[] bytes(int... values) {
    byte[] out = new byte[values.length];
    for (int i = 0; i < values.length; i++) out[i] = (byte) values[i];
    return out;
  }

  private static final List<byte[]> PASSED = List.of(
      bytes('[', ']'), bytes(' ', '\t', '[', ']', '\r', '\n'), bytes(0xC3, 0xA9), bytes(0xE0, 0xA0, 0x80), bytes(0xED, 0x9F, 0xBF),
      bytes(0xF0, 0x90, 0x80, 0x80), bytes(0xF4, 0x8F, 0xBF, 0xBF), bytes(0xEF, 0xBB, 0xBE), bytes('[', 0xEF, 0xBB, 0xBF, ']'),
      bytes(0xEF, 0xBF, 0xBF));

  private static final List<byte[]> REFUSED = List.of(
      bytes(0xEF, 0xBB, 0xBF), bytes(0xEF, 0xBB, 0xBF, '[', ']'), bytes('[', 0x00, ']'), bytes(0x80), bytes(0xC1, 0xBF),
      bytes(0xE0, 0x9F, 0xBF), bytes(0xED, 0xA0, 0x80), bytes(0xF0, 0x8F, 0xBF, 0xBF), bytes(0xF4, 0x90, 0x80, 0x80),
      bytes(0xF5), bytes(0xC3), bytes('[', 0xE2, 0x82), bytes(0xC3, 0x00), bytes(), bytes(' ', '\t', '\r', '\n', ' '));

  /** One way of reading the whole stream. */
  @FunctionalInterface
  private interface Way {
    byte[] read(InputStream in) throws IOException;
  }

  private static final List<Way> WAYS = List.of(
      in -> {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int c = in.read(); c >= 0; c = in.read()) out.write(c);
        return out.toByteArray();
      },
      in -> {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] one = new byte[3];
        for (int n = in.read(one, 1, 1); n >= 0; n = in.read(one, 1, 1)) out.write(one, 1, n);
        return out.toByteArray();
      },
      InputStream::readAllBytes);

  @Test void adminRestCharset_theStreamJudgesEveryWayOfReading() throws IOException {
    List<String> wrong = new ArrayList<>();
    for (int way = 0; way < WAYS.size(); way++) {
      for (byte[] body : PASSED) {
        try (InputStream in = new AdminJsonBody.Utf8Only(new ByteArrayInputStream(body))) {
          byte[] got = WAYS.get(way).read(in);
          if (!Arrays.equals(got, body)) wrong.add("way " + way + " changed " + Arrays.toString(body));
        } catch (AdminJsonBody.NotUtf8Json e) {
          wrong.add("way " + way + " refused " + Arrays.toString(body));
        }
      }
      for (byte[] body : REFUSED) {
        try (InputStream in = new AdminJsonBody.Utf8Only(new ByteArrayInputStream(body))) {
          WAYS.get(way).read(in);
          wrong.add("way " + way + " passed " + Arrays.toString(body));
        } catch (AdminJsonBody.NotUtf8Json e) {
          if (!AdminJsonBody.NOT_UTF8_JSON.equals(e.getMessage())) wrong.add("message " + e.getMessage());
        }
      }
    }
    assertTrue(wrong.isEmpty(), () -> String.join("\n", wrong));
  }

  @Test void adminRestCharset_theStreamPassesAvailableAndClose() throws IOException {
    boolean[] closed = {false};
    InputStream inner = new ByteArrayInputStream(bytes('[', ']')) {
      @Override public void close() {
        closed[0] = true;
      }
    };
    InputStream in = new AdminJsonBody.Utf8Only(inner);
    assertEquals(2, in.available(), "available() must be the inner stream's");
    in.close();
    assertTrue(closed[0], "close() must close the inner stream");
  }
}
