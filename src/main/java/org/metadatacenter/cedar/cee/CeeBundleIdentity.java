package org.metadatacenter.cedar.cee;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Verify the stable release stamp against the session server's classpath resource once, on first ping. */
final class CeeBundleIdentity
{
  private static final String UNAVAILABLE = "CEE identity unavailable";
  private static final String NUMBER = "(?:0|[1-9][0-9]*)";
  private static final Pattern STAMP = Pattern.compile(
      "version=(" + NUMBER + "(?:\\." + NUMBER + "){2})\\r?\\nsha256=([0-9a-f]{64})(?:\\r?\\n)?");

  static final String DESCRIPTION = read(CeeWebServer.class::getResourceAsStream);

  private CeeBundleIdentity() {}

  static String read(Function<String, @Nullable InputStream> resource)
  {
    try (InputStream stamp = resource.apply("/cedar-embeddable-editor.version");
         InputStream bundle = resource.apply(CeeWebServer.CEE_BUNDLE_RESOURCE)) {
      if (stamp == null || bundle == null)
        return UNAVAILABLE;
      var metadata = STAMP.matcher(new String(stamp.readAllBytes(), StandardCharsets.US_ASCII));
      if (!metadata.matches())
        return UNAVAILABLE;

      byte[] bytes = bundle.readAllBytes();
      String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
      if (bytes.length == 0 || !hash.equals(metadata.group(2)))
        return UNAVAILABLE;
      return "CEE " + metadata.group(1) + " SHA-256 " + hash;
    } catch (IOException | NoSuchAlgorithmException | SecurityException e) {
      return UNAVAILABLE;
    }
  }
}
