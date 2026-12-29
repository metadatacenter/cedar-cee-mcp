package org.metadatacenter.cedar.cee;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class CeeBundleIdentityTest
{
  private static final byte[] SCRIPT = "const name = 'café';\r\n".getBytes(StandardCharsets.UTF_8);
  private static final String UNAVAILABLE = "CEE identity unavailable";

  @Test void reports_the_stamp_version_only_for_the_exact_script_bytes() throws Exception
  {
    String hash = sha256(SCRIPT);
    assertEquals("CEE 0.1.2 SHA-256 " + hash, read(stamp(hash), new ByteArrayInputStream(SCRIPT)));
    assertEquals(UNAVAILABLE, read(stamp(hash), text("different")));
    assertEquals(UNAVAILABLE, read(stamp(sha256(new byte[0])), InputStream.nullInputStream()));
  }

  @Test void rejects_missing_malformed_or_unfiltered_metadata() throws Exception
  {
    String hash = sha256(SCRIPT);
    for (String version : List.of("", " ", "${cee.version}", "0.1", "0.1.2\nextra", "bad\\uXXXX"))
      assertEquals(UNAVAILABLE, read(text("version=" + version + "\nsha256=" + hash),
          new ByteArrayInputStream(SCRIPT)), version);
    for (String digest : List.of("", "${cee.sha256}", hash.substring(1), hash + "0", hash.toUpperCase()))
      assertEquals(UNAVAILABLE, read(stamp(digest), new ByteArrayInputStream(SCRIPT)), digest);
    assertEquals(UNAVAILABLE, read(text(""), new ByteArrayInputStream(SCRIPT)));
    assertEquals(UNAVAILABLE, read(null, new ByteArrayInputStream(SCRIPT)));
  }

  @Test void missing_or_unreadable_script_does_not_break_the_diagnostic() throws Exception
  {
    String hash = sha256(SCRIPT);
    assertEquals(UNAVAILABLE, read(stamp(hash), null));
    InputStream broken = new InputStream() {
      @Override public int read() throws IOException { throw new IOException("unreadable"); }
    };
    assertEquals(UNAVAILABLE, read(stamp(hash), broken));
  }

  private static String read(@Nullable InputStream stamp, @Nullable InputStream bundle)
  {
    return CeeBundleIdentity.read(path -> path.equals(CeeWebServer.CEE_BUNDLE_RESOURCE) ? bundle : stamp);
  }

  private static InputStream stamp(String digest)
  {
    return text("version=0.1.2\nsha256=" + digest + "\n");
  }

  private static InputStream text(String value)
  {
    return new ByteArrayInputStream(value.getBytes(StandardCharsets.US_ASCII));
  }

  private static String sha256(byte[] bytes) throws Exception
  {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }
}
