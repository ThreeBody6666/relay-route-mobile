package io.relayroute.mobile;

/** URI checks run on the JVM without touching a device. */
public final class MagpieEndpointTest {
  private static int count;
  private static void check(boolean value) {
    if (!value) throw new AssertionError("Endpoint check " + (count + 1));
    count++;
  }
  private static void rejected(String value) {
    try { MagpieEndpoint.parse(value); }
    catch (IllegalArgumentException expected) { count++; return; }
    throw new AssertionError("Accepted " + value);
  }
  public static void main(String[] args) {
    MagpieEndpoint local = MagpieEndpoint.parse(MagpieEndpoint.LOCAL);
    check(local.owns("http://127.0.0.1:3470/?k=TEST_ONLY"));
    check(!local.owns("http://127.0.0.1:3471/"));
    check(!local.owns("http://127.0.0.1.evil.invalid:3470/"));
    check(!local.owns("http://user@127.0.0.1:3470/"));
    check(!local.owns("javascript:alert(1)"));
    check(MagpieEndpoint.parse("https://EXAMPLE.test:443/").url.equals("https://example.test/"));
    check(MagpieEndpoint.parse("http://[::1]:3470/").owns("http://[::1]:3470/api/providers"));
    check(MagpieEndpoint.browserLink("https://accounts.example.test/authorize?state=test"));
    check(!MagpieEndpoint.browserLink("intent://example.test"));
    check(!MagpieEndpoint.browserLink("file:///data/private"));
    check(!MagpieEndpoint.browserLink("http://example.test/"));
    check(MagpieEndpoint.displayOrigin("https://example.test/?code=TEST_ONLY").equals("https://example.test/"));
    for (String value : new String[]{"http://example.test/", "https://user:pass@example.test/", "https://example.test/path",
        "https://example.test/?k=TEST_ONLY", "https://example.test/#key", "https://example.test:0/",
        "https://example.test:65536/", "https://example.test\\@127.0.0.1/", "javascript:alert(1)", ""}) rejected(value);
    System.out.println("PASS Magpie endpoint checks (" + count + ")");
  }
}
