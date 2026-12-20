package io.relayroute.mobile;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/** A configured management origin, never a credential-bearing launch URL. */
public final class MagpieEndpoint {
  public static final String LOCAL = "http://127.0.0.1:3470/";
  private final String scheme;
  private final String host;
  private final int port;
  public final String url;

  private MagpieEndpoint(URI uri) {
    scheme = uri.getScheme().toLowerCase(Locale.ROOT);
    host = uri.getHost().toLowerCase(Locale.ROOT);
    port = uri.getPort() < 0 ? ("https".equals(scheme) ? 443 : 80) : uri.getPort();
    url = scheme + "://" + host + ((port == 443 && "https".equals(scheme)) ||
        (port == 80 && "http".equals(scheme)) ? "" : ":" + port) + "/";
  }

  public static MagpieEndpoint parse(String raw) {
    URI uri = httpUri(raw == null ? "" : raw.trim());
    if (uri == null) throw new IllegalArgumentException("请输入完整的 HTTP(S) 管理地址，例如 " + LOCAL);
    if (uri.getRawQuery() != null || uri.getRawFragment() != null ||
        (uri.getRawPath() != null && !uri.getRawPath().isEmpty() && !"/".equals(uri.getRawPath()))) {
      throw new IllegalArgumentException("这里只保存服务根地址，不要粘贴含密钥、查询参数或路径的登录链接；登录请在原版页面完成。");
    }
    if ("http".equalsIgnoreCase(uri.getScheme()) && !loopback(uri.getHost())) {
      throw new IllegalArgumentException("非本机服务必须使用 HTTPS，避免明文传输账号和管理凭据。");
    }
    return new MagpieEndpoint(uri);
  }

  public boolean owns(String raw) {
    URI uri = httpUri(raw);
    if (uri == null) return false;
    int p = uri.getPort() < 0 ? ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80) : uri.getPort();
    return scheme.equalsIgnoreCase(uri.getScheme()) && host.equalsIgnoreCase(uri.getHost()) && port == p;
  }

  public static boolean browserLink(String raw) {
    URI uri = httpUri(raw);
    return uri != null && ("https".equalsIgnoreCase(uri.getScheme()) || loopback(uri.getHost()));
  }

  public static String displayOrigin(String raw) {
    URI uri = httpUri(raw);
    return uri == null ? "无效地址" : new MagpieEndpoint(uri).url;
  }

  private static boolean loopback(String host) {
    return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) ||
        "[::1]".equalsIgnoreCase(host) || "::1".equalsIgnoreCase(host);
  }

  private static URI httpUri(String raw) {
    if (raw == null || raw.indexOf('\\') >= 0) return null;
    try {
      URI uri = new URI(raw);
      if (uri.isOpaque() || uri.getHost() == null || uri.getRawUserInfo() != null ||
          (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) ||
          uri.getPort() == 0 || uri.getPort() > 65535 || uri.getPort() < -1) return null;
      return uri;
    } catch (URISyntaxException e) { return null; }
  }
}
