package io.relayroute.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.UUID;
import java.util.Base64;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Local OpenAI-compatible gateway. Pure Java (org.json only) so routing and
 * failover can be tested on a desktop JVM with mock relay servers.
 */
public final class GatewayCore {
  public static final int DEFAULT_PORT = 3425;
  private static final long BALANCE_MAX_AGE_MS = 15 * 60 * 1000L;
  private static final double BALANCE_EPSILON = 1e-6;
  private static final int MAX_REQUEST_BYTES = 64 * 1024 * 1024;
  private static final int MAX_RESPONSE_BYTES = 64 * 1024 * 1024;
  private static final int MAX_LOG_LINES = 120;

  private final GatewayStore store;
  private final Object configLock = new Object();
  private final Object stateLock = new Object();
  private final Object lifecycleLock = new Object();
  private final Deque<JSONObject> logLines = new ArrayDeque<>();

  private volatile JSONObject config = new JSONObject();
  private volatile int port = DEFAULT_PORT;
  private volatile String bindAddress = "127.0.0.1";
  private volatile String networkMode = "local";
  private volatile String publicUrl = "";
  private volatile String token = "";
  private volatile int balanceRefreshSec = 60;
  private volatile boolean running = false;
  private volatile String lastError = "";
  private volatile long lastBalanceRefreshAt = 0L;

  private JSONObject keyStates = new JSONObject();
  private JSONObject seatStates = new JSONObject();
  private JSONObject balances = new JSONObject();
  private JSONObject stats = new JSONObject();
  private JSONObject affinity = new JSONObject();
  private final ConcurrentHashMap<String, Integer> rotationCounters = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, ConcurrentHashMap<String, Double>> weightCounters = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, JSONObject> oauthPending = new ConcurrentHashMap<>();

  private volatile HttpServer httpServer;
  private volatile ExecutorService requestPool;
  private volatile ExecutorService balancePool;
  private volatile ScheduledExecutorService scheduler;
  private volatile ScheduledFuture<?> balanceTask;
  private final AtomicBoolean balanceRefreshRunning = new AtomicBoolean(false);

  public GatewayCore(GatewayStore store) {
    this.store = store;
    loadState();
    try {
      JSONObject loaded = readConfigFromStore(true);
      applyConfigFields(loaded);
      store.saveConfig(loaded.toString());
    } catch (Exception e) {
      JSONObject fallback = normalizeConfig(new JSONObject());
      applyConfigFields(fallback);
      try { store.saveConfig(fallback.toString()); } catch (Exception ignored) { }
    }
  }

  // ------------------------------------------------------------------ config

  private JSONObject readConfigFromStore(boolean initial) {
    JSONObject normalized;
    try {
      String raw = store.loadConfig();
      JSONObject input = raw == null || raw.trim().isEmpty() ? new JSONObject() : new JSONObject(raw);
      normalized = normalizeConfig(input);
    } catch (Exception e) {
      normalized = normalizeConfig(new JSONObject());
    }
    if (initial) {
      boolean changed = migrateLegacySecrets(normalized);
      if (changed) {
        try { store.saveConfig(normalized.toString()); } catch (Exception ignored) { }
      }
    }
    return normalized;
  }

  private void applyConfigFields(JSONObject cfg) {
    synchronized (configLock) {
      config = cfg;
      port = cfg.optInt("port", DEFAULT_PORT);
      networkMode = cfg.optString("networkMode", "local").equals("lan") ? "lan" : "local";
      bindAddress = networkMode.equals("lan") ? "0.0.0.0" : "127.0.0.1";
      publicUrl = cfg.optString("publicUrl", "");
      token = cfg.optString("token", "");
      balanceRefreshSec = Math.max(15, Math.min(3600, cfg.optInt("balanceRefreshSec", 60)));
    }
  }

  private boolean migrateLegacySecrets(JSONObject cfg) {
    boolean changed = false;
    JSONArray providers = cfg.optJSONArray("providers");
    if (providers == null) return false;
    for (int i = 0; i < providers.length(); i++) {
      JSONObject p = providers.optJSONObject(i);
      if (p == null) continue;
      JSONArray keys = p.optJSONArray("keys");
      if (keys != null && keys.length() > 0) continue;
      String pid = p.optString("id", "");
      if (pid.isEmpty()) continue;
      if (!store.hasSecret("provider." + pid)) continue;
      String secret = store.getSecret("provider." + pid);
      if (secret == null || secret.isEmpty()) continue;
      String kid = uid("k");
      if (!store.putSecret("key." + kid, secret)) continue;
      store.removeSecret("provider." + pid);
      JSONArray newKeys = new JSONArray();
      try {
        newKeys.put(new JSONObject().put("id", kid).put("name", "主账号").put("enabled", true));
        p.put("keys", newKeys);
        changed = true;
      } catch (JSONException ignored) { }
    }
    return changed;
  }

  private JSONObject normalizeConfig(JSONObject input) {
    JSONObject out = new JSONObject();
    try {
      out.put("version", 2);
      int portValue = input.optInt("port", DEFAULT_PORT);
      if (portValue < 1024 || portValue > 65535) portValue = DEFAULT_PORT;
      out.put("port", portValue);
      String tok = input.optString("token", "").trim();
      if (tok.isEmpty()) tok = randomToken();
      out.put("token", tok);
      int br = input.optInt("balanceRefreshSec", 60);
      if (br < 15) br = 15;
      if (br > 3600) br = 3600;
      out.put("balanceRefreshSec", br);

      JSONArray providersOut = new JSONArray();
      Set<String> providerIds = new HashSet<>();
      JSONArray providers = input.optJSONArray("providers");
      if (providers != null) {
        for (int i = 0; i < providers.length(); i++) {
          JSONObject src = providers.optJSONObject(i);
          if (src == null) continue;
          JSONObject p = new JSONObject();
          String id = src.optString("id", "").trim();
          if (id.isEmpty() || !providerIds.add(id)) {
            do { id = uid("p"); } while (!providerIds.add(id));
          }
          p.put("id", id);
          String name = src.optString("name", "").trim();
          if (name.isEmpty()) name = "中转站 " + (i + 1);
          p.put("name", name);
          String baseUrl = src.optString("baseUrl", "").trim();
          try { baseUrl = normalizeBaseUrl(baseUrl); } catch (Exception ignored) { }
          p.put("baseUrl", baseUrl);
          p.put("enabled", src.optBoolean("enabled", true));
          p.put("balanceUrl", src.optString("balanceUrl", "").trim());
          p.put("balancePath", src.optString("balancePath", "").trim());
          p.put("balanceTotalPath", src.optString("balanceTotalPath", "").trim());
          p.put("balanceUsedPath", src.optString("balanceUsedPath", "").trim());
          p.put("proxyUrl", src.optString("proxyUrl", "").trim());
          String authMode = optTrimString(src, "authMode", "apikey").toLowerCase(Locale.ROOT);
          if (!authMode.equals("oauth")) authMode = "apikey";
          p.put("authMode", authMode);
          p.put("oauth", normalizeOAuth(src.optJSONObject("oauth")));

          JSONArray keysOut = new JSONArray();
          Set<String> keyIds = new HashSet<>();
          JSONArray keys = src.optJSONArray("keys");
          if (keys != null) {
            for (int k = 0; k < keys.length(); k++) {
              JSONObject ks = keys.optJSONObject(k);
              if (ks == null) continue;
              String kid = ks.optString("id", "").trim();
              if (kid.isEmpty() || !keyIds.add(kid)) {
                do { kid = uid("k"); } while (!keyIds.add(kid));
              }
              JSONObject ko = new JSONObject();
              ko.put("id", kid);
              String kn = ks.optString("name", "").trim();
              if (kn.isEmpty()) kn = "账号 " + (k + 1);
              ko.put("name", kn);
              ko.put("enabled", ks.optBoolean("enabled", true));
              keysOut.put(ko);
            }
          }
          p.put("keys", keysOut);

          JSONArray modelsOut = new JSONArray();
          Set<String> modelIds = new HashSet<>();
          JSONArray models = src.optJSONArray("models");
          if (models != null) {
            for (int m = 0; m < models.length(); m++) {
              Object raw = models.opt(m);
              String mid = "";
              String label = "";
              if (raw instanceof String) {
                mid = ((String) raw).trim();
              } else if (raw instanceof JSONObject) {
                JSONObject mo = (JSONObject) raw;
                mid = mo.optString("id", "").trim();
                label = mo.optString("label", "").trim();
              }
              if (mid.isEmpty()) continue;
              String lower = mid.toLowerCase(Locale.ROOT);
              if (!modelIds.add(lower)) continue;
              JSONObject mo = new JSONObject();
              mo.put("id", mid);
              mo.put("label", label.isEmpty() ? mid : label);
              modelsOut.put(mo);
            }
          }
          p.put("models", modelsOut);
          providersOut.put(p);
        }
      }
      out.put("providers", providersOut);

      JSONArray groupsOut = new JSONArray();
      Set<String> groupIds = new HashSet<>();
      Set<String> groupNames = new HashSet<>();
      JSONArray groups = input.optJSONArray("groups");
      if (groups != null) {
        for (int i = 0; i < groups.length(); i++) {
          JSONObject src = groups.optJSONObject(i);
          if (src == null) continue;
          String name = src.optString("name", "").trim();
          if (name.isEmpty()) name = "路由组 " + (i + 1);
          String lowerName = name.toLowerCase(Locale.ROOT);
          if (!groupNames.add(lowerName)) continue;
          String id = src.optString("id", "").trim();
          if (id.isEmpty() || !groupIds.add(id)) {
            do { id = uid("g"); } while (!groupIds.add(id));
          }
          JSONObject go = new JSONObject();
          go.put("id", id);
          go.put("name", name);
          go.put("enabled", src.optBoolean("enabled", true));
          go.put("routing", normalizeRouting(src.optString("routing", "smart")));
          go.put("stays", normalizeStays(src.optString("stays", "off")));
          go.put("weights", normalizeWeights(src.optJSONObject("weights")));
          go.put("intent", normalizeIntent(src.optJSONObject("intent")));
          JSONArray membersOut = new JSONArray();
          Set<String> seen = new HashSet();
          JSONArray members = src.optJSONArray("members");
          if (members != null) {
            for (int m = 0; m < members.length(); m++) {
              JSONObject ms = members.optJSONObject(m);
              if (ms == null) continue;
              String pid = ms.optString("providerId", "").trim();
              String mid = ms.optString("modelId", "").trim();
              if (pid.isEmpty() || mid.isEmpty()) continue;
              if (!seen.add(pid + "\u0001" + mid)) continue;
              JSONObject mo = new JSONObject();
              mo.put("providerId", pid);
              mo.put("modelId", mid);
              membersOut.put(mo);
            }
          }
          go.put("members", membersOut);
          groupsOut.put(go);
        }
      }
      out.put("groups", groupsOut);

      JSONObject autoOut = new JSONObject();
      JSONObject autoIn = input.optJSONObject("autoSettings");
      if (autoIn != null) {
        Iterator<String> keys = autoIn.keys();
        while (keys.hasNext()) {
          String key = keys.next();
          JSONObject src = autoIn.optJSONObject(key);
          if (src == null || key.trim().isEmpty()) continue;
          JSONObject setting = new JSONObject();
          setting.put("routing", normalizeRouting(src.optString("routing", "smart")));
          setting.put("stays", normalizeStays(src.optString("stays", "off")));
          setting.put("weights", normalizeWeights(src.optJSONObject("weights")));
          setting.put("intent", normalizeIntent(src.optJSONObject("intent")));
          autoOut.put(key.trim(), setting);
        }
      }
      out.put("autoSettings", autoOut);

      out.put("pricing", normalizePricing(input.optJSONObject("pricing")));
      out.put("tools", normalizeTools(input.optJSONObject("tools")));

      String networkMode = input.optString("networkMode", "local").trim().toLowerCase(Locale.ROOT);
      out.put("networkMode", networkMode.equals("lan") ? "lan" : "local");
      out.put("publicUrl", input.optString("publicUrl", "").trim());

      JSONArray gatewayKeysOut = new JSONArray();
      Set<String> gatewayKeyIds = new HashSet<>();
      JSONArray gatewayKeys = input.optJSONArray("gatewayKeys");
      if (gatewayKeys != null) {
        for (int i = 0; i < gatewayKeys.length(); i++) {
          JSONObject src = gatewayKeys.optJSONObject(i);
          if (src == null) continue;
          String gid = src.optString("id", "").trim();
          if (gid.isEmpty() || !gatewayKeyIds.add(gid)) {
            do { gid = uid("gw"); } while (!gatewayKeyIds.add(gid));
          }
          JSONObject go = new JSONObject();
          go.put("id", gid);
          String name = src.optString("name", "").trim();
          if (name.isEmpty()) name = "客户端 " + (i + 1);
          go.put("name", name);
          go.put("enabled", src.optBoolean("enabled", true));
          gatewayKeysOut.put(go);
        }
      }
      out.put("gatewayKeys", gatewayKeysOut);

      JSONObject githubOut = new JSONObject();
      JSONObject githubIn = input.optJSONObject("github");
      githubOut.put("gistId", githubIn == null ? "" : githubIn.optString("gistId", "").trim());
      githubOut.put("lastSyncAt", githubIn == null ? 0L : githubIn.optLong("lastSyncAt", 0L));
      githubOut.put("autoUpload", githubIn != null && githubIn.optBoolean("autoUpload", false));
      out.put("github", githubOut);

      JSONArray pluginsOut = new JSONArray();
      Set<String> pluginPackages = new HashSet<>();
      JSONArray pluginsIn = input.optJSONArray("plugins");
      if (pluginsIn != null) {
        for (int i = 0; i < pluginsIn.length(); i++) {
          JSONObject src = pluginsIn.optJSONObject(i);
          if (src == null) continue;
          String pkg = src.optString("package", "").trim();
          if (pkg.isEmpty() || !pluginPackages.add(pkg)) continue;
          JSONObject po = new JSONObject();
          po.put("package", pkg);
          po.put("name", src.optString("name", pkg).trim());
          po.put("kind", src.optString("kind", "middleware").trim());
          po.put("enabled", src.optBoolean("enabled", true));
          Object optionsRaw = src.opt("options");
          if (optionsRaw instanceof JSONObject) po.put("options", optionsRaw);
          else if (optionsRaw instanceof String) {
            try { po.put("options", new JSONObject((String) optionsRaw)); } catch (Exception ignored) { po.put("options", new JSONObject()); }
          } else po.put("options", new JSONObject());
          pluginsOut.put(po);
        }
      }
      out.put("plugins", pluginsOut);
    } catch (JSONException e) {
      // JSONException should be impossible for a freshly built object.
    }
    return out;
  }

  private static String normalizeRouting(String value) {
    String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    if (v.equals("order") || v.equals("rotate") || v.equals("usage") || v.equals("fast") || v.equals("weight")) return v;
    return "smart";
  }

  private static String normalizeStays(String value) {
    String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    if (v.equals("session") || v.equals("auto") || v.equals("strict")) return v;
    return "off";
  }

  private static JSONObject normalizeWeights(JSONObject src) {
    JSONObject out = new JSONObject();
    if (src == null) return out;
    try {
      Iterator<String> keys = src.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        double v = src.optDouble(key, 0);
        if (!Double.isNaN(v) && v > 0) out.put(key, Math.max(1, Math.min(1000, Math.round(v))));
      }
    } catch (Exception ignored) { }
    return out;
  }

  private static String optTrimString(JSONObject obj, String key, String fallback) {
    if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) return fallback;
    String v = obj.optString(key, fallback);
    return v == null ? fallback : v.trim();
  }

  private static JSONObject normalizeIntent(JSONObject src) {
    JSONObject out = new JSONObject();
    try {
      boolean enabled = src != null && src.optBoolean("enabled", false);
      String classifier = src == null ? "" : optTrimString(src, "classifier", "");
      JSONObject labelsOut = new JSONObject();
      JSONObject labelsIn = src == null ? null : src.optJSONObject("labels");
      if (labelsIn != null) {
        Iterator<String> it = labelsIn.keys();
        while (it.hasNext()) {
          String rawLabel = it.next();
          if (rawLabel == null) continue;
          String label = rawLabel.trim();
          if (label.isEmpty()) continue;
          Object rawTarget = labelsIn.opt(rawLabel);
          if (rawTarget == null || rawTarget == JSONObject.NULL) continue;
          String target = String.valueOf(rawTarget).trim();
          if (target.isEmpty()) continue;
          labelsOut.put(label, target);
        }
      }
      out.put("enabled", enabled);
      out.put("classifier", classifier);
      out.put("labels", labelsOut);
    } catch (JSONException ignored) { }
    return out;
  }

  private static JSONObject normalizePricing(JSONObject src) {
    JSONObject out = new JSONObject();
    if (src == null) return out;
    try {
      Iterator<String> keys = src.keys();
      while (keys.hasNext()) {
        String rawKey = keys.next();
        if (rawKey == null) continue;
        String key = rawKey.trim();
        if (key.isEmpty()) continue;
        JSONObject p = src.optJSONObject(rawKey);
        if (p == null) continue;
        JSONObject po = new JSONObject();
        boolean valid = false;
        String[] fields = {"input", "output", "cached"};
        for (String field : fields) {
          if (!p.has(field) || p.isNull(field)) continue;
          Object rawVal = p.opt(field);
          double v;
          if (rawVal instanceof Number) {
            v = ((Number) rawVal).doubleValue();
          } else {
            try { v = Double.parseDouble(String.valueOf(rawVal).trim()); } catch (Exception e) { continue; }
          }
          if (Double.isNaN(v) || Double.isInfinite(v)) continue;
          if (v < 0) v = 0;
          po.put(field, v);
          valid = true;
        }
        if (!valid) continue;
        out.put(key, po);
      }
    } catch (Exception ignored) { }
    return out;
  }

  private static JSONObject normalizeTools(JSONObject src) {
    JSONObject out = new JSONObject();
    try {
      String provider = src == null ? "" : optTrimString(src, "searchProvider", "").toLowerCase(Locale.ROOT);
      if (!provider.equals("tavily") && !provider.equals("brave")) provider = "";
      String baseUrl = src == null ? "" : optTrimString(src, "searchBaseUrl", "");
      out.put("searchProvider", provider);
      out.put("searchBaseUrl", baseUrl);
    } catch (JSONException ignored) { }
    return out;
  }

  private static JSONObject normalizeOAuth(JSONObject src) {
    JSONObject out = new JSONObject();
    try {
      out.put("authorizeUrl", src == null ? "" : optTrimString(src, "authorizeUrl", ""));
      out.put("tokenUrl", src == null ? "" : optTrimString(src, "tokenUrl", ""));
      out.put("clientId", src == null ? "" : optTrimString(src, "clientId", ""));
      out.put("clientSecret", src == null ? "" : optTrimString(src, "clientSecret", ""));
      out.put("scope", src == null ? "" : optTrimString(src, "scope", ""));
      String redirectUri = src == null ? "" : optTrimString(src, "redirectUri", "");
      if (redirectUri.isEmpty()) redirectUri = "io.relayroute.mobile://oauth";
      out.put("redirectUri", redirectUri);
      out.put("usePkce", src == null ? true : src.optBoolean("usePkce", true));
      JSONObject extraOut = new JSONObject();
      if (src != null) {
        Object rawExtra = src.opt("extraAuthParams");
        JSONObject extraIn = null;
        if (rawExtra instanceof JSONObject) {
          extraIn = (JSONObject) rawExtra;
        } else if (rawExtra instanceof String) {
          String s = ((String) rawExtra).trim();
          if (!s.isEmpty()) {
            try { extraIn = new JSONObject(s); } catch (Exception ignored) { }
          }
        }
        if (extraIn != null) {
          Iterator<String> it = extraIn.keys();
          while (it.hasNext()) {
            String rawKey = it.next();
            if (rawKey == null) continue;
            String key = rawKey.trim();
            if (key.isEmpty()) continue;
            Object rawVal = extraIn.opt(rawKey);
            if (rawVal == null || rawVal == JSONObject.NULL) continue;
            String val = String.valueOf(rawVal).trim();
            if (val.isEmpty()) continue;
            extraOut.put(key, val);
          }
        }
      }
      out.put("extraAuthParams", extraOut);
    } catch (JSONException ignored) { }
    return out;
  }

  private static String normalizeBaseUrl(String raw) throws Exception {
    String value = raw.trim();
    while (value.endsWith("/")) value = value.substring(0, value.length() - 1);
    value = value.replaceAll("(?i)/(?:chat/completions|responses/compact|responses|models)$", "");
    URL url = new URL(value);
    String protocol = url.getProtocol();
    if (!("http".equalsIgnoreCase(protocol) || "https".equalsIgnoreCase(protocol))) {
      throw new IllegalArgumentException("baseUrl 必须以 http:// 或 https:// 开头");
    }
    String path = url.getPath();
    if (path == null) path = "";
    while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
    if (!path.toLowerCase(Locale.ROOT).endsWith("/v1")) path = path + "/v1";
    String authority = url.getAuthority();
    return protocol.toLowerCase(Locale.ROOT) + "://" + authority + path;
  }

  public JSONObject updateConfig(String rawJson) throws JSONException {
    JSONObject input = new JSONObject(rawJson);
    JSONObject normalized = normalizeConfig(input);
    synchronized (lifecycleLock) {
      int oldPort = port;
      String oldBind = bindAddress;
      // Keep the existing gateway token if the UI sends an empty token value.
      if (input.optString("token", "").isEmpty() && token != null && !token.isEmpty()) {
        try { normalized.put("token", token); } catch (JSONException ignored) { }
      }
      store.saveConfig(normalized.toString());
      applyConfigFields(normalized);
      if (running) {
        if (oldPort != port || !oldBind.equals(bindAddress)) {
          stopLocked();
          try {
            startLocked();
          } catch (Exception e) {
            lastError = "启动失败: " + safeMessage(e);
            addLog("error", lastError);
          }
        } else {
          rescheduleBalanceRefresh();
        }
      }
    }
    return normalized;
  }

  public String getConfigJson() {
    return config.toString();
  }

  // ------------------------------------------------------------------ OAuth 2.0 PKCE provider accounts

  private static String randomUrlSafe(int bytes) {
    byte[] b = new byte[bytes];
    new java.security.SecureRandom().nextBytes(b);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
  }

  private static long parseLongQuiet(Object v) {
    if (v == null || v == JSONObject.NULL) return 0L;
    if (v instanceof Number) return ((Number) v).longValue();
    try {
      return Long.parseLong(String.valueOf(v).trim());
    } catch (Exception e) {
      try { return (long) Double.parseDouble(String.valueOf(v).trim()); } catch (Exception ignored) { return 0L; }
    }
  }

  public String oauthStart(String providerId) throws Exception {
    JSONObject p = findProvider(providerId);
    if (p == null) throw new Exception("未找到 Provider: " + providerId);
    JSONObject oauth = p.optJSONObject("oauth");
    if (oauth == null) oauth = new JSONObject();
    String authorizeUrl = optTrimString(oauth, "authorizeUrl", "");
    String tokenUrl = optTrimString(oauth, "tokenUrl", "");
    String clientId = optTrimString(oauth, "clientId", "");
    if (authorizeUrl.isEmpty() || tokenUrl.isEmpty() || clientId.isEmpty()) {
      throw new Exception("OAuth 配置不完整（需要 authorizeUrl、tokenUrl、clientId）");
    }
    String redirectUri = optTrimString(oauth, "redirectUri", "");
    if (redirectUri.isEmpty()) redirectUri = "io.relayroute.mobile://oauth";
    boolean usePkce = oauth.optBoolean("usePkce", true);
    String state = randomUrlSafe(24);
    String codeVerifier = randomUrlSafe(48);
    String codeChallenge = "";
    if (usePkce) {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest = md.digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
      codeChallenge = Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }
    JSONObject pending = new JSONObject();
    pending.put("providerId", providerId);
    pending.put("codeVerifier", codeVerifier);
    pending.put("redirectUri", redirectUri);
    pending.put("tokenUrl", tokenUrl);
    pending.put("clientId", clientId);
    pending.put("clientSecret", optTrimString(oauth, "clientSecret", ""));
    pending.put("usePkce", usePkce);
    pending.put("createdAt", now());
    if (oauthPending.size() > 64) {
      long cutoff = now() - 30 * 60_000L;
      Iterator<Map.Entry<String, JSONObject>> it = oauthPending.entrySet().iterator();
      while (it.hasNext()) {
        Map.Entry<String, JSONObject> e = it.next();
        if (e.getValue().optLong("createdAt", 0) < cutoff) it.remove();
      }
    }
    oauthPending.put(state, pending);

    LinkedHashMap<String, String> params = new LinkedHashMap<>();
    params.put("response_type", "code");
    params.put("client_id", clientId);
    params.put("redirect_uri", redirectUri);
    String scope = optTrimString(oauth, "scope", "");
    if (!scope.isEmpty()) params.put("scope", scope);
    params.put("state", state);
    if (usePkce) {
      params.put("code_challenge", codeChallenge);
      params.put("code_challenge_method", "S256");
    }
    JSONObject extra = oauth.optJSONObject("extraAuthParams");
    if (extra != null) {
      Iterator<String> ek = extra.keys();
      while (ek.hasNext()) {
        String rawKey = ek.next();
        if (rawKey == null) continue;
        String key = rawKey.trim();
        if (key.isEmpty() || params.containsKey(key)) continue;
        String val = optTrimString(extra, rawKey, "");
        if (!val.isEmpty()) params.put(key, val);
      }
    }
    StringBuilder sb = new StringBuilder(authorizeUrl);
    boolean hasQuery = authorizeUrl.contains("?");
    boolean endsSep = authorizeUrl.endsWith("?") || authorizeUrl.endsWith("&");
    boolean first = true;
    for (Map.Entry<String, String> e : params.entrySet()) {
      if (first) {
        if (!hasQuery) sb.append('?');
        else if (!endsSep) sb.append('&');
        first = false;
      } else {
        sb.append('&');
      }
      sb.append(URLEncoder.encode(e.getKey(), "UTF-8"));
      sb.append('=');
      sb.append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
    }
    return sb.toString();
  }

  public JSONObject oauthHandleCallback(String code, String state) throws Exception {
    if (code == null || code.trim().isEmpty()) throw new Exception("缺少授权码 code");
    if (state == null || state.trim().isEmpty()) throw new Exception("缺少 state");
    JSONObject pending = oauthPending.remove(state.trim());
    if (pending == null) throw new Exception("无效或已过期的 OAuth state");
    String providerId = pending.optString("providerId", "");
    String tokenUrl = pending.optString("tokenUrl", "");
    String redirectUri = pending.optString("redirectUri", "");
    String clientId = pending.optString("clientId", "");
    String clientSecret = pending.optString("clientSecret", "");
    boolean usePkce = pending.optBoolean("usePkce", true);
    LinkedHashMap<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "authorization_code");
    form.put("code", code);
    form.put("redirect_uri", redirectUri);
    form.put("client_id", clientId);
    if (usePkce) {
      String verifier = pending.optString("codeVerifier", "");
      if (!verifier.isEmpty()) form.put("code_verifier", verifier);
    }
    if (!clientSecret.isEmpty()) form.put("client_secret", clientSecret);
    JSONObject token = httpFormPost(tokenUrl, form, 30_000);
    String access = token.optString("access_token", "");
    if (access.isEmpty()) throw new Exception("OAuth 响应缺少 access_token");
    long expiresIn = parseLongQuiet(token.opt("expires_in"));
    JSONObject stored = new JSONObject();
    stored.put("access_token", access);
    stored.put("refresh_token", token.optString("refresh_token", ""));
    stored.put("expires_at", expiresIn > 0 ? now() + expiresIn * 1000L : 0L);
    String tokenType = token.optString("token_type", "");
    stored.put("token_type", tokenType.isEmpty() ? "Bearer" : tokenType);
    String scope = token.optString("scope", "");
    if (!scope.isEmpty()) stored.put("scope", scope);
    store.putSecret("oauth." + providerId, stored.toString());
    store.putSecret("key.oauth_" + providerId, access);
    addLog("info", "OAuth 授权成功: " + providerId);
    JSONObject result = new JSONObject();
    result.put("ok", true);
    result.put("providerId", providerId);
    result.put("expiresAt", stored.optLong("expires_at", 0L));
    return result;
  }

  public JSONObject oauthRefresh(String providerId) throws Exception {
    JSONObject p = findProvider(providerId);
    if (p == null) throw new Exception("未找到 Provider: " + providerId);
    JSONObject oauth = p.optJSONObject("oauth");
    if (oauth == null) oauth = new JSONObject();
    JSONObject old = loadOAuthToken(providerId);
    if (old == null) throw new Exception("尚未连接 OAuth 账号");
    String refresh = old.optString("refresh_token", "");
    if (refresh.isEmpty()) throw new Exception("缺少 refresh_token，请重新授权");
    String tokenUrl = optTrimString(oauth, "tokenUrl", "");
    String clientId = optTrimString(oauth, "clientId", "");
    String clientSecret = optTrimString(oauth, "clientSecret", "");
    if (tokenUrl.isEmpty() || clientId.isEmpty()) {
      throw new Exception("OAuth 配置不完整（需要 tokenUrl、clientId）");
    }
    LinkedHashMap<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "refresh_token");
    form.put("refresh_token", refresh);
    form.put("client_id", clientId);
    if (!clientSecret.isEmpty()) form.put("client_secret", clientSecret);
    String redirectUri = optTrimString(oauth, "redirectUri", "");
    if (!redirectUri.isEmpty()) form.put("redirect_uri", redirectUri);
    JSONObject token = httpFormPost(tokenUrl, form, 30_000);
    String access = token.optString("access_token", "");
    if (access.isEmpty()) throw new Exception("OAuth 刷新响应缺少 access_token");
    String newRefresh = token.optString("refresh_token", "");
    if (newRefresh.isEmpty()) newRefresh = refresh;
    long expiresIn = parseLongQuiet(token.opt("expires_in"));
    JSONObject stored = new JSONObject();
    stored.put("access_token", access);
    stored.put("refresh_token", newRefresh);
    stored.put("expires_at", expiresIn > 0 ? now() + expiresIn * 1000L : 0L);
    String tokenType = token.optString("token_type", "");
    if (tokenType.isEmpty()) tokenType = old.optString("token_type", "Bearer");
    stored.put("token_type", tokenType);
    String scope = token.optString("scope", "");
    if (scope.isEmpty()) scope = old.optString("scope", "");
    if (!scope.isEmpty()) stored.put("scope", scope);
    store.putSecret("oauth." + providerId, stored.toString());
    store.putSecret("key.oauth_" + providerId, access);
    addLog("info", "OAuth token 已刷新: " + providerId);
    JSONObject result = new JSONObject();
    result.put("ok", true);
    result.put("expiresAt", stored.optLong("expires_at", 0L));
    return result;
  }

  private String oauthAccessToken(String providerId) throws Exception {
    JSONObject token = loadOAuthToken(providerId);
    String access = token == null ? "" : token.optString("access_token", "");
    if (access.isEmpty()) {
      String fallback = store.getSecret("key.oauth_" + providerId);
      if (fallback != null) access = fallback.trim();
    }
    long expiresAt = token == null ? 0L : token.optLong("expires_at", 0L);
    if (!access.isEmpty() && (expiresAt == 0L || expiresAt > now() + 60_000L)) return access;
    String refresh = token == null ? "" : token.optString("refresh_token", "");
    if (!refresh.isEmpty()) {
      oauthRefresh(providerId);
      JSONObject refreshed = loadOAuthToken(providerId);
      String fresh = refreshed == null ? "" : refreshed.optString("access_token", "");
      if (!fresh.isEmpty()) return fresh;
    }
    if (!access.isEmpty()) return access;
    throw new Exception("OAuth access_token 不可用，请重新授权: " + providerId);
  }

  public JSONObject oauthLogout(String providerId) {
    try {
      store.removeSecret("oauth." + providerId);
      store.removeSecret("key.oauth_" + providerId);
    } catch (Exception ignored) { }
    if (providerId != null) {
      Iterator<Map.Entry<String, JSONObject>> it = oauthPending.entrySet().iterator();
      while (it.hasNext()) {
        Map.Entry<String, JSONObject> e = it.next();
        if (providerId.equals(e.getValue().optString("providerId", ""))) it.remove();
      }
    }
    JSONObject out = new JSONObject();
    try { out.put("ok", true); } catch (JSONException ignored) { }
    return out;
  }

  private JSONObject loadOAuthToken(String providerId) {
    if (providerId == null) return null;
    try {
      String raw = store.getSecret("oauth." + providerId);
      if (raw == null || raw.trim().isEmpty()) return null;
      return new JSONObject(raw);
    } catch (Exception e) {
      return null;
    }
  }

  private JSONObject httpFormPost(String url, Map<String, String> form, int timeoutMs) throws Exception {
    StringBuilder body = new StringBuilder();
    if (form != null) {
      for (Map.Entry<String, String> e : form.entrySet()) {
        if (body.length() > 0) body.append('&');
        body.append(URLEncoder.encode(e.getKey(), "UTF-8"));
        body.append('=');
        body.append(URLEncoder.encode(e.getValue() == null ? "" : e.getValue(), "UTF-8"));
      }
    }
    byte[] outBytes = body.toString().getBytes(StandardCharsets.UTF_8);
    HttpURLConnection conn = null;
    try {
      conn = openConnection(new URL(url), "");
      conn.setRequestMethod("POST");
      conn.setConnectTimeout(timeoutMs);
      conn.setReadTimeout(timeoutMs);
      conn.setInstanceFollowRedirects(false);
      conn.setDoOutput(true);
      conn.setRequestProperty("Accept", "application/json");
      conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
      conn.setRequestProperty("Accept-Encoding", "identity");
      conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
      conn.setFixedLengthStreamingMode(outBytes.length);
      OutputStream os = conn.getOutputStream();
      os.write(outBytes);
      os.flush();
      os.close();
      int status = conn.getResponseCode();
      if (status < 200 || status >= 300) {
        String err = "";
        try {
          InputStream es = conn.getErrorStream();
          if (es != null) err = readAllText(es, 128 * 1024);
        } catch (Exception ignored) { }
        throw new Exception("OAuth token 请求失败: HTTP " + status + (err.isEmpty() ? "" : " " + snippet(err, 300)));
      }
      String text = readAllText(conn.getInputStream(), 1024 * 1024);
      return new JSONObject(text);
    } finally {
      if (conn != null) {
        try { conn.disconnect(); } catch (Exception ignored) { }
      }
    }
  }

  // ------------------------------------------------------------------ lifecycle

  public void start() throws IOException {
    synchronized (lifecycleLock) {
      if (running) return;
      try {
        JSONObject fresh = readConfigFromStore(false);
        applyConfigFields(fresh);
        startLocked();
      } catch (IOException e) {
        lastError = "启动失败: " + safeMessage(e);
        addLog("error", lastError);
        throw e;
      }
    }
  }

  private void startLocked() throws IOException {
    lastError = "";
    HttpServer server = new HttpServer();
    server.bind(port);
    scheduler = Executors.newSingleThreadScheduledExecutor(namedFactory("relayroute-sched-", true));
    balancePool = Executors.newFixedThreadPool(4, namedFactory("relayroute-balance-", true));
    requestPool = Executors.newCachedThreadPool(namedFactory("relayroute-http-", true));
    httpServer = server;
    running = true;
    server.startAcceptLoop();
    rescheduleBalanceRefresh();
    addLog("info", "网关已启动: http://127.0.0.1:" + port + "/v1");
  }

  private void rescheduleBalanceRefresh() {
    ScheduledExecutorService s = scheduler;
    if (s != null && !s.isShutdown()) {
      try {
        ScheduledFuture<?> old = balanceTask;
        if (old != null) old.cancel(false);
        balanceTask = s.scheduleWithFixedDelay(() -> {
          try { refreshBalances(false); } catch (Throwable ignored) { }
        }, 0, Math.max(15, balanceRefreshSec), TimeUnit.SECONDS);
      } catch (Exception ignored) { }
    }
  }

  public void stop() {
    synchronized (lifecycleLock) {
      stopLocked();
    }
  }

  private void stopLocked() {
    if (!running && httpServer == null) return;
    running = false;
    HttpServer s = httpServer;
    httpServer = null;
    if (s != null) s.close();
    balanceTask = null;
    try { if (scheduler != null) scheduler.shutdownNow(); } catch (Exception ignored) { }
    try { if (requestPool != null) requestPool.shutdownNow(); } catch (Exception ignored) { }
    try { if (balancePool != null) balancePool.shutdownNow(); } catch (Exception ignored) { }
    scheduler = null;
    requestPool = null;
    balancePool = null;
    addLog("info", "网关已停止");
  }

  public boolean isRunning() {
    return running;
  }

  public int getPort() {
    return port;
  }

  public String getToken() {
    return token;
  }

  public void refreshBalancesNow() {
    refreshBalances(true);
  }

  public void refreshBalancesAsync() {
    Thread t = new Thread(() -> refreshBalances(true), "relayroute-balance-now");
    t.setDaemon(true);
    t.start();
  }

  /**
   * Immediately stops treating a key as cooling/exhausted. Used by the UI after
   * fixing a key or when the user wants to force the next request to retry it.
   */
  public void resetKeyState(String providerId, String keyId) {
    String keyUid = providerId + "|" + keyId;
    synchronized (stateLock) {
      keyStates.remove(keyUid);
      balances.remove(keyUid);
      List<String> remove = new ArrayList<>();
      Iterator<String> it = seatStates.keys();
      while (it.hasNext()) {
        String k = it.next();
        if (k.startsWith(keyUid + "|")) remove.add(k);
      }
      for (String k : remove) seatStates.remove(k);
      persistStateLocked();
    }
    addLog("info", "已重置线路状态: " + providerId + " · " + keyId);
  }

  // ------------------------------------------------------------------ state

  private void loadState() {
    try {
      String raw = store.loadState();
      if (raw == null || raw.trim().isEmpty()) return;
      JSONObject s = new JSONObject(raw);
      keyStates = s.optJSONObject("keys") != null ? s.optJSONObject("keys") : new JSONObject();
      seatStates = s.optJSONObject("seats") != null ? s.optJSONObject("seats") : new JSONObject();
      balances = s.optJSONObject("balances") != null ? s.optJSONObject("balances") : new JSONObject();
      stats = s.optJSONObject("stats") != null ? s.optJSONObject("stats") : new JSONObject();
      affinity = s.optJSONObject("affinity") != null ? s.optJSONObject("affinity") : new JSONObject();
    } catch (Exception ignored) {
      keyStates = new JSONObject();
      seatStates = new JSONObject();
      balances = new JSONObject();
      stats = new JSONObject();
      affinity = new JSONObject();
    }
  }

  private void persistStateLocked() {
    try {
      JSONObject s = new JSONObject();
      s.put("keys", keyStates);
      s.put("seats", seatStates);
      s.put("balances", balances);
      s.put("stats", stats);
      s.put("affinity", affinity);
      store.saveState(s.toString());
    } catch (Exception ignored) { }
  }

  private JSONObject keyStateObject(String keyUid) {
    synchronized (stateLock) {
      JSONObject o = keyStates.optJSONObject(keyUid);
      if (o == null) return new JSONObject();
      try { return new JSONObject(o.toString()); } catch (Exception e) { return new JSONObject(); }
    }
  }

  private JSONObject seatStateObject(String seatUid) {
    synchronized (stateLock) {
      JSONObject o = seatStates.optJSONObject(seatUid);
      if (o == null) return new JSONObject();
      try { return new JSONObject(o.toString()); } catch (Exception e) { return new JSONObject(); }
    }
  }

  private JSONObject balanceObject(String keyUid) {
    synchronized (stateLock) {
      JSONObject o = balances.optJSONObject(keyUid);
      if (o == null) return new JSONObject();
      try { return new JSONObject(o.toString()); } catch (Exception e) { return new JSONObject(); }
    }
  }

  private JSONObject statsObject(String seatUid) {
    synchronized (stateLock) {
      JSONObject o = stats.optJSONObject(seatUid);
      if (o == null) return new JSONObject();
      try { return new JSONObject(o.toString()); } catch (Exception e) { return new JSONObject(); }
    }
  }

  private JSONObject keyStats(String keyUid) {
    synchronized (stateLock) {
      return aggregateStatsLocked(keyUid + "|", true);
    }
  }

  private JSONObject summaryStats() {
    synchronized (stateLock) {
      return aggregateStatsLocked("", false);
    }
  }

  private JSONObject aggregateStatsLocked(String prefix, boolean prefixMatch) {
    JSONObject out = new JSONObject();
    long requests = 0, successes = 0, failures = 0, input = 0, output = 0, cached = 0, total = 0;
    double cost = 0;
    double ttftWeighted = 0;
    long ttftCount = 0;
    long lastUsed = 0;
    try {
      Iterator<String> keys = stats.keys();
      while (keys.hasNext()) {
        String k = keys.next();
        if (prefixMatch && !k.startsWith(prefix)) continue;
        JSONObject s = stats.optJSONObject(k);
        if (s == null) continue;
        requests += s.optInt("requests", 0);
        successes += s.optInt("successes", 0);
        failures += s.optInt("failures", 0);
        input += s.optLong("inputTokens", 0);
        output += s.optLong("outputTokens", 0);
        cached += s.optLong("cachedTokens", 0);
        total += s.optLong("totalTokens", 0);
        cost += s.optDouble("cost", 0);
        long succ = s.optInt("successes", 0);
        double ttft = s.optDouble("ttftMs", 0);
        if (succ > 0 && ttft > 0) { ttftWeighted += ttft * succ; ttftCount += succ; }
        lastUsed = Math.max(lastUsed, s.optLong("lastUsedAt", 0));
      }
      out.put("requests", requests);
      out.put("successes", successes);
      out.put("failures", failures);
      out.put("inputTokens", input);
      out.put("outputTokens", output);
      out.put("cachedTokens", cached);
      out.put("totalTokens", total);
      out.put("cost", cost);
      out.put("ttftMs", ttftCount > 0 ? ttftWeighted / ttftCount : 0);
      out.put("lastUsedAt", lastUsed);
    } catch (Exception ignored) { }
    return out;
  }

  private static String extractSessionKey(Map<String, String> headers, JSONObject body) {
    String[] headerNames = {"session_id", "x-session-id", "conversation_id", "x-conversation-id", "x-codex-session-id"};
    if (headers != null) {
      for (String name : headerNames) {
        String v = headers.get(name);
        if (v != null && !v.trim().isEmpty()) return trimSessionKey(v);
      }
    }
    if (body != null) {
      String[] bodyNames = {"prompt_cache_key", "conversation_id", "session_id"};
      for (String name : bodyNames) {
        String v = body.optString(name, "");
        if (!v.trim().isEmpty()) return trimSessionKey(v);
      }
    }
    return "";
  }

  private static String trimSessionKey(String raw) {
    String s = raw.trim();
    return s.length() > 200 ? s.substring(0, 200) : s;
  }

  private JSONObject getAffinity(String groupKey, String sessionKey) {
    String key = groupKey + "\u0001" + sessionKey;
    synchronized (stateLock) {
      JSONObject o = affinity.optJSONObject(key);
      if (o == null) return null;
      long expires = o.optLong("expiresAt", 0);
      if (expires > 0 && expires < now()) {
        affinity.remove(key);
        persistStateLocked();
        return null;
      }
      try { return new JSONObject(o.toString()); } catch (Exception e) { return null; }
    }
  }

  private static final class Usage {
    long inputTokens;
    long outputTokens;
    long cachedTokens;
    long totalTokens;
  }

  private static Usage extractUsage(JSONObject obj) {
    if (obj == null) return null;
    try {
      JSONObject u = obj.optJSONObject("usage");
      if (u == null) u = obj.optJSONObject("response");
      if (u != null && u != obj) {
        JSONObject nested = u.optJSONObject("usage");
        if (nested != null) u = nested;
      }
      if (u == null) u = obj;
      JSONObject geminiMeta = obj.optJSONObject("usageMetadata");
      if (geminiMeta == null && u != obj) geminiMeta = u.optJSONObject("usageMetadata");
      if (geminiMeta != null) {
        long gInput = geminiMeta.optLong("promptTokenCount", 0);
        long gOutput = geminiMeta.optLong("candidatesTokenCount", 0);
        long gTotal = geminiMeta.optLong("totalTokenCount", gInput + gOutput);
        long gCached = geminiMeta.optLong("cachedContentTokenCount", 0);
        if (gInput != 0 || gOutput != 0 || gTotal != 0) {
          Usage gUsage = new Usage();
          gUsage.inputTokens = gInput;
          gUsage.outputTokens = gOutput;
          gUsage.cachedTokens = gCached;
          gUsage.totalTokens = gTotal;
          return gUsage;
        }
      }
      long input = u.optLong("input_tokens", u.optLong("prompt_tokens", 0));
      long output = u.optLong("output_tokens", u.optLong("completion_tokens", 0));
      long total = u.optLong("total_tokens", input + output);
      long cached = 0;
      JSONObject inDetails = u.optJSONObject("input_tokens_details");
      if (inDetails != null) cached = inDetails.optLong("cached_tokens", 0);
      JSONObject promptDetails = u.optJSONObject("prompt_tokens_details");
      if (promptDetails != null) cached = Math.max(cached, promptDetails.optLong("cached_tokens", 0));
      if (input == 0 && output == 0 && total == 0) return null;
      Usage out = new Usage();
      out.inputTokens = input;
      out.outputTokens = output;
      out.cachedTokens = cached;
      out.totalTokens = total;
      return out;
    } catch (Exception e) {
      return null;
    }
  }

  private static final class StreamUsageBuffer {
    private final StringBuilder sb = new StringBuilder();
    private static final int KEEP = 256 * 1024;

    void append(String chunk) {
      if (chunk == null || chunk.isEmpty()) return;
      sb.append(chunk);
      if (sb.length() > KEEP * 2) sb.delete(0, sb.length() - KEEP);
    }

    Usage usage() {
      Usage found = null;
      String text = sb.toString();
      String[] lines = text.split("\n");
      for (String raw : lines) {
        String line = raw.trim();
        if (!line.startsWith("data:")) continue;
        String payload = line.substring(5).trim();
        if (payload.isEmpty() || payload.equals("[DONE]")) continue;
        try {
          JSONObject obj = new JSONObject(payload);
          Usage u = extractUsage(obj);
          if (u != null) found = u;
        } catch (Exception ignored) { }
      }
      return found;
    }
  }

  // ------------------------------------------------------------------ balance probing

  private void refreshBalances(boolean manual) {
    ExecutorService pool = balancePool;
    if (pool == null || pool.isShutdown()) return;
    if (!balanceRefreshRunning.compareAndSet(false, true)) {
      if (manual) addLog("info", "余额刷新正在进行");
      return;
    }
    try {
      List<JSONObject[]> jobs = new ArrayList<>();
      JSONObject cfg = config;
      JSONArray providers = cfg.optJSONArray("providers");
      if (providers != null) {
        for (int i = 0; i < providers.length(); i++) {
          JSONObject p = providers.optJSONObject(i);
          if (p == null || !p.optBoolean("enabled", true)) continue;
          if ("oauth".equalsIgnoreCase(p.optString("authMode", "apikey"))) continue;
          JSONArray keys = p.optJSONArray("keys");
          if (keys == null) continue;
          for (int k = 0; k < keys.length(); k++) {
            JSONObject key = keys.optJSONObject(k);
            if (key == null || !key.optBoolean("enabled", true)) continue;
            if (!store.hasSecret("key." + key.optString("id", ""))) continue;
            jobs.add(new JSONObject[]{p, key});
          }
        }
      }
      if (!jobs.isEmpty()) {
        final CountDownLatch latch = new CountDownLatch(jobs.size());
        for (final JSONObject[] job : jobs) {
          try {
            pool.execute(() -> {
              try {
                refreshOne(job[0], job[1]);
              } catch (Throwable ignored) {
              } finally {
                latch.countDown();
              }
            });
          } catch (Exception e) {
            latch.countDown();
          }
        }
        latch.await(30, TimeUnit.SECONDS);
      }
      lastBalanceRefreshAt = now();
      if (manual) addLog("info", "已刷新 " + jobs.size() + " 条线路的余额");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } finally {
      balanceRefreshRunning.set(false);
    }
  }

  private void refreshOne(JSONObject provider, JSONObject key) {
    String pid = provider.optString("id", "");
    String kid = key.optString("id", "");
    String keyUid = pid + "|" + kid;
    String secret = store.getSecret("key." + kid);
    JSONObject prev = balanceObject(keyUid);
    boolean hadPrev = prev.length() > 0;
    JSONObject out = prev;
    try {
      if (secret == null || secret.isEmpty()) throw new Exception("未配置 Key");
      if (provider.optString("baseUrl", "").isEmpty()) throw new Exception("未配置 Base URL");
      BalanceValue value = probeBalance(provider, secret);
      out.put("known", true);
      if (value.remaining != null) out.put("remaining", value.remaining);
      else out.remove("remaining");
      if (value.total != null) out.put("total", value.total); else out.remove("total");
      if (value.used != null) out.put("used", value.used); else out.remove("used");
      if (value.unit != null && !value.unit.isEmpty()) out.put("unit", value.unit); else out.remove("unit");
      out.put("fetchedAt", now());
      out.put("error", "");
      out.put("source", value.source);
    } catch (Exception e) {
      try {
        if (!hadPrev) out.put("known", false);
        out.put("error", safeMessage(e));
      } catch (JSONException ignored) { }
      addLog("warn", "余额查询失败: " + provider.optString("name", pid) + " · " + key.optString("name", kid) + " - " + safeMessage(e));
    }
    try { out.put("triedAt", now()); } catch (JSONException ignored) { }
    synchronized (stateLock) {
      try { balances.put(keyUid, out); } catch (JSONException ignored) { }
      persistStateLocked();
    }
  }

  private static final class BalanceValue {
    Double remaining, total, used;
    String source = "auto";
    String unit = "";
  }

  private BalanceValue probeBalance(JSONObject provider, String secret) throws Exception {
    String baseUrl = provider.optString("baseUrl", "");
    String balanceUrl = provider.optString("balanceUrl", "").trim();
    if (!balanceUrl.isEmpty()) {
      String url = balanceUrl;
      if (url.contains("{key}")) {
        url = url.replace("{key}", secret);
      }
      Object root = httpGetJson(url, secret, 10000);
      Object picked = null;
      String path = provider.optString("balancePath", "").trim();
      if (!path.isEmpty()) picked = pickPath(root, path);
      BalanceValue out = new BalanceValue();
      out.source = "custom";
      Double remaining = toDouble(picked);
      if (remaining == null) remaining = findFirstNumber(root, REMAINING_NAMES);
      if (remaining == null) remaining = asDouble(root);
      if (remaining == null) throw new Exception("余额字段未找到，请填写余额字段路径");
      out.remaining = remaining;
      String totalPath = provider.optString("balanceTotalPath", "").trim();
      if (!totalPath.isEmpty()) out.total = toDouble(pickPath(root, totalPath));
      String usedPath = provider.optString("balanceUsedPath", "").trim();
      if (!usedPath.isEmpty()) out.used = toDouble(pickPath(root, usedPath));
      if (out.total == null) out.total = findFirstNumber(root, TOTAL_NAMES);
      if (out.used == null) out.used = findFirstNumber(root, USED_NAMES);
      return out;
    }

    String lastError = "";
    // 1) OpenAI-compatible billing subscription endpoint (one-api/new-api commonly support it)
    try {
      Object sub = httpGetJson(baseUrl + "/dashboard/billing/subscription", secret, 10000);
      Double direct = findFirstNumber(sub, REMAINING_NAMES);
      Double limit = findFirstNumber(sub, LIMIT_NAMES);
      if (direct != null) {
        BalanceValue out = new BalanceValue();
        out.remaining = direct;
        out.total = limit != null ? limit : direct;
        out.unit = "usd";
        return out;
      }
      if (limit != null) {
        Double usedUsd = null;
        try {
          Object usage = httpGetJson(baseUrl + "/dashboard/billing/usage", secret, 10000);
          Double totalUsage = findFirstNumber(usage, new String[]{"total_usage", "usage"});
          Double usedDirect = findFirstNumber(usage, new String[]{"total_used", "used", "used_usd", "used_quota"});
          if (totalUsage != null) usedUsd = totalUsage / 100.0;
          else if (usedDirect != null) usedUsd = usedDirect;
        } catch (Exception e) {
          lastError = "用量查询失败: " + safeMessage(e);
        }
        if (usedUsd == null) throw new Exception(lastError.isEmpty() ? "未能读取已用额度" : lastError);
        BalanceValue out = new BalanceValue();
        out.total = limit;
        out.used = usedUsd;
        out.remaining = limit - usedUsd;
        out.unit = "usd";
        return out;
      }
      lastError = "订阅接口未返回余额字段";
    } catch (Exception e) {
      lastError = safeMessage(e);
    }

    // 2) Legacy credit grants endpoint
    try {
      Object grants = httpGetJson(baseUrl + "/dashboard/billing/credit_grants", secret, 10000);
      Double available = findFirstNumber(grants, REMAINING_NAMES);
      Double granted = findFirstNumber(grants, new String[]{"total_granted", "total_granted_usd"});
      Double used = findFirstNumber(grants, new String[]{"total_used", "used"});
      if (available != null) {
        BalanceValue out = new BalanceValue();
        out.remaining = available;
        if (granted != null) out.total = granted;
        if (used != null) out.used = used;
        out.unit = "usd";
        return out;
      }
      if (granted != null && used != null) {
        BalanceValue out = new BalanceValue();
        out.total = granted;
        out.used = used;
        out.remaining = granted - used;
        out.unit = "usd";
        return out;
      }
    } catch (Exception ignored) { }

    // 3) sub2api-shaped /v1/usage (quota, balance, rate windows or subscription)
    try {
      BalanceValue usageValue = tryUsageEndpoint(baseUrl, secret, provider.optString("proxyUrl", ""));
      if (usageValue != null) return usageValue;
    } catch (Exception e) {
      if (lastError.isEmpty()) lastError = "usage 查询失败: " + safeMessage(e);
    }

    throw new Exception(lastError.isEmpty() ? "该中转站未提供可识别的余额接口" : lastError);
  }

  private BalanceValue tryUsageEndpoint(String baseUrl, String secret, String proxyUrl) throws Exception {
    Object root = httpGetJson(baseUrl + "/usage", secret, 10000, proxyUrl);
    if (!(root instanceof JSONObject)) return null;
    JSONObject o = (JSONObject) root;
    BalanceValue out = new BalanceValue();
    out.source = "usage";

    Object balanceRaw = o.opt("balance");
    if (balanceRaw instanceof JSONObject) {
      BalanceValue b = balanceFromObject((JSONObject) balanceRaw);
      if (b != null) { b.source = "usage"; return b; }
    } else {
      Double b = toDouble(balanceRaw);
      if (b != null) {
        out.remaining = b;
        out.unit = "usd";
        return out;
      }
    }

    JSONObject quota = o.optJSONObject("quota");
    if (quota != null) {
      Double limit = toDouble(quota.opt("limit"));
      Double used = toDouble(quota.opt("used"));
      Double remaining = toDouble(quota.opt("remaining"));
      if (remaining == null && limit != null && used != null) remaining = limit - used;
      if (remaining != null) {
        out.remaining = remaining;
        out.total = limit;
        out.used = used;
        return out;
      }
    }

    double minFraction = Double.NaN;
    for (String key : new String[]{"rate_limits", "subscription"}) {
      JSONObject windows = o.optJSONObject(key);
      if (windows == null) continue;
      List<JSONObject> list = new ArrayList<>();
      collectWindowObjects(windows, list);
      for (JSONObject w : list) {
        Double limit = toDouble(w.opt("limit"));
        Double remaining = toDouble(w.opt("remaining"));
        Double used = toDouble(w.opt("used"));
        double frac = Double.NaN;
        if (limit != null && limit > 0) {
          if (remaining != null) frac = remaining / limit;
          else if (used != null) frac = 1.0 - used / limit;
        }
        if (!Double.isNaN(frac)) {
          frac = Math.max(0.0, Math.min(1.0, frac));
          minFraction = Double.isNaN(minFraction) ? frac : Math.min(minFraction, frac);
        }
      }
    }
    if (!Double.isNaN(minFraction)) {
      out.remaining = minFraction * 100.0;
      out.total = 100.0;
      out.used = (1.0 - minFraction) * 100.0;
      out.unit = "percent";
      return out;
    }
    return null;
  }

  private static BalanceValue balanceFromObject(JSONObject bal) {
    if (bal == null) return null;
    Double remaining = toDouble(bal.opt("remaining"));
    if (remaining == null) remaining = toDouble(bal.opt("balance"));
    if (remaining == null) remaining = toDouble(bal.opt("available"));
    Double total = toDouble(bal.opt("total"));
    if (total == null) total = toDouble(bal.opt("limit"));
    Double used = toDouble(bal.opt("used"));
    if (remaining == null && total != null && used != null) remaining = total - used;
    if (remaining == null) return null;
    BalanceValue out = new BalanceValue();
    out.remaining = remaining;
    out.total = total;
    out.used = used;
    out.unit = "usd";
    return out;
  }

  private static void collectWindowObjects(JSONObject obj, List<JSONObject> out) {
    if (obj == null) return;
    if (obj.has("limit") || obj.has("remaining") || obj.has("used")) {
      out.add(obj);
      return;
    }
    Iterator<String> keys = obj.keys();
    while (keys.hasNext()) {
      JSONObject child = obj.optJSONObject(keys.next());
      if (child != null) collectWindowObjects(child, out);
    }
  }

  private static final String[] REMAINING_NAMES = {
      "remaining", "total_available", "available", "balance", "remaining_usd", "balance_usd",
      "remaining_quota", "quota_remaining", "credit", "credits", "quota"
  };
  private static final String[] LIMIT_NAMES = {
      "hard_limit_usd", "system_hard_limit_usd", "total_granted", "total_quota", "limit", "total"
  };
  private static final String[] TOTAL_NAMES = {
      "hard_limit_usd", "system_hard_limit_usd", "total_granted", "total_quota", "total", "limit"
  };
  private static final String[] USED_NAMES = {
      "total_usage", "total_used", "used", "used_usd", "used_quota", "usage"
  };

  private Object httpGetJson(String url, String secret, int timeoutMs) throws Exception {
    return httpGetJson(url, secret, timeoutMs, "");
  }

  private Object httpGetJson(String url, String secret, int timeoutMs, String proxyUrl) throws Exception {
    HttpURLConnection conn = null;
    try {
      conn = openConnection(new URL(url), proxyUrl);
      conn.setRequestMethod("GET");
      conn.setConnectTimeout(Math.min(timeoutMs, 8000));
      conn.setReadTimeout(timeoutMs);
      conn.setInstanceFollowRedirects(true);
      conn.setRequestProperty("Authorization", "Bearer " + secret);
      conn.setRequestProperty("Accept", "application/json");
      conn.setRequestProperty("Accept-Encoding", "identity");
      conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
      int status = conn.getResponseCode();
      InputStream stream = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
      String body = stream == null ? "" : readAllText(stream, 512 * 1024);
      if (status < 200 || status >= 300) {
        throw new Exception("HTTP " + status + (body.isEmpty() ? "" : " " + snippet(body, 120)));
      }
      String trimmed = body.trim();
      if (trimmed.isEmpty()) throw new Exception("余额接口返回空内容");
      try {
        return new JSONTokener(trimmed).nextValue();
      } catch (Exception e) {
        try { return Double.valueOf(trimmed); } catch (Exception ignored) {
          throw new Exception("余额接口返回的不是 JSON");
        }
      }
    } finally {
      if (conn != null) conn.disconnect();
    }
  }

  private static HttpURLConnection openConnection(URL url, String proxyUrl) throws Exception {
    if (proxyUrl != null && !proxyUrl.trim().isEmpty()) {
      URL p = new URL(proxyUrl.trim());
      String scheme = p.getProtocol().toLowerCase(Locale.ROOT);
      Proxy.Type type;
      if (scheme.equals("socks") || scheme.equals("socks5")) type = Proxy.Type.SOCKS;
      else if (scheme.equals("http") || scheme.equals("https")) type = Proxy.Type.HTTP;
      else throw new Exception("代理地址需要 http:// 或 socks5://");
      int proxyPort = p.getPort() > 0 ? p.getPort() : (type == Proxy.Type.SOCKS ? 1080 : 8080);
      Proxy proxy = new Proxy(type, new InetSocketAddress(p.getHost(), proxyPort));
      return (HttpURLConnection) url.openConnection(proxy);
    }
    return (HttpURLConnection) url.openConnection();
  }

  private static Object pickPath(Object root, String path) {
    if (root == null || path == null || path.trim().isEmpty()) return null;
    Object current = root;
    String[] parts = path.replace("[", ".").replace("]", "").split("\\.");
    for (String raw : parts) {
      String part = raw.trim();
      if (part.isEmpty()) continue;
      if (current instanceof JSONObject) {
        JSONObject obj = (JSONObject) current;
        if (!obj.has(part)) return null;
        current = obj.opt(part);
      } else if (current instanceof JSONArray) {
        JSONArray arr = (JSONArray) current;
        try {
          int idx = Integer.parseInt(part);
          if (idx < 0 || idx >= arr.length()) return null;
          current = arr.opt(idx);
        } catch (Exception e) {
          return null;
        }
      } else {
        return null;
      }
      if (current == null || current == JSONObject.NULL) return null;
    }
    return current;
  }

  private static Double findFirstNumber(Object root, String[] names) {
    if (root == null) return null;
    for (String name : names) {
      Object found = findKey(root, name);
      Double d = toDouble(found);
      if (d != null) return d;
    }
    return null;
  }

  private static Object findKey(Object root, String key) {
    Deque<Object> queue = new ArrayDeque<>();
    queue.add(root);
    while (!queue.isEmpty()) {
      Object cur = queue.removeFirst();
      if (cur instanceof JSONObject) {
        JSONObject obj = (JSONObject) cur;
        if (obj.has(key)) {
          Object v = obj.opt(key);
          if (v != null && v != JSONObject.NULL) return v;
        }
        Iterator<String> it = obj.keys();
        while (it.hasNext()) {
          Object v = obj.opt(it.next());
          if (v instanceof JSONObject || v instanceof JSONArray) queue.addLast(v);
        }
      } else if (cur instanceof JSONArray) {
        JSONArray arr = (JSONArray) cur;
        for (int i = 0; i < arr.length(); i++) {
          Object v = arr.opt(i);
          if (v instanceof JSONObject || v instanceof JSONArray) queue.addLast(v);
        }
      }
    }
    return null;
  }

  private static Double toDouble(Object value) {
    if (value == null || value == JSONObject.NULL || value instanceof Boolean) return null;
    if (value instanceof Number) return ((Number) value).doubleValue();
    if (value instanceof String) {
      String s = ((String) value).trim().replace(",", "");
      try { return Double.parseDouble(s); } catch (Exception ignored) { }
      java.util.regex.Matcher m = java.util.regex.Pattern.compile("-?\\d+(?:\\.\\d+)?").matcher(s);
      if (m.find()) {
        try { return Double.parseDouble(m.group()); } catch (Exception ignored) { }
      }
    }
    return null;
  }

  private static Double asDouble(Object value) {
    return toDouble(value);
  }

  // ------------------------------------------------------------------ groups and ranking

  private static final class SeatDef {
    final String providerId;
    final String modelId;
    SeatDef(String providerId, String modelId) { this.providerId = providerId; this.modelId = modelId; }
  }

  private static final class GroupDef {
    String id = "";
    String name = "";
    String routeKey = "";
    String modelId = "";
    boolean auto = false;
    String routing = "smart";
    String stays = "off";
    JSONObject weights = new JSONObject();
    JSONObject intent = new JSONObject();
    final List<SeatDef> members = new ArrayList<>();
  }

  private static final class Seat {
    String providerId = "";
    String providerName = "";
    String baseUrl = "";
    String keyId = "";
    String keyName = "";
    String modelId = "";
    String groupRouteKey = "";
    String proxyUrl = "";
    String memberKey = "";
    int weight = 1;
    String sessionKey = "";
    String stays = "off";
    int priority = 0;
  }

  private static final class RankedSeat {
    Seat seat;
    boolean eligible;
    int balanceRank; // 0 known positive, 1 unknown, 2 known exhausted
    double remaining = Double.NaN;
    double balanceFraction = Double.NaN;
    long recoverAt = 0L;
    String reason = "";
    JSONObject info = new JSONObject();
  }

  private List<GroupDef> buildGroups() {
    List<GroupDef> result = new ArrayList<>();
    JSONObject cfg = config;
    JSONArray providers = cfg.optJSONArray("providers");

    // Manual groups first so a manual name can intentionally override a model id.
    JSONArray groups = cfg.optJSONArray("groups");
    if (groups != null) {
      for (int i = 0; i < groups.length(); i++) {
        JSONObject g = groups.optJSONObject(i);
        if (g == null || !g.optBoolean("enabled", true)) continue;
        String name = g.optString("name", "").trim();
        if (name.isEmpty()) continue;
        GroupDef def = new GroupDef();
        def.id = g.optString("id", "");
        def.name = name;
        def.routeKey = "group/" + name;
        def.auto = false;
        def.routing = normalizeRouting(g.optString("routing", "smart"));
        def.stays = normalizeStays(g.optString("stays", "off"));
        def.weights = normalizeWeights(g.optJSONObject("weights"));
        def.intent = normalizeIntent(g.optJSONObject("intent"));
        JSONArray members = g.optJSONArray("members");
        if (members != null) {
          for (int m = 0; m < members.length(); m++) {
            JSONObject mo = members.optJSONObject(m);
            if (mo == null) continue;
            String pid = mo.optString("providerId", "");
            String mid = mo.optString("modelId", "");
            if (!pid.isEmpty() && !mid.isEmpty()) def.members.add(new SeatDef(pid, mid));
          }
        }
        result.add(def);
      }
    }

    LinkedHashMap<String, GroupDef> autoMap = new LinkedHashMap<>();
    if (providers != null) {
      for (int i = 0; i < providers.length(); i++) {
        JSONObject p = providers.optJSONObject(i);
        if (p == null || !p.optBoolean("enabled", true)) continue;
        String pid = p.optString("id", "");
        JSONArray models = p.optJSONArray("models");
        if (models == null) continue;
        for (int m = 0; m < models.length(); m++) {
          JSONObject mo = models.optJSONObject(m);
          if (mo == null) continue;
          String mid = mo.optString("id", "").trim();
          if (mid.isEmpty()) continue;
          String lower = mid.toLowerCase(Locale.ROOT);
          GroupDef def = autoMap.get(lower);
          if (def == null) {
            def = new GroupDef();
            def.id = "auto:" + lower;
            def.modelId = mid;
            def.routeKey = mid;
            def.name = mo.optString("label", mid);
            def.auto = true;
            autoMap.put(lower, def);
          }
          def.members.add(new SeatDef(pid, mid));
        }
      }
    }
    JSONObject autoSettings = cfg.optJSONObject("autoSettings");
    if (autoSettings != null) {
      for (Map.Entry<String, GroupDef> entry : autoMap.entrySet()) {
        GroupDef def = entry.getValue();
        JSONObject ov = autoSettings.optJSONObject(entry.getKey());
        if (ov == null) ov = autoSettings.optJSONObject(def.routeKey);
        if (ov == null) continue;
        def.routing = normalizeRouting(ov.optString("routing", "smart"));
        def.stays = normalizeStays(ov.optString("stays", "off"));
        def.weights = normalizeWeights(ov.optJSONObject("weights"));
        def.intent = normalizeIntent(ov.optJSONObject("intent"));
      }
    }
    result.addAll(autoMap.values());
    return result;
  }

  private GroupDef resolveGroup(String requested) {
    if (requested == null) return null;
    String req = requested.trim();
    if (req.isEmpty()) return null;
    List<GroupDef> groups = buildGroups();
    for (GroupDef g : groups) {
      if (!g.auto && g.name.equalsIgnoreCase(req)) return g;
    }
    for (GroupDef g : groups) {
      if (!g.auto && g.routeKey.equalsIgnoreCase(req)) return g;
    }
    String lower = req.toLowerCase(Locale.ROOT);
    for (GroupDef g : groups) {
      if (g.auto && g.modelId.toLowerCase(Locale.ROOT).equals(lower)) return g;
    }
    return null;
  }

  private JSONObject findProvider(String providerId) {
    JSONArray providers = config.optJSONArray("providers");
    if (providers == null) return null;
    for (int i = 0; i < providers.length(); i++) {
      JSONObject p = providers.optJSONObject(i);
      if (p != null && providerId.equals(p.optString("id", ""))) return p;
    }
    return null;
  }

  private List<Seat> seatsForGroup(GroupDef group) {
    List<Seat> seats = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    int priority = 0;
    for (SeatDef member : group.members) {
      JSONObject p = findProvider(member.providerId);
      if (p == null || !p.optBoolean("enabled", true)) continue;
      String pid = p.optString("id", "");
        String pname = p.optString("name", "");
        String baseUrl = p.optString("baseUrl", "");
        String proxyUrl = p.optString("proxyUrl", "");
        String memberKey = member.providerId + "|" + member.modelId;
        int weight = Math.max(1, Math.min(1000, group.weights.optInt(memberKey, 1)));
      if ("oauth".equalsIgnoreCase(p.optString("authMode", "apikey"))) {
        boolean hasToken = store.hasSecret("oauth." + pid) || store.hasSecret("key.oauth_" + pid);
        if (!hasToken) continue;
        String oauthKid = "oauth_" + pid;
        String dedupe = pid + "\u0001" + oauthKid + "\u0001" + member.modelId.toLowerCase(Locale.ROOT);
        if (!seen.add(dedupe)) continue;
        Seat seat = new Seat();
        seat.providerId = pid;
        seat.providerName = pname;
        seat.baseUrl = baseUrl;
        seat.keyId = oauthKid;
        seat.keyName = "OAuth 账号";
        seat.modelId = member.modelId;
        seat.groupRouteKey = group.routeKey;
        seat.proxyUrl = proxyUrl;
        seat.memberKey = memberKey;
        seat.weight = weight;
        seat.priority = priority++;
        seats.add(seat);
        continue;
      }
      JSONArray keys = p.optJSONArray("keys");
      if (keys == null) continue;
      for (int k = 0; k < keys.length(); k++) {
        JSONObject key = keys.optJSONObject(k);
        if (key == null || !key.optBoolean("enabled", true)) continue;
        String kid = key.optString("id", "");
        String dedupe = pid + "\u0001" + kid + "\u0001" + member.modelId.toLowerCase(Locale.ROOT);
        if (!seen.add(dedupe)) continue;
        Seat seat = new Seat();
        seat.providerId = pid;
        seat.providerName = pname;
        seat.baseUrl = baseUrl;
        seat.keyId = kid;
        seat.keyName = key.optString("name", "");
        seat.modelId = member.modelId;
        seat.groupRouteKey = group.routeKey;
        seat.proxyUrl = proxyUrl;
        seat.memberKey = memberKey;
        seat.weight = weight;
        seat.priority = priority++;
        seats.add(seat);
      }
    }
    return seats;
  }

  private boolean seatHasSecret(Seat seat) {
    if (seat == null) return false;
    if (seat.keyId != null && seat.keyId.startsWith("oauth_")) {
      return store.hasSecret("oauth." + seat.providerId) || store.hasSecret("key." + seat.keyId);
    }
    return store.hasSecret("key." + seat.keyId);
  }

  private String secretForSeat(Seat seat) {
    if (seat == null) return "";
    if (seat.keyId != null && seat.keyId.startsWith("oauth_")) {
      try {
        String token = oauthAccessToken(seat.providerId);
        return token == null ? "" : token;
      } catch (Exception e) {
        addLog("warn", "OAuth token 获取失败: " + seat.providerId + " - " + safeMessage(e));
        return "";
      }
    }
    String secret = store.getSecret("key." + seat.keyId);
    return secret == null ? "" : secret;
  }

  private String seatUid(Seat seat) {
    return seat.providerId + "|" + seat.keyId + "|" + seat.modelId.toLowerCase(Locale.ROOT);
  }

  private RankedSeat rankSeat(Seat seat) {
    long now = now();
    String keyUid = seat.providerId + "|" + seat.keyId;
    JSONObject keyState = keyStateObject(keyUid);
    JSONObject seatState = seatStateObject(seatUid(seat));
    JSONObject balance = balanceObject(keyUid);
    boolean hasKey = seatHasSecret(seat);
    long keyCool = keyState.optLong("cooldownUntil", 0);
    long seatCool = seatState.optLong("cooldownUntil", 0);
    long coolUntil = Math.max(keyCool, seatCool);
    boolean cooling = coolUntil > now;
    boolean balanceKnown = balance.optBoolean("known", false) &&
        now - balance.optLong("fetchedAt", 0) <= BALANCE_MAX_AGE_MS;
    double remaining = Double.NaN;
    double total = Double.NaN;
    double fraction = Double.NaN;
    if (balance.has("remaining") && !balance.isNull("remaining")) {
      try { remaining = balance.getDouble("remaining"); } catch (Exception ignored) { }
    }
    if (balance.has("total") && !balance.isNull("total")) {
      try { total = balance.getDouble("total"); } catch (Exception ignored) { }
    }
    if (!Double.isNaN(remaining) && !Double.isNaN(total) && total > 0) {
      fraction = Math.max(0.0, Math.min(1.0, remaining / total));
    }
    boolean exhausted = balanceKnown && ((!Double.isNaN(remaining) && remaining <= BALANCE_EPSILON) ||
        (!Double.isNaN(fraction) && fraction <= 0.0));
    boolean eligible = hasKey && !cooling && !exhausted;
    int balanceRank;
    if (exhausted) balanceRank = 2;
    else if (balanceKnown && !Double.isNaN(remaining)) balanceRank = 0;
    else balanceRank = 1;
    String reason = "";
    if (!hasKey) reason = "未配置 API Key";
    else if (exhausted) reason = "余额不足";
    else if (cooling) {
      reason = keyState.optLong("cooldownUntil", 0) >= seatState.optLong("cooldownUntil", 0)
          ? keyState.optString("reason", "冷却中") : seatState.optString("reason", "冷却中");
    }
    RankedSeat r = new RankedSeat();
    r.seat = seat;
    r.eligible = eligible;
    r.balanceRank = balanceRank;
    r.remaining = remaining;
    r.balanceFraction = fraction;
    r.recoverAt = exhausted ? Long.MAX_VALUE : (cooling ? coolUntil : 0L);
    r.reason = reason;
    try {
      JSONObject info = new JSONObject();
      info.put("providerId", seat.providerId);
      info.put("providerName", seat.providerName);
      info.put("keyId", seat.keyId);
      info.put("keyName", seat.keyName);
      info.put("modelId", seat.modelId);
      info.put("eligible", eligible);
      info.put("hasKey", hasKey);
      info.put("balanceKnown", balanceKnown);
      if (!Double.isNaN(remaining)) info.put("remaining", remaining); else info.put("remaining", JSONObject.NULL);
      if (!Double.isNaN(total)) info.put("total", total); else info.put("total", JSONObject.NULL);
      if (!Double.isNaN(fraction)) info.put("balanceFraction", fraction); else info.put("balanceFraction", JSONObject.NULL);
      info.put("balanceUnit", balance.optString("unit", ""));
      info.put("balanceError", balance.optString("error", ""));
      info.put("balanceFetchedAt", balance.optLong("fetchedAt", 0));
      info.put("cooldownUntil", cooling ? coolUntil : 0);
      info.put("reason", reason);
      info.put("priority", seat.priority);
      info.put("weight", seat.weight);
      JSONObject st = statsObject(seatUid(seat));
      info.put("requests", st.optInt("requests", 0));
      info.put("successes", st.optInt("successes", 0));
      info.put("failures", st.optInt("failures", 0));
      info.put("inputTokens", st.optLong("inputTokens", 0));
      info.put("outputTokens", st.optLong("outputTokens", 0));
      info.put("cachedTokens", st.optLong("cachedTokens", 0));
      info.put("ttftMs", st.optDouble("ttftMs", 0));
      info.put("lastLatencyMs", st.optLong("lastLatencyMs", 0));
      info.put("cost", st.optDouble("cost", 0));
      r.info = info;
    } catch (JSONException ignored) { }
    return r;
  }

  private List<RankedSeat> rankGroup(GroupDef group, boolean forRequest) {
    List<RankedSeat> all = new ArrayList<>();
    for (Seat seat : seatsForGroup(group)) all.add(rankSeat(seat));
    List<RankedSeat> eligible = new ArrayList<>();
    List<RankedSeat> blocked = new ArrayList<>();
    for (RankedSeat r : all) {
      if (r.eligible) eligible.add(r); else blocked.add(r);
    }
    Collections.sort(blocked, new Comparator<RankedSeat>() {
      @Override
      public int compare(RankedSeat a, RankedSeat b) {
        int c = Long.compare(a.recoverAt, b.recoverAt);
        if (c != 0) return c;
        return Integer.compare(a.seat.priority, b.seat.priority);
      }
    });
    final String routing = normalizeRouting(group.routing);
    Collections.sort(eligible, new Comparator<RankedSeat>() {
      @Override
      public int compare(RankedSeat a, RankedSeat b) {
        int c;
        if (routing.equals("order")) {
          return Integer.compare(a.seat.priority, b.seat.priority);
        } else if (routing.equals("usage")) {
          JSONObject sa = statsObject(seatUid(a.seat));
          JSONObject sb = statsObject(seatUid(b.seat));
          long ua = usageScore(sa);
          long ub = usageScore(sb);
          c = Long.compare(ua, ub);
          if (c != 0) return c;
          return Integer.compare(a.seat.priority, b.seat.priority);
        } else if (routing.equals("fast")) {
          JSONObject sta = statsObject(seatUid(a.seat));
          JSONObject stb = statsObject(seatUid(b.seat));
          double ta = ttftOf(a);
          double tb = ttftOf(b);
          boolean ua = sta.optInt("successes", 0) == 0 || !(ta > 0);
          boolean ub = stb.optInt("successes", 0) == 0 || !(tb > 0);
          if (ua != ub) return ua ? -1 : 1;
          if (ua) return Integer.compare(a.seat.priority, b.seat.priority);
          c = Double.compare(ta, tb);
          if (c != 0) return c;
          return Integer.compare(a.seat.priority, b.seat.priority);
        } else {
          // smart (balance-aware) is also the base ordering for rotate/weight.
          c = Integer.compare(a.balanceRank, b.balanceRank);
          if (c != 0) return c;
          if (a.balanceRank == 0) {
            boolean fa = !Double.isNaN(a.balanceFraction);
            boolean fb = !Double.isNaN(b.balanceFraction);
            if (fa && fb) {
              c = Double.compare(b.balanceFraction, a.balanceFraction);
              if (c != 0) return c;
            }
            if (!Double.isNaN(a.remaining) && !Double.isNaN(b.remaining)) {
              c = Double.compare(b.remaining, a.remaining);
              if (c != 0) return c;
            }
          }
          return Integer.compare(a.seat.priority, b.seat.priority);
        }
      }
    });

    if (routing.equals("rotate") && eligible.size() > 1) {
      int counter = rotationCounters.containsKey(group.routeKey) ? rotationCounters.get(group.routeKey) : 0;
      int start = Math.floorMod(counter, eligible.size());
      Collections.rotate(eligible, -start);
      if (forRequest) rotationCounters.put(group.routeKey, counter + 1);
    } else if (routing.equals("weight") && eligible.size() > 1) {
      eligible = weightedOrder(group, eligible, forRequest);
    }
    List<RankedSeat> result = new ArrayList<>(eligible);
    result.addAll(blocked);
    return result;
  }

  private static long usageScore(JSONObject st) {
    long tokens = st.optLong("inputTokens", 0) + st.optLong("outputTokens", 0);
    return tokens > 0 ? tokens : st.optLong("requests", 0);
  }

  private static double ttftOf(RankedSeat r) {
    return r.info.optDouble("ttftMs", 0);
  }

  private List<RankedSeat> weightedOrder(GroupDef group, List<RankedSeat> eligible, boolean persist) {
    ConcurrentHashMap<String, Double> real = weightCounters.computeIfAbsent(group.routeKey,
        k -> new ConcurrentHashMap<String, Double>());
    Map<String, Double> cur = new ConcurrentHashMap<>();
    cur.putAll(real);
    double totalWeight = 0;
    for (RankedSeat r : eligible) totalWeight += Math.max(1, r.seat.weight);
    for (RankedSeat r : eligible) {
      String uid = seatUid(r.seat);
      double value = (cur.containsKey(uid) ? cur.get(uid) : 0.0) + Math.max(1, r.seat.weight);
      cur.put(uid, value);
    }
    RankedSeat best = null;
    double bestValue = -Double.MAX_VALUE;
    for (RankedSeat r : eligible) {
      double v = cur.containsKey(seatUid(r.seat)) ? cur.get(seatUid(r.seat)) : 0.0;
      if (best == null || v > bestValue || (v == bestValue && r.seat.priority < best.seat.priority)) {
        best = r;
        bestValue = v;
      }
    }
    List<RankedSeat> ordered = new ArrayList<>();
    if (best == null) return ordered;
    String bestUid = seatUid(best.seat);
    cur.put(bestUid, bestValue - totalWeight);
    ordered.add(best);
    final Map<String, Double> snapshot = cur;
    List<RankedSeat> rest = new ArrayList<>(eligible);
    rest.remove(best);
    Collections.sort(rest, new Comparator<RankedSeat>() {
      @Override
      public int compare(RankedSeat a, RankedSeat b) {
        double va = snapshot.containsKey(seatUid(a.seat)) ? snapshot.get(seatUid(a.seat)) : 0.0;
        double vb = snapshot.containsKey(seatUid(b.seat)) ? snapshot.get(seatUid(b.seat)) : 0.0;
        int c = Double.compare(vb, va);
        if (c != 0) return c;
        return Integer.compare(a.seat.priority, b.seat.priority);
      }
    });
    ordered.addAll(rest);
    if (persist) {
      for (Map.Entry<String, Double> e : snapshot.entrySet()) real.put(e.getKey(), e.getValue());
    }
    return ordered;
  }

  // ------------------------------------------------------------------ status / models

  public JSONObject status() {
    JSONObject out = new JSONObject();
    try {
      out.put("running", running);
      out.put("port", port);
      out.put("host", bindAddress);
      out.put("bind", bindAddress);
      out.put("networkMode", networkMode);
      out.put("publicUrl", publicUrl);
      out.put("url", "http://127.0.0.1:" + port + "/v1");
      out.put("externalUrl", publicUrl.isEmpty() ? "" : (publicUrl.replaceAll("/+$", "") + "/v1"));
      out.put("mcpUrl", "http://127.0.0.1:" + port + "/mcp");
      out.put("token", token);
      out.put("lastError", lastError);
      out.put("balanceRefreshSec", balanceRefreshSec);
      out.put("lastBalanceRefreshAt", lastBalanceRefreshAt);

      JSONArray provsOut = new JSONArray();
      JSONArray providers = config.optJSONArray("providers");
      if (providers != null) {
        for (int i = 0; i < providers.length(); i++) {
          JSONObject p = providers.optJSONObject(i);
          if (p == null) continue;
          JSONObject po = new JSONObject();
          po.put("id", p.optString("id", ""));
          po.put("name", p.optString("name", ""));
          po.put("baseUrl", p.optString("baseUrl", ""));
          po.put("enabled", p.optBoolean("enabled", true));
          po.put("balanceUrl", p.optString("balanceUrl", ""));
          po.put("balancePath", p.optString("balancePath", ""));
          po.put("proxyUrl", p.optString("proxyUrl", ""));
          String authMode = p.optString("authMode", "apikey");
          po.put("authMode", authMode);
          JSONObject oauthCfg = p.optJSONObject("oauth");
          JSONObject oauthStatus = new JSONObject();
          boolean oauthConfigured = oauthCfg != null &&
              !optTrimString(oauthCfg, "authorizeUrl", "").isEmpty() &&
              !optTrimString(oauthCfg, "tokenUrl", "").isEmpty() &&
              !optTrimString(oauthCfg, "clientId", "").isEmpty();
          JSONObject oauthToken = loadOAuthToken(p.optString("id", ""));
          oauthStatus.put("configured", oauthConfigured);
          oauthStatus.put("connected", oauthToken != null);
          oauthStatus.put("expiresAt", oauthToken == null ? 0L : oauthToken.optLong("expires_at", 0L));
          oauthStatus.put("hasRefresh", oauthToken != null && !oauthToken.optString("refresh_token", "").isEmpty());
          oauthStatus.put("authMode", authMode);
          po.put("oauth", oauthStatus);
          po.put("models", p.optJSONArray("models") != null ? p.optJSONArray("models") : new JSONArray());
          JSONArray keysOut = new JSONArray();
          JSONArray keys = p.optJSONArray("keys");
          if (keys != null) {
            for (int k = 0; k < keys.length(); k++) {
              JSONObject key = keys.optJSONObject(k);
              if (key == null) continue;
              String kid = key.optString("id", "");
              String keyUid = p.optString("id", "") + "|" + kid;
              JSONObject ko = new JSONObject();
              ko.put("id", kid);
              ko.put("name", key.optString("name", ""));
              ko.put("enabled", key.optBoolean("enabled", true));
              ko.put("hasKey", store.hasSecret("key." + kid));
              ko.put("balance", balanceObject(keyUid));
              ko.put("state", keyStateObject(keyUid));
              ko.put("stats", keyStats(keyUid));
              keysOut.put(ko);
            }
          }
          po.put("keys", keysOut);
          provsOut.put(po);
        }
      }
      out.put("providers", provsOut);
      JSONArray gatewayKeysOut = new JSONArray();
      JSONArray gatewayKeys = config.optJSONArray("gatewayKeys");
      if (gatewayKeys != null) {
        for (int i = 0; i < gatewayKeys.length(); i++) {
          JSONObject g = gatewayKeys.optJSONObject(i);
          if (g == null) continue;
          JSONObject go = new JSONObject();
          go.put("id", g.optString("id", ""));
          go.put("name", g.optString("name", ""));
          go.put("enabled", g.optBoolean("enabled", true));
          go.put("hasKey", store.hasSecret("gateway." + g.optString("id", "")));
          gatewayKeysOut.put(go);
        }
      }
      out.put("gatewayKeys", gatewayKeysOut);
      JSONObject github = config.optJSONObject("github");
      out.put("github", github != null ? github : new JSONObject());
      JSONObject pricing = config.optJSONObject("pricing");
      out.put("pricing", pricing != null ? pricing : new JSONObject());
      JSONObject tools = config.optJSONObject("tools");
      out.put("tools", tools != null ? tools : new JSONObject());

      JSONArray groupsOut = new JSONArray();
      for (GroupDef g : buildGroups()) {
        JSONObject go = new JSONObject();
        go.put("id", g.id);
        go.put("name", g.name);
        go.put("routeKey", g.routeKey);
        go.put("auto", g.auto);
        go.put("modelId", g.modelId);
        go.put("routing", g.routing);
        go.put("stays", g.stays);
        go.put("weights", g.weights);
        go.put("intent", g.intent != null ? g.intent : new JSONObject());
        List<RankedSeat> ranked = rankGroup(g, false);
        JSONArray membersOut = new JSONArray();
        int eligible = 0;
        for (RankedSeat r : ranked) {
          if (r.eligible) eligible++;
          membersOut.put(r.info);
        }
        go.put("members", membersOut);
        go.put("eligibleCount", eligible);
        groupsOut.put(go);
      }
      out.put("groups", groupsOut);
      out.put("summary", summaryStats());

      JSONArray logsOut = new JSONArray();
      synchronized (logLines) {
        for (JSONObject l : logLines) logsOut.put(l);
      }
      out.put("logs", logsOut);
    } catch (Exception ignored) { }
    return out;
  }

  private JSONObject listModelsJson() {
    JSONObject out = new JSONObject();
    try {
      JSONArray data = new JSONArray();
      Set<String> seen = new HashSet<>();
      long created = now() / 1000;
      for (GroupDef g : buildGroups()) {
        if (g.routeKey.isEmpty()) continue;
        String key = g.routeKey.toLowerCase(Locale.ROOT);
        if (!seen.add(key)) continue;
        // Skip groups that have no configured enabled provider/key right now.
        if (seatsForGroup(g).isEmpty()) continue;
        JSONObject mo = new JSONObject();
        mo.put("id", g.routeKey);
        mo.put("object", "model");
        mo.put("created", created);
        mo.put("owned_by", "relayroute");
        data.put(mo);
      }
      out.put("object", "list");
      out.put("data", data);
    } catch (Exception ignored) { }
    return out;
  }

  // ------------------------------------------------------------------ failure bookkeeping

  private static final class Failure {
    int status;
    String body = "";
    String contentType = "application/json; charset=utf-8";
    String reason = "";
    boolean retryable = true;
    long retryAfterMs = 0L;
  }

  private boolean isRetryableStatus(int status, String bodyLower) {
    if (status == 0) return true;
    if (status == 400 || status == 413 || status == 422) {
      return isQuotaText(bodyLower) || isRateLimitText(bodyLower) || looksLikeModelProblem(bodyLower);
    }
    return status == 401 || status == 402 || status == 403 || status == 404 || status == 408 ||
        status == 409 || status == 425 || status == 429 || status >= 500;
  }

  private static boolean looksLikeModelProblem(String low) {
    return (low.contains("model") && (low.contains("not found") || low.contains("not exist") ||
        low.contains("unsupported") || low.contains("does not exist"))) ||
        low.contains("模型不存在") || low.contains("不支持该模型") || low.contains("无该模型");
  }

  private static boolean isQuotaText(String low) {
    return low.contains("insufficient") || low.contains("quota") || low.contains("credit") ||
        low.contains("balance") || low.contains("余额") || low.contains("额度") ||
        low.contains("欠费") || low.contains("billing") || low.contains("exhausted");
  }

  private static boolean isRateLimitText(String low) {
    return low.contains("rate limit") || low.contains("rate_limit") || low.contains("too many") ||
        low.contains("限流") || low.contains("频繁") || low.contains("速率") || low.contains("429");
  }

  private Failure classify(int status, String body, Map<String, String> headers) {
    Failure f = new Failure();
    f.status = status;
    f.body = body == null ? "" : body;
    String low = f.body.toLowerCase(Locale.ROOT);
    f.reason = snippet(f.body, 240);
    if (f.reason.isEmpty() && status != 0) f.reason = "HTTP " + status;
    if (status == 0) f.reason = "连接失败";
    f.retryable = isRetryableStatus(status, low);
    if (status == 429) {
      f.retryAfterMs = parseRetryAfter(headers, f.body);
      if (f.retryAfterMs <= 0) f.retryAfterMs = 60_000L;
    } else if (status == 402 || isQuotaText(low)) {
      f.retryAfterMs = parseRetryAfter(headers, f.body);
    }
    return f;
  }

  private Failure failureFromThrowable(Throwable e) {
    Failure f = new Failure();
    f.status = 0;
    f.reason = safeMessage(e);
    f.body = f.reason;
    f.retryable = true;
    return f;
  }

  private void recordFailure(Seat seat, Failure failure, boolean partial) {
    long now = now();
    String keyUid = seat.providerId + "|" + seat.keyId;
    String seatUid = seatUid(seat);
    String low = failure.body == null ? "" : failure.body.toLowerCase(Locale.ROOT);
    int status = failure.status;
    boolean quota = status == 402 || isQuotaText(low);
    boolean rate = status == 429 || (isRateLimitText(low) && status >= 400);
    long cooldown;
    boolean keyLevel = false;
    String reason;

    if (status == 401) {
      cooldown = 10 * 60_000L; keyLevel = true; reason = "401 Key 无效或未授权";
    } else if (quota) {
      cooldown = Math.max(30_000L, Math.min(15 * 60_000L, failure.retryAfterMs > 0 ? failure.retryAfterMs : 60_000L));
      keyLevel = true; reason = status + " 余额/额度不足";
    } else if (rate) {
      cooldown = Math.max(3_000L, Math.min(30 * 60_000L, failure.retryAfterMs > 0 ? failure.retryAfterMs : 60_000L));
      keyLevel = true; reason = "429 限流冷却";
    } else if (status == 403) {
      cooldown = 3 * 60_000L; keyLevel = true; reason = "403 禁止访问";
    } else if (status == 404) {
      cooldown = 10 * 60_000L; reason = "404 模型/接口不存在";
    } else if (status == 408 || status == 409 || status == 425) {
      cooldown = 15_000L; reason = status + " 临时失败";
    } else if (partial) {
      cooldown = 15_000L; reason = "流中断";
    } else if (status == 0) {
      cooldown = 15_000L; reason = "连接失败";
    } else if (status >= 500) {
      cooldown = 30_000L; reason = status + " 上游错误";
    } else {
      cooldown = 0L; reason = failure.reason;
    }

    synchronized (stateLock) {
      try {
        JSONObject ks = keyStates.optJSONObject(keyUid);
        if (ks == null) ks = new JSONObject();
        JSONObject ss = seatStates.optJSONObject(seatUid);
        if (ss == null) ss = new JSONObject();
        int failCount = Math.max(ks.optInt("failCount", 0), ss.optInt("failCount", 0)) + 1;
        if (keyLevel) {
          long base = cooldown;
          if (status >= 500 || status == 0) base = Math.min(5 * 60_000L, cooldown * (1L << Math.min(4, failCount - 1)));
          ks.put("cooldownUntil", now + base);
          ks.put("reason", reason);
          ks.put("lastStatus", status);
          ks.put("lastError", snippet(failure.body, 300));
          ks.put("lastFailureAt", now);
          ks.put("failCount", failCount);
          keyStates.put(keyUid, ks);
        } else if (cooldown > 0) {
          long base = cooldown;
          if (status >= 500 || status == 0 || partial) {
            base = Math.min(5 * 60_000L, cooldown * (1L << Math.min(4, failCount - 1)));
          }
          ss.put("cooldownUntil", now + base);
          ss.put("reason", reason);
          ss.put("lastStatus", status);
          ss.put("lastError", snippet(failure.body, 300));
          ss.put("lastFailureAt", now);
          ss.put("failCount", failCount);
          seatStates.put(seatUid, ss);
        }
        if (quota) {
          JSONObject bal = balances.optJSONObject(keyUid);
          if (bal == null) bal = new JSONObject();
          bal.put("known", true);
          bal.put("remaining", 0.0);
          bal.put("fetchedAt", now);
          bal.put("error", "上游返回余额不足");
          bal.put("triedAt", now);
          balances.put(keyUid, bal);
        }
        JSONObject st = stats.optJSONObject(seatUid);
        if (st == null) st = new JSONObject();
        st.put("requests", st.optInt("requests", 0) + 1);
        st.put("failures", st.optInt("failures", 0) + 1);
        st.put("lastFailureAt", now);
        st.put("lastStatus", status);
        stats.put(seatUid, st);
        persistStateLocked();
      } catch (JSONException ignored) { }
    }
    addLog("warn", "失败: " + seat.providerName + " · " + seat.keyName + " · " + seat.modelId +
        " [" + status + "] " + reason + (failure.reason.isEmpty() ? "" : " · " + snippet(failure.reason, 160)));
  }

  private void recordSuccess(Seat seat, long startedAt) {
    recordSuccess(seat, startedAt, -1, null);
  }

  private void recordSuccess(Seat seat, long startedAt, long ttftMs, Usage usage) {
    long now = now();
    String keyUid = seat.providerId + "|" + seat.keyId;
    String seatUid = seatUid(seat);
    synchronized (stateLock) {
      try {
        JSONObject ks = keyStates.optJSONObject(keyUid);
        if (ks != null) {
          ks.put("cooldownUntil", 0);
          ks.put("failCount", 0);
          ks.put("lastSuccessAt", now);
          ks.put("lastStatus", 200);
          keyStates.put(keyUid, ks);
        }
        JSONObject ss = seatStates.optJSONObject(seatUid);
        if (ss != null) {
          ss.put("cooldownUntil", 0);
          ss.put("failCount", 0);
          ss.put("lastSuccessAt", now);
          ss.put("lastStatus", 200);
          seatStates.put(seatUid, ss);
        }
        JSONObject st = stats.optJSONObject(seatUid);
        if (st == null) st = new JSONObject();
        st.put("requests", st.optInt("requests", 0) + 1);
        st.put("successes", st.optInt("successes", 0) + 1);
        st.put("lastUsedAt", now);
        st.put("lastLatencyMs", Math.max(0, now - startedAt));
        st.put("lastStatus", 200);
        if (ttftMs >= 0) {
          st.put("lastTtftMs", ttftMs);
          double old = st.optDouble("ttftMs", 0);
          st.put("ttftMs", old > 0 ? old * 0.75 + ttftMs * 0.25 : ttftMs);
        }
        if (usage != null) {
          st.put("inputTokens", st.optLong("inputTokens", 0) + usage.inputTokens);
          st.put("outputTokens", st.optLong("outputTokens", 0) + usage.outputTokens);
          st.put("cachedTokens", st.optLong("cachedTokens", 0) + usage.cachedTokens);
          st.put("totalTokens", st.optLong("totalTokens", 0) + usage.totalTokens);
          st.put("lastInputTokens", usage.inputTokens);
          st.put("lastOutputTokens", usage.outputTokens);
          st.put("lastCachedTokens", usage.cachedTokens);
          double cost = computeCost(seat, usage);
          st.put("cost", st.optDouble("cost", 0) + cost);
          st.put("lastCost", cost);
        }
        stats.put(seatUid, st);
        if (!seat.sessionKey.isEmpty() && !"off".equals(seat.stays)) {
          long ttl = "auto".equals(seat.stays) ? 5 * 60_000L : ("session".equals(seat.stays) ? 30 * 60_000L : 60 * 60_000L);
          JSONObject aff = new JSONObject();
          aff.put("seatUid", seatUid);
          aff.put("updatedAt", now);
          aff.put("expiresAt", now + ttl);
          affinity.put(seat.groupRouteKey + "\u0001" + seat.sessionKey, aff);
          pruneAffinityLocked(now);
        }
        persistStateLocked();
      } catch (JSONException ignored) { }
    }
    addLog("info", "成功: " + seat.providerName + " · " + seat.keyName + " · " + seat.modelId +
        " (" + Math.max(0, now - startedAt) + "ms" +
        (ttftMs >= 0 ? ", 首字 " + ttftMs + "ms" : "") +
        (usage != null ? ", tokens " + (usage.inputTokens + usage.outputTokens) : "") + ")");
  }

  private JSONObject priceFor(Seat seat) {
    if (seat == null) return null;
    JSONObject pricing = config.optJSONObject("pricing");
    if (pricing == null || pricing.length() == 0) return null;
    String[] candidates = {seat.groupRouteKey, seat.modelId, seat.providerId + "/" + seat.modelId};
    for (String c : candidates) {
      if (c == null || c.isEmpty()) continue;
      JSONObject p = pricing.optJSONObject(c);
      if (p != null) return p;
    }
    Set<String> lowerCandidates = new HashSet<>();
    for (String c : candidates) {
      if (c != null && !c.isEmpty()) lowerCandidates.add(c.toLowerCase(Locale.ROOT));
    }
    Iterator<String> keys = pricing.keys();
    while (keys.hasNext()) {
      String k = keys.next();
      if (lowerCandidates.contains(k.toLowerCase(Locale.ROOT))) {
        JSONObject p = pricing.optJSONObject(k);
        if (p != null) return p;
      }
    }
    return null;
  }

  private double computeCost(Seat seat, Usage usage) {
    if (seat == null || usage == null) return 0;
    JSONObject p = priceFor(seat);
    if (p == null) return 0;
    double priceInput = Math.max(0, p.optDouble("input", 0));
    double priceOutput = Math.max(0, p.optDouble("output", 0));
    double priceCached = Math.max(0, p.optDouble("cached", 0));
    long inputTokens = Math.max(0, usage.inputTokens);
    long outputTokens = Math.max(0, usage.outputTokens);
    long cachedTokens = Math.max(0, Math.min(usage.cachedTokens, inputTokens));
    long normalInput = inputTokens - cachedTokens;
    double cost = normalInput / 1_000_000.0 * priceInput +
        outputTokens / 1_000_000.0 * priceOutput +
        cachedTokens / 1_000_000.0 * (priceCached > 0 ? priceCached : priceInput);
    if (Double.isNaN(cost) || Double.isInfinite(cost) || cost < 0) return 0;
    return cost;
  }

  private void pruneAffinityLocked(long now) {
    try {
      if (affinity.length() <= 500) return;
      List<String> remove = new ArrayList<>();
      Iterator<String> keys = affinity.keys();
      while (keys.hasNext()) {
        String k = keys.next();
        JSONObject o = affinity.optJSONObject(k);
        if (o == null || o.optLong("expiresAt", 0) < now) remove.add(k);
      }
      for (String k : remove) affinity.remove(k);
      while (affinity.length() > 500) {
        String oldestKey = null;
        long oldest = Long.MAX_VALUE;
        Iterator<String> it = affinity.keys();
        while (it.hasNext()) {
          String k = it.next();
          JSONObject o = affinity.optJSONObject(k);
          long u = o == null ? 0 : o.optLong("updatedAt", 0);
          if (u < oldest) { oldest = u; oldestKey = k; }
        }
        if (oldestKey == null) break;
        affinity.remove(oldestKey);
      }
    } catch (Exception ignored) { }
  }

  private static long parseRetryAfter(Map<String, String> headers, String body) {
    long best = 0;
    if (headers != null) {
      String[] names = {"retry-after", "retry-after-ms", "x-ratelimit-reset-requests",
          "x-ratelimit-reset-tokens", "x-ratelimit-reset", "ratelimit-reset"};
      for (String name : names) {
        String v = headers.get(name);
        if (v == null || v.trim().isEmpty()) continue;
        long ms = parseRetryValue(name, v.trim());
        if (ms > 0) best = Math.max(best, ms);
      }
    }
    if (body != null && !body.isEmpty()) {
      try {
        JSONObject o = new JSONObject(body);
        Object err = o.opt("error");
        if (err instanceof JSONObject) {
          JSONObject eo = (JSONObject) err;
          if (eo.has("retry_after")) {
            double d = eo.optDouble("retry_after", 0);
            if (d > 0) best = Math.max(best, (long) (d * 1000));
          }
        }
      } catch (Exception ignored) { }
    }
    return Math.min(best, 30 * 60_000L);
  }

  private static long parseRetryValue(String name, String value) {
    try {
      if (name.equals("retry-after-ms")) {
        return (long) Double.parseDouble(value);
      }
      double numeric = Double.parseDouble(value);
      if (name.equals("retry-after")) return (long) (numeric * 1000);
      // Some reset headers are unix seconds; others are duration-like.
      if (numeric > 1_000_000_000.0) return Math.max(0, (long) (numeric * 1000 - now()));
      return (long) (numeric * 1000);
    } catch (Exception ignored) { }
    if (name.equals("retry-after")) {
      String[] formats = {"EEE, dd MMM yyyy HH:mm:ss z", "EEE, dd MMM yyyy HH:mm:ss 'GMT'"};
      for (String fmt : formats) {
        try {
          SimpleDateFormat f = new SimpleDateFormat(fmt, Locale.US);
          f.setTimeZone(TimeZone.getTimeZone("GMT"));
          Date d = f.parse(value);
          if (d != null) return Math.max(0, d.getTime() - now());
        } catch (Exception ignored) { }
      }
    }
    long total = 0;
    java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(ms|h|m|s)").matcher(value);
    boolean found = false;
    while (m.find()) {
      found = true;
      double n = Double.parseDouble(m.group(1));
      String unit = m.group(2);
      if (unit.equals("ms")) total += (long) n;
      else if (unit.equals("s")) total += (long) (n * 1000);
      else if (unit.equals("m")) total += (long) (n * 60_000);
      else if (unit.equals("h")) total += (long) (n * 3_600_000);
    }
    return found ? total : 0;
  }

  // ------------------------------------------------------------------ HTTP server

  private final class HttpServer {
    private ServerSocket serverSocket;
    private volatile boolean accepting = false;
    private Thread acceptThread;
    private final Set<Socket> activeSockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());

    void bind(int bindPort) throws IOException {
      serverSocket = new ServerSocket();
      serverSocket.setReuseAddress(true);
      serverSocket.bind(new InetSocketAddress(bindAddress, bindPort));
    }

    void startAcceptLoop() {
      accepting = true;
      acceptThread = new Thread(() -> {
        while (accepting) {
          Socket socket = null;
          try {
            socket = serverSocket.accept();
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(120_000);
            final Socket accepted = socket;
            activeSockets.add(accepted);
            ExecutorService pool = requestPool;
            if (pool == null || pool.isShutdown()) {
              closeQuietly(accepted);
              activeSockets.remove(accepted);
              continue;
            }
            pool.execute(() -> handleSocket(accepted));
          } catch (IOException e) {
            if (accepting) addLog("error", "监听异常: " + safeMessage(e));
            break;
          }
        }
      }, "relayroute-accept");
      acceptThread.setDaemon(true);
      acceptThread.start();
    }

    void close() {
      accepting = false;
      try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) { }
      for (Socket s : activeSockets) closeQuietly(s);
      activeSockets.clear();
      if (acceptThread != null) acceptThread.interrupt();
    }
  }

  private void handleSocket(Socket socket) {
    try {
      socket.setSoTimeout(120_000);
      BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
      byte[] headerBytes = readHeaderBytes(input);
      if (headerBytes == null) return;
      String head = new String(headerBytes, StandardCharsets.ISO_8859_1);
      String[] lines = head.split("\r\n");
      if (lines.length == 0) return;
      String[] parts = lines[0].split(" ");
      if (parts.length < 2) return;
      String method = parts[0].toUpperCase(Locale.ROOT);
      String target = parts[1];
      Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
      for (int i = 1; i < lines.length; i++) {
        int idx = lines[i].indexOf(':');
        if (idx <= 0) continue;
        String name = lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT);
        String value = lines[i].substring(idx + 1).trim();
        if (headers.containsKey(name)) headers.put(name, headers.get(name) + ", " + value);
        else headers.put(name, value);
      }
      if ("100-continue".equalsIgnoreCase(headers.get("expect"))) {
        OutputStream continueOut = socket.getOutputStream();
        continueOut.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        continueOut.flush();
      }
      byte[] body = readRequestBody(input, headers);
      handleHttpRequest(socket, method, target, headers, body);
    } catch (Exception e) {
      addLog("warn", "请求处理异常: " + safeMessage(e));
    } finally {
      closeQuietly(socket);
      HttpServer s = httpServer;
      if (s != null) s.activeSockets.remove(socket);
    }
  }

  private void handleHttpRequest(Socket socket, String method, String target, Map<String, String> headers, byte[] body) throws IOException {
    String path = target;
    String query = "";
    int q = target.indexOf('?');
    if (q >= 0) {
      path = target.substring(0, q);
      query = target.substring(q);
    }
    if (path.equals("/health") || path.equals("/healthz")) {
      sendJson(socket, 200, "{\"ok\":true,\"service\":\"RelayRoute\"}");
      return;
    }
    String queryKey = queryParamValue(query, "key");
    if (!authorized(socket, headers, queryKey)) {
      sendJson(socket, 401, "{\"error\":{\"message\":\"RelayRoute token 不正确\",\"type\":\"auth_error\"}}");
      return;
    }
    if (path.equals("/mcp")) {
      if (!method.equals("POST")) {
        sendJson(socket, 405, "{\"error\":{\"message\":\"Method not allowed\",\"type\":\"invalid_request_error\"}}");
        return;
      }
      handleMcp(socket, body);
      return;
    }
    if (method.equals("POST") && path.startsWith("/v1beta/models/")) {
      handleGeminiProxy(socket, path, query, headers, body);
      return;
    }
    if (method.equals("GET") && (path.equals("/v1/models") || path.equals("/models"))) {
      sendJson(socket, 200, listModelsJson().toString());
      return;
    }
    if (!method.equals("POST")) {
      sendJson(socket, 404, "{\"error\":{\"message\":\"Not found\",\"type\":\"invalid_request_error\"}}");
      return;
    }
    String relative;
    if (path.startsWith("/v1/")) relative = path.substring(4);
    else if (path.equals("/responses") || path.startsWith("/responses/") || path.equals("/chat/completions")) relative = path.substring(1);
    else {
      sendJson(socket, 404, "{\"error\":{\"message\":\"Unknown endpoint: " + jsonEscape(path) + "\",\"type\":\"invalid_request_error\"}}");
      return;
    }
    if (relative.contains("..") || relative.contains("//")) {
      sendJson(socket, 400, "{\"error\":{\"message\":\"Bad path\",\"type\":\"invalid_request_error\"}}");
      return;
    }
    handleProxy(socket, relative, query, headers, body);
  }

  private boolean authorized(Socket socket, Map<String, String> headers) {
    return authorized(socket, headers, "");
  }

  private boolean authorized(Socket socket, Map<String, String> headers, String queryKey) {
    String auth = headers.get("authorization");
    String xApiKey = headers.get("x-api-key");
    String xGoogApiKey = headers.get("x-goog-api-key");
    String apiKey = headers.get("api-key");
    String provided = "";
    if (auth != null && !auth.trim().isEmpty()) {
      String trimmed = auth.trim();
      if (trimmed.length() > 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) provided = trimmed.substring(7).trim();
      else provided = trimmed;
    } else if (xApiKey != null && !xApiKey.trim().isEmpty()) {
      provided = xApiKey.trim();
    } else if (xGoogApiKey != null && !xGoogApiKey.trim().isEmpty()) {
      provided = xGoogApiKey.trim();
    } else if (apiKey != null && !apiKey.trim().isEmpty()) {
      provided = apiKey.trim();
    }
    if (!provided.isEmpty() && authorizedCredential(socket, headers, provided)) return true;
    if (queryKey != null && !queryKey.trim().isEmpty()) {
      return authorizedCredential(socket, headers, queryKey.trim());
    }
    return false;
  }

  private boolean authorizedCredential(Socket socket, Map<String, String> headers, String provided) {
    if (provided == null || provided.isEmpty()) return false;
    boolean loopback = socket != null && socket.getInetAddress() != null && socket.getInetAddress().isLoopbackAddress();
    boolean proxied = hasHeader(headers, "x-forwarded-for") || hasHeader(headers, "x-real-ip") ||
        hasHeader(headers, "forwarded") || hasHeader(headers, "cf-connecting-ip") ||
        hasHeader(headers, "true-client-ip");
    boolean local = loopback && !proxied;
    String current = token == null ? "" : token;
    if (local && !current.isEmpty() && provided.equals(current)) return true;
    JSONArray gatewayKeys = config.optJSONArray("gatewayKeys");
    if (gatewayKeys != null) {
      for (int i = 0; i < gatewayKeys.length(); i++) {
        JSONObject key = gatewayKeys.optJSONObject(i);
        if (key == null || !key.optBoolean("enabled", true)) continue;
        String secret = store.getSecret("gateway." + key.optString("id", ""));
        if (secret != null && !secret.isEmpty() && secret.equals(provided)) return true;
      }
    }
    return false;
  }

  private static boolean hasHeader(Map<String, String> headers, String name) {
    String v = headers.get(name);
    return v != null && !v.trim().isEmpty();
  }

  private static String queryParamValue(String query, String name) {
    if (query == null || query.isEmpty()) return "";
    String q = query.startsWith("?") ? query.substring(1) : query;
    if (q.isEmpty()) return "";
    String[] parts = q.split("&");
    for (String part : parts) {
      if (part.isEmpty()) continue;
      int idx = part.indexOf('=');
      String k = idx >= 0 ? part.substring(0, idx) : part;
      String v = idx >= 0 ? part.substring(idx + 1) : "";
      String dk;
      try { dk = URLDecoder.decode(k, "UTF-8"); } catch (Exception e) { dk = k; }
      if (!name.equals(dk)) continue;
      try { return URLDecoder.decode(v, "UTF-8"); } catch (Exception e) { return v; }
    }
    return "";
  }

  private static String stripQueryParam(String query, String name) {
    if (query == null || query.isEmpty()) return "";
    String q = query.startsWith("?") ? query.substring(1) : query;
    if (q.isEmpty()) return "";
    StringBuilder out = new StringBuilder();
    for (String part : q.split("&")) {
      if (part.isEmpty()) continue;
      int idx = part.indexOf('=');
      String k = idx >= 0 ? part.substring(0, idx) : part;
      String dk;
      try { dk = URLDecoder.decode(k, "UTF-8"); } catch (Exception e) { dk = k; }
      if (name.equals(dk)) continue;
      if (out.length() > 0) out.append('&');
      out.append(part);
    }
    return out.length() == 0 ? "" : "?" + out;
  }

  // ------------------------------------------------------------------ MCP web tools

  private void handleMcp(Socket socket, byte[] body) throws IOException {
    JSONObject req;
    try {
      req = new JSONObject(new String(body, StandardCharsets.UTF_8));
    } catch (Exception e) {
      sendJson(socket, 200, rpcErrorJson(JSONObject.NULL, -32700, "Parse error"));
      return;
    }
    boolean hasId = req.has("id");
    Object id = hasId ? req.opt("id") : JSONObject.NULL;
    if (id == null) id = JSONObject.NULL;
    String method = req.optString("method", "");
    if (!hasId) {
      // Notifications such as notifications/initialized need no response body.
      sendRaw(socket, 202, "application/json; charset=utf-8", new byte[0]);
      return;
    }
    JSONObject params = req.optJSONObject("params");
    if (params == null) params = new JSONObject();
    try {
      JSONObject resp;
      if (method.equals("initialize")) {
        JSONObject result = new JSONObject();
        result.put("protocolVersion", "2025-03-26");
        JSONObject capabilities = new JSONObject();
        capabilities.put("tools", new JSONObject());
        result.put("capabilities", capabilities);
        JSONObject serverInfo = new JSONObject();
        serverInfo.put("name", "RelayRoute Magpie");
        serverInfo.put("version", "2.0");
        result.put("serverInfo", serverInfo);
        resp = rpcResult(id, result);
      } else if (method.equals("notifications/initialized")) {
        resp = rpcResult(id, new JSONObject());
      } else if (method.equals("ping")) {
        resp = rpcResult(id, new JSONObject());
      } else if (method.equals("tools/list")) {
        resp = rpcResult(id, mcpToolsListResult());
      } else if (method.equals("tools/call")) {
        String name = params.optString("name", "");
        JSONObject args = params.optJSONObject("arguments");
        if (args == null) args = new JSONObject();
        if (name.equals("web_search")) {
          resp = rpcResult(id, mcpWebSearch(args));
        } else if (name.equals("web_fetch")) {
          resp = rpcResult(id, mcpWebFetch(args));
        } else {
          resp = rpcError(id, -32602, "Unknown tool");
        }
      } else {
        resp = rpcError(id, -32601, "Method not found");
      }
      sendJson(socket, 200, resp.toString());
    } catch (JSONException e) {
      sendJson(socket, 200, rpcErrorJson(id, -32603, "Internal error"));
    }
  }

  private static JSONObject rpcResult(Object id, Object result) throws JSONException {
    JSONObject out = new JSONObject();
    out.put("jsonrpc", "2.0");
    out.put("id", id == null ? JSONObject.NULL : id);
    out.put("result", result);
    return out;
  }

  private static JSONObject rpcError(Object id, int code, String message) throws JSONException {
    JSONObject out = new JSONObject();
    out.put("jsonrpc", "2.0");
    out.put("id", id == null ? JSONObject.NULL : id);
    JSONObject err = new JSONObject();
    err.put("code", code);
    err.put("message", message);
    out.put("error", err);
    return out;
  }

  private static String rpcErrorJson(Object id, int code, String message) {
    try {
      return rpcError(id, code, message).toString();
    } catch (JSONException e) {
      return "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32603,\"message\":\"Internal error\"}}";
    }
  }

  private static JSONObject mcpToolsListResult() throws JSONException {
    JSONArray tools = new JSONArray();

    JSONObject search = new JSONObject();
    search.put("name", "web_search");
    search.put("description", "Search the web and return titles/urls/snippets");
    JSONObject searchSchema = new JSONObject();
    searchSchema.put("type", "object");
    JSONObject searchProps = new JSONObject();
    JSONObject queryProp = new JSONObject();
    queryProp.put("type", "string");
    searchProps.put("query", queryProp);
    JSONObject maxProp = new JSONObject();
    maxProp.put("type", "integer");
    maxProp.put("minimum", 1);
    maxProp.put("maximum", 10);
    searchProps.put("max_results", maxProp);
    searchSchema.put("properties", searchProps);
    JSONArray searchRequired = new JSONArray();
    searchRequired.put("query");
    searchSchema.put("required", searchRequired);
    search.put("inputSchema", searchSchema);
    tools.put(search);

    JSONObject fetch = new JSONObject();
    fetch.put("name", "web_fetch");
    fetch.put("description", "Fetch a web page and return readable text");
    JSONObject fetchSchema = new JSONObject();
    fetchSchema.put("type", "object");
    JSONObject fetchProps = new JSONObject();
    JSONObject urlProp = new JSONObject();
    urlProp.put("type", "string");
    fetchProps.put("url", urlProp);
    fetchSchema.put("properties", fetchProps);
    JSONArray fetchRequired = new JSONArray();
    fetchRequired.put("url");
    fetchSchema.put("required", fetchRequired);
    fetch.put("inputSchema", fetchSchema);
    tools.put(fetch);

    JSONObject result = new JSONObject();
    result.put("tools", tools);
    return result;
  }

  private static JSONObject mcpTextResult(String text, boolean isError) {
    JSONObject out = new JSONObject();
    try {
      JSONArray content = new JSONArray();
      JSONObject item = new JSONObject();
      item.put("type", "text");
      item.put("text", text == null ? "" : text);
      content.put(item);
      out.put("content", content);
      if (isError) out.put("isError", true);
    } catch (JSONException ignored) { }
    return out;
  }

  private JSONObject mcpWebSearch(JSONObject args) {
    try {
      String query = optTrimString(args, "query", "");
      if (query.isEmpty()) return mcpTextResult("缺少 query 参数", true);
      int maxResults = args.optInt("max_results", 5);
      if (maxResults < 1) maxResults = 1;
      if (maxResults > 10) maxResults = 10;
      String key = store.getSecret("tools.searchKey");
      key = key == null ? "" : key.trim();
      if (key.isEmpty()) {
        return mcpTextResult("请先在 App 的 工具/MCP 设置里填写搜索 API Key（Tavily 或 Brave）", true);
      }
      JSONObject toolsCfg = config.optJSONObject("tools");
      String provider = toolsCfg == null ? "" : optTrimString(toolsCfg, "searchProvider", "");
      provider = provider.toLowerCase(Locale.ROOT);
      if (!provider.equals("brave")) provider = "tavily";
      String baseOverride = toolsCfg == null ? "" : optTrimString(toolsCfg, "searchBaseUrl", "");
      JSONArray results = new JSONArray();
      HttpURLConnection conn = null;
      try {
        if (provider.equals("tavily")) {
          String endpoint = baseOverride.isEmpty() ? "https://api.tavily.com/search" : baseOverride;
          conn = openConnection(new URL(endpoint), "");
          conn.setRequestMethod("POST");
          conn.setConnectTimeout(10_000);
          conn.setReadTimeout(30_000);
          conn.setInstanceFollowRedirects(false);
          conn.setDoOutput(true);
          conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
          conn.setRequestProperty("Accept", "application/json");
          conn.setRequestProperty("Accept-Encoding", "identity");
          conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
          JSONObject reqBody = new JSONObject();
          reqBody.put("api_key", key);
          reqBody.put("query", query);
          reqBody.put("max_results", maxResults);
          byte[] outBytes = reqBody.toString().getBytes(StandardCharsets.UTF_8);
          conn.setFixedLengthStreamingMode(outBytes.length);
          OutputStream os = conn.getOutputStream();
          os.write(outBytes);
          os.flush();
          os.close();
          int status = conn.getResponseCode();
          if (status < 200 || status >= 300) {
            String err = "";
            try {
              InputStream es = conn.getErrorStream();
              if (es != null) err = readAllText(es, 64 * 1024);
            } catch (Exception ignored) { }
            return mcpTextResult("搜索失败: HTTP " + status + (err.isEmpty() ? "" : " " + snippet(err, 300)), true);
          }
          String text = readAllText(conn.getInputStream(), 1024 * 1024);
          JSONObject resp = new JSONObject(text);
          JSONArray arr = resp.optJSONArray("results");
          if (arr != null) {
            for (int i = 0; i < arr.length() && results.length() < maxResults; i++) {
              JSONObject item = arr.optJSONObject(i);
              if (item == null) continue;
              JSONObject r = new JSONObject();
              r.put("title", item.optString("title", ""));
              r.put("url", item.optString("url", ""));
              String s = item.optString("content", "");
              if (s.isEmpty()) s = item.optString("snippet", "");
              r.put("snippet", s);
              results.put(r);
            }
          }
        } else {
          String endpoint = baseOverride.isEmpty() ? "https://api.search.brave.com/res/v1/web/search" : baseOverride;
          String sep = endpoint.contains("?") ? "&" : "?";
          String url = endpoint + sep + "q=" + URLEncoder.encode(query, "UTF-8") + "&count=" + maxResults;
          conn = openConnection(new URL(url), "");
          conn.setRequestMethod("GET");
          conn.setConnectTimeout(10_000);
          conn.setReadTimeout(30_000);
          conn.setInstanceFollowRedirects(false);
          conn.setRequestProperty("X-Subscription-Token", key);
          conn.setRequestProperty("Accept", "application/json");
          conn.setRequestProperty("Accept-Encoding", "identity");
          conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
          int status = conn.getResponseCode();
          if (status < 200 || status >= 300) {
            String err = "";
            try {
              InputStream es = conn.getErrorStream();
              if (es != null) err = readAllText(es, 64 * 1024);
            } catch (Exception ignored) { }
            return mcpTextResult("搜索失败: HTTP " + status + (err.isEmpty() ? "" : " " + snippet(err, 300)), true);
          }
          String text = readAllText(conn.getInputStream(), 1024 * 1024);
          JSONObject resp = new JSONObject(text);
          JSONObject web = resp.optJSONObject("web");
          JSONArray arr = web == null ? null : web.optJSONArray("results");
          if (arr != null) {
            for (int i = 0; i < arr.length() && results.length() < maxResults; i++) {
              JSONObject item = arr.optJSONObject(i);
              if (item == null) continue;
              JSONObject r = new JSONObject();
              r.put("title", item.optString("title", ""));
              r.put("url", item.optString("url", ""));
              r.put("snippet", item.optString("description", ""));
              results.put(r);
            }
          }
        }
      } finally {
        if (conn != null) {
          try { conn.disconnect(); } catch (Exception ignored) { }
        }
      }
      JSONObject payload = new JSONObject();
      payload.put("results", results);
      return mcpTextResult(payload.toString(), false);
    } catch (Exception e) {
      return mcpTextResult("搜索失败: " + safeMessage(e), true);
    }
  }

  private JSONObject mcpWebFetch(JSONObject args) {
    HttpURLConnection conn = null;
    try {
      String url = optTrimString(args, "url", "");
      String lower = url.toLowerCase(Locale.ROOT);
      if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
        return mcpTextResult("URL 必须以 http:// 或 https:// 开头", true);
      }
      conn = openConnection(new URL(url), "");
      conn.setRequestMethod("GET");
      conn.setConnectTimeout(10_000);
      conn.setReadTimeout(20_000);
      conn.setInstanceFollowRedirects(true);
      conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
      conn.setRequestProperty("Accept", "text/html, application/xhtml+xml, text/plain, */*");
      conn.setRequestProperty("Accept-Encoding", "identity");
      int status = conn.getResponseCode();
      if (status < 200 || status >= 300) {
        String err = "";
        try {
          InputStream es = conn.getErrorStream();
          if (es != null) err = readAllText(es, 32 * 1024);
        } catch (Exception ignored) { }
        return mcpTextResult("抓取失败: HTTP " + status + (err.isEmpty() ? "" : " " + snippet(err, 200)), true);
      }
      String raw = readAllText(conn.getInputStream(), 512 * 1024);
      String text = raw
          .replaceAll("(?is)<script[^>]*>.*?</script>", " ")
          .replaceAll("(?is)<style[^>]*>.*?</style>", " ")
          .replaceAll("(?s)<[^>]*>", " ")
          .replace("&nbsp;", " ")
          .replace("&lt;", "<")
          .replace("&gt;", ">")
          .replace("&quot;", "\"")
          .replace("&#39;", "'")
          .replace("&apos;", "'")
          .replace("&amp;", "&");
      text = text.replaceAll("\\s+", " ").trim();
      if (text.length() > 12000) text = text.substring(0, 12000);
      return mcpTextResult(text, false);
    } catch (Exception e) {
      return mcpTextResult("抓取失败: " + safeMessage(e), true);
    } finally {
      if (conn != null) {
        try { conn.disconnect(); } catch (Exception ignored) { }
      }
    }
  }

  // ------------------------------------------------------------------ intent routing

  private static String extractLastUserText(JSONObject requestJson) {
    if (requestJson == null) return "";
    try {
      Object input = requestJson.has("input") && !requestJson.isNull("input") ? requestJson.opt("input") : null;
      if (input instanceof String) return ((String) input).trim();
      if (input instanceof JSONArray) {
        String text = lastUserTextFromItems((JSONArray) input);
        if (!text.isEmpty()) return text;
      }
      JSONArray messages = requestJson.optJSONArray("messages");
      if (messages != null) {
        String text = lastUserTextFromItems(messages);
        if (!text.isEmpty()) return text;
      }
    } catch (Exception ignored) { }
    return "";
  }

  private static String lastUserTextFromItems(JSONArray items) {
    String result = "";
    for (int i = 0; i < items.length(); i++) {
      JSONObject item = items.optJSONObject(i);
      if (item == null) continue;
      String role = optTrimString(item, "role", "");
      if (!role.equalsIgnoreCase("user")) continue;
      String text = contentToText(item.opt("content"));
      if (!text.isEmpty()) result = text;
    }
    if (!result.isEmpty()) return result;
    for (int i = items.length() - 1; i >= 0; i--) {
      JSONObject item = items.optJSONObject(i);
      if (item == null) continue;
      String role = optTrimString(item, "role", "");
      if (!role.isEmpty() && !role.equalsIgnoreCase("user")) continue;
      String text = contentToText(item.opt("content"));
      if (!text.isEmpty()) return text;
    }
    return "";
  }

  private static String contentToText(Object content) {
    if (content == null || content == JSONObject.NULL) return "";
    if (content instanceof String) return ((String) content).trim();
    if (content instanceof JSONArray) {
      JSONArray parts = (JSONArray) content;
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < parts.length(); i++) {
        Object part = parts.opt(i);
        String text = "";
        if (part instanceof String) {
          text = ((String) part).trim();
        } else if (part instanceof JSONObject) {
          JSONObject po = (JSONObject) part;
          String type = optTrimString(po, "type", "");
          if (type.equals("input_text") || type.equals("output_text") || type.equals("text") || type.isEmpty()) {
            text = optTrimString(po, "text", "");
          }
          if (text.isEmpty() && type.isEmpty()) text = optTrimString(po, "content", "");
        }
        if (!text.isEmpty()) {
          if (sb.length() > 0) sb.append('\n');
          sb.append(text);
        }
      }
      return sb.toString().trim();
    }
    if (content instanceof JSONObject) {
      return optTrimString((JSONObject) content, "text", "");
    }
    return "";
  }

  private String classifyIntent(String classifierModel, String userText, JSONObject labels, String fallbackGroupKey) {
    HttpURLConnection conn = null;
    try {
      GroupDef classifierGroup = resolveGroup(classifierModel);
      if (classifierGroup == null) {
        addLog("warn", "意图分类器未找到: " + classifierModel);
        return "";
      }
      List<RankedSeat> ranked = rankGroup(classifierGroup, false);
      RankedSeat chosen = null;
      for (RankedSeat r : ranked) {
        if (r.eligible) { chosen = r; break; }
      }
      if (chosen == null) {
        addLog("warn", "意图分类器无可用线路: " + classifierModel);
        return "";
      }
      Seat seat = chosen.seat;
      String secret = secretForSeat(seat);
      if (secret == null || secret.isEmpty()) return "";
      List<String> labelKeys = new ArrayList<>();
      StringBuilder labelList = new StringBuilder();
      Iterator<String> it = labels.keys();
      while (it.hasNext()) {
        String label = it.next();
        String target = labels.optString(label, "").trim();
        if (label.trim().isEmpty() || target.isEmpty()) continue;
        labelKeys.add(label);
        labelList.append(label).append('\n');
      }
      if (labelKeys.isEmpty()) return "";
      String text = userText == null ? "" : userText;
      if (text.length() > 4000) text = text.substring(0, 4000);
      String prompt = "你是一个路由器。只输出以下标签中的一个，不要解释：\n" + labelList +
          "\n\n用户请求：\n" + text;
      JSONObject body = new JSONObject();
      body.put("model", seat.modelId);
      body.put("stream", false);
      JSONArray messages = new JSONArray();
      JSONObject msg = new JSONObject();
      msg.put("role", "user");
      msg.put("content", prompt);
      messages.put(msg);
      body.put("messages", messages);
      body.put("temperature", 0);
      body.put("max_tokens", 64);

      conn = openConnection(new URL(seat.baseUrl + "/chat/completions"), seat.proxyUrl);
      conn.setRequestMethod("POST");
      conn.setConnectTimeout(10_000);
      conn.setReadTimeout(30_000);
      conn.setInstanceFollowRedirects(false);
      conn.setDoOutput(true);
      conn.setRequestProperty("Authorization", "Bearer " + secret);
      conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
      conn.setRequestProperty("Accept", "application/json");
      conn.setRequestProperty("Accept-Encoding", "identity");
      conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
      byte[] outBytes = body.toString().getBytes(StandardCharsets.UTF_8);
      conn.setFixedLengthStreamingMode(outBytes.length);
      OutputStream os = conn.getOutputStream();
      os.write(outBytes);
      os.flush();
      os.close();
      int status = conn.getResponseCode();
      if (status < 200 || status >= 300) {
        addLog("warn", "意图分类失败: HTTP " + status + " (fallback " + fallbackGroupKey + ")");
        return "";
      }
      String respText = readAllText(conn.getInputStream(), 256 * 1024);
      JSONObject resp = new JSONObject(respText);
      JSONArray choices = resp.optJSONArray("choices");
      if (choices == null || choices.length() == 0) return "";
      JSONObject choice = choices.optJSONObject(0);
      if (choice == null) return "";
      JSONObject message = choice.optJSONObject("message");
      String answer = message == null ? "" : message.optString("content", "");
      if (answer == null) answer = "";
      String trimmed = answer.trim();
      for (String label : labelKeys) {
        if (trimmed.equalsIgnoreCase(label.trim())) return label;
      }
      String low = trimmed.toLowerCase(Locale.ROOT);
      String best = "";
      for (String label : labelKeys) {
        String ll = label.toLowerCase(Locale.ROOT);
        if (!ll.isEmpty() && low.contains(ll) && label.length() > best.length()) best = label;
      }
      return best;
    } catch (Exception e) {
      addLog("warn", "意图分类异常: " + safeMessage(e) + " (fallback " + fallbackGroupKey + ")");
      return "";
    } finally {
      if (conn != null) {
        try { conn.disconnect(); } catch (Exception ignored) { }
      }
    }
  }

  // ------------------------------------------------------------------ Gemini native pass-through

  private static String geminiErrorJson(int code, String message, String status) {
    try {
      JSONObject err = new JSONObject();
      err.put("code", code);
      err.put("message", message == null ? "" : message);
      err.put("status", status == null ? "INVALID_ARGUMENT" : status);
      JSONObject out = new JSONObject();
      out.put("error", err);
      return out.toString();
    } catch (JSONException e) {
      return "{\"error\":{\"code\":" + code + ",\"message\":\"" + jsonEscape(message) +
          "\",\"status\":\"INVALID_ARGUMENT\"}}";
    }
  }

  private static String originOf(String baseUrl) throws Exception {
    URL u = new URL(baseUrl);
    String authority = u.getAuthority();
    if (authority == null || authority.isEmpty()) throw new Exception("无效的 baseUrl");
    return u.getProtocol() + "://" + authority;
  }

  private void handleGeminiProxy(Socket socket, String path, String query,
                                 Map<String, String> headers, byte[] body) throws IOException {
    String rest = path.substring("/v1beta/models/".length());
    String decoded;
    try {
      decoded = URLDecoder.decode(rest.replace("+", "%2B"), "UTF-8");
    } catch (Exception e) {
      decoded = rest;
    }
    int colon = decoded.lastIndexOf(':');
    if (colon <= 0 || colon == decoded.length() - 1) {
      sendJson(socket, 400, geminiErrorJson(400,
          "Gemini 路径格式应为 /v1beta/models/<model>:<action>", "INVALID_ARGUMENT"));
      return;
    }
    String modelId = decoded.substring(0, colon).trim();
    String action = decoded.substring(colon + 1).trim();
    while (modelId.startsWith("/")) modelId = modelId.substring(1);
    if (modelId.startsWith("models/")) modelId = modelId.substring("models/".length());
    if (modelId.isEmpty()) {
      sendJson(socket, 400, geminiErrorJson(400, "缺少 Gemini 模型名", "INVALID_ARGUMENT"));
      return;
    }
    if (!action.equals("generateContent") && !action.equals("streamGenerateContent") &&
        !action.equals("countTokens")) {
      sendJson(socket, 400, geminiErrorJson(400, "不支持的 Gemini 操作: " + action, "INVALID_ARGUMENT"));
      return;
    }
    GroupDef group = resolveGroup(modelId);
    if (group == null) {
      sendJson(socket, 404, geminiErrorJson(404, "未找到模型或路由组: " + modelId, "NOT_FOUND"));
      return;
    }
    List<RankedSeat> ranked = rankGroup(group, true);
    List<RankedSeat> eligible = new ArrayList<>();
    for (RankedSeat r : ranked) {
      if (r.eligible) eligible.add(r);
    }
    if (eligible.isEmpty()) {
      boolean anyRate = false;
      String reason = "没有可用线路";
      for (RankedSeat r : ranked) {
        if (r.reason.contains("限流")) anyRate = true;
        if (!r.reason.isEmpty()) reason = r.reason;
      }
      int code = anyRate ? 429 : 503;
      String status = code == 429 ? "RESOURCE_EXHAUSTED" : "UNAVAILABLE";
      sendJson(socket, code, geminiErrorJson(code,
          "路由组 " + group.routeKey + " 当前没有可用线路: " + reason, status));
      return;
    }

    JSONArray attempts = new JSONArray();
    Failure lastFailure = null;
    int lastStatus = 503;
    for (RankedSeat rankedSeat : eligible) {
      Seat seat = rankedSeat.seat;
      String secret = secretForSeat(seat);
      if (secret == null || secret.isEmpty()) continue;
      long startedAt = now();
      String url;
      try {
        String modelPath = URLEncoder.encode(seat.modelId, "UTF-8").replace("+", "%20");
        url = originOf(seat.baseUrl) + "/v1beta/models/" + modelPath + ":" + action +
            stripQueryParam(query, "key");
      } catch (Exception e) {
        Failure failure = failureFromThrowable(e);
        recordFailure(seat, failure, false);
        addAttempt(attempts, seat, 0, failure.reason);
        lastFailure = failure;
        lastStatus = 0;
        continue;
      }
      HttpURLConnection conn = null;
      boolean flushed = false;
      try {
        conn = openConnection(new URL(url), seat.proxyUrl);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(180_000);
        conn.setInstanceFollowRedirects(false);
        conn.setDoOutput(true);
        conn.setRequestProperty("x-goog-api-key", secret);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "text/event-stream, application/json");
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
        int bodyLen = body == null ? 0 : body.length;
        conn.setFixedLengthStreamingMode(bodyLen);
        OutputStream os = conn.getOutputStream();
        if (bodyLen > 0) os.write(body);
        os.flush();
        os.close();

        int status = conn.getResponseCode();
        String contentType = conn.getContentType();
        if (contentType == null || contentType.isEmpty()) contentType = "application/json; charset=utf-8";
        if (status < 200 || status >= 300) {
          String errBody = "";
          try {
            InputStream es = conn.getErrorStream();
            if (es != null) errBody = readAllText(es, 128 * 1024);
          } catch (Exception ignored) { }
          Failure failure = classify(status, errBody, headersFrom(conn));
          if (!failure.retryable) {
            sendRaw(socket, status, contentType, errBody.getBytes(StandardCharsets.UTF_8));
            addLog("warn", "Gemini 客户端请求错误，未切换: " + seat.providerName +
                " [" + status + "] " + snippet(errBody, 160));
            return;
          }
          recordFailure(seat, failure, false);
          addAttempt(attempts, seat, status, failure.reason);
          lastFailure = failure;
          lastStatus = status;
          continue;
        }

        boolean looksSse = contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
        boolean stream = action.equals("streamGenerateContent") || looksSse;
        if (stream) {
          InputStream in = conn.getInputStream();
          ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
          byte[] buf = new byte[8192];
          SseAnalysis analysis = new SseAnalysis();
          boolean done = false;
          while (!done) {
            int n = in.read(buf);
            if (n < 0) break;
            headBuf.write(buf, 0, n);
            String text = new String(headBuf.toByteArray(), StandardCharsets.UTF_8);
            analysis = analyzeSse(text);
            if (analysis.error != null && !analysis.positive) {
              Failure failure = failureFromSseError(analysis.error);
              recordFailure(seat, failure, false);
              addAttempt(attempts, seat, failure.status, failure.reason);
              lastFailure = failure;
              lastStatus = failure.status;
              done = true;
              break;
            }
            boolean geminiChunkPositive = !looksSse &&
                (text.contains("\"candidates\"") || text.contains("\"usageMetadata\""));
            if (analysis.positive || geminiChunkPositive || headBuf.size() > 512 * 1024) {
              long ttftMs = Math.max(0, now() - startedAt);
              StreamUsageBuffer usageBuf = new StreamUsageBuffer();
              usageBuf.append(new String(headBuf.toByteArray(), StandardCharsets.UTF_8));
              writeStreamHeaders(socket, contentType, null);
              OutputStream out = socket.getOutputStream();
              headBuf.writeTo(out);
              out.flush();
              flushed = true;
              try {
                while ((n = in.read(buf)) >= 0) {
                  out.write(buf, 0, n);
                  out.flush();
                  usageBuf.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
                conn.disconnect();
                recordSuccess(seat, startedAt, ttftMs, usageBuf.usage());
              } catch (IOException streamError) {
                Failure f = failureFromThrowable(streamError);
                f.reason = "流中断: " + safeMessage(streamError);
                recordFailure(seat, f, true);
                addLog("warn", "向客户端转发 Gemini 流时中断: " + seat.providerName + " · " + seat.keyName);
              }
              return;
            }
          }
          if (done) continue;
          Failure failure = new Failure();
          failure.status = 502;
          failure.reason = headBuf.size() == 0 ? "Gemini 上游返回空流" : "Gemini 上游流在输出前结束";
          failure.body = "{\"error\":{\"message\":\"" + jsonEscape(failure.reason) + "\"}}";
          failure.retryable = true;
          recordFailure(seat, failure, false);
          addAttempt(attempts, seat, 502, failure.reason);
          lastFailure = failure;
          lastStatus = 502;
          continue;
        }

        InputStream in = conn.getInputStream();
        String text = readAllText(in, MAX_RESPONSE_BYTES);
        boolean errorObject = false;
        String errorMessage = "";
        try {
          JSONObject obj = new JSONObject(text);
          Object err = obj.opt("error");
          if (err != null && err != JSONObject.NULL) {
            errorObject = true;
            if (err instanceof JSONObject) errorMessage = ((JSONObject) err).optString("message", err.toString());
            else errorMessage = String.valueOf(err);
          }
        } catch (Exception ignored) { }
        if (errorObject) {
          Failure failure = new Failure();
          String low = errorMessage.toLowerCase(Locale.ROOT);
          failure.status = isQuotaText(low) ? 402 : (isRateLimitText(low) ? 429 : 502);
          failure.body = text;
          failure.reason = errorMessage.isEmpty() ? "Gemini 上游返回错误对象" : errorMessage;
          failure.retryable = true;
          recordFailure(seat, failure, false);
          addAttempt(attempts, seat, failure.status, failure.reason);
          lastFailure = failure;
          lastStatus = failure.status;
          continue;
        }
        sendRaw(socket, 200, contentType, text.getBytes(StandardCharsets.UTF_8));
        Usage usage = null;
        try { usage = extractUsage(new JSONObject(text)); } catch (Exception ignored) { }
        recordSuccess(seat, startedAt, Math.max(0, now() - startedAt), usage);
        return;
      } catch (Exception e) {
        if (flushed) {
          addLog("warn", "Gemini 流已开始，无法切换线路: " + seat.providerName + " · " + safeMessage(e));
          return;
        }
        Failure failure = failureFromThrowable(e);
        recordFailure(seat, failure, false);
        addAttempt(attempts, seat, 0, failure.reason);
        lastFailure = failure;
        lastStatus = 0;
        continue;
      } finally {
        if (conn != null && !flushed) {
          try { conn.disconnect(); } catch (Exception ignored) { }
        }
      }
    }

    int code = lastStatus == 429 ? 429 : 503;
    String status = code == 429 ? "RESOURCE_EXHAUSTED" : "UNAVAILABLE";
    String msg = "路由组 " + group.routeKey + " 全部线路失败: " +
        (lastFailure != null ? lastFailure.reason : "上游全部失败");
    sendJson(socket, code, geminiErrorJson(code, msg, status));
  }

  private void handleProxy(Socket socket, String relative, String query, Map<String, String> headers, byte[] body) throws IOException {
    JSONObject requestJson;
    try {
      requestJson = new JSONObject(new String(body, StandardCharsets.UTF_8));
    } catch (Exception e) {
      sendJson(socket, 400, "{\"error\":{\"message\":\"请求体必须是 JSON\",\"type\":\"invalid_request_error\"}}");
      return;
    }
    String pluginReject = applyPlugins(requestJson);
    if (pluginReject != null) {
      sendJson(socket, 400, "{\"error\":{\"message\":\"" + jsonEscape(pluginReject) + "\",\"type\":\"plugin_rejected\"}}");
      return;
    }
    String requestedModel = requestJson.optString("model", "");
    if (requestedModel.isEmpty()) {
      sendJson(socket, 400, "{\"error\":{\"message\":\"请求体缺少 model 字段\",\"type\":\"invalid_request_error\"}}");
      return;
    }
    GroupDef group = resolveGroup(requestedModel);
    if (group == null) {
      sendJson(socket, 404, "{\"error\":{\"message\":\"未找到模型或路由组: " + jsonEscape(requestedModel) + "\",\"type\":\"invalid_request_error\"}}");
      return;
    }
    JSONObject intent = group.intent;
    if (intent != null && intent.optBoolean("enabled", false)) {
      String classifier = optTrimString(intent, "classifier", "");
      JSONObject labels = intent.optJSONObject("labels");
      if (!classifier.isEmpty() && labels != null && labels.length() > 0) {
        String userText = extractLastUserText(requestJson);
        if (!userText.isEmpty()) {
          String label = classifyIntent(classifier, userText, labels, group.routeKey);
          String target = label == null || label.isEmpty() ? "" : labels.optString(label, "").trim();
          if (!target.isEmpty()) {
            try {
              requestJson.put("model", target);
              requestedModel = target;
              GroupDef newGroup = resolveGroup(target);
              if (newGroup != null) group = newGroup;
              addLog("info", "意图路由: " + label + " -> " + target);
            } catch (JSONException ignored) { }
          } else {
            addLog("warn", "意图路由未匹配，回退原路由组: " + group.routeKey);
          }
        }
      }
    }
    List<RankedSeat> ranked = rankGroup(group, true);
    String sessionKey = extractSessionKey(headers, requestJson);
    String stays = normalizeStays(group.stays);
    if (!stays.equals("off") && !sessionKey.isEmpty()) {
      JSONObject aff = getAffinity(group.routeKey, sessionKey);
      if (aff != null) {
        String targetUid = aff.optString("seatUid", "");
        RankedSeat match = null;
        for (RankedSeat r : ranked) {
          if (seatUid(r.seat).equals(targetUid)) { match = r; break; }
        }
        if (match != null) {
          if (stays.equals("strict")) {
            ranked = new ArrayList<>();
            ranked.add(match);
          } else if (match.eligible) {
            ranked.remove(match);
            ranked.add(0, match);
          }
        }
      }
    }
    for (RankedSeat r : ranked) {
      r.seat.sessionKey = sessionKey;
      r.seat.stays = stays;
    }
    List<RankedSeat> eligible = new ArrayList<>();
    for (RankedSeat r : ranked) if (r.eligible) eligible.add(r);
    if (eligible.isEmpty() && stays.equals("strict") && ranked.size() == 1 &&
        ranked.get(0).info.optBoolean("hasKey", false)) {
      eligible.add(ranked.get(0));
      addLog("info", "会话保持(strict): 继续尝试 " + ranked.get(0).seat.providerName + " · " + ranked.get(0).seat.keyName);
    }
    if (eligible.isEmpty()) {
      RankedSeat probe = null;
      for (RankedSeat r : ranked) {
        if (!r.info.optBoolean("hasKey", false)) continue;
        if (r.reason.contains("余额")) continue;
        if (r.recoverAt > 0 && r.recoverAt < Long.MAX_VALUE) { probe = r; break; }
      }
      if (probe != null) {
        eligible.add(probe);
        addLog("warn", "全员冷却/不可用，放行最早恢复线路试探: " +
            probe.seat.providerName + " · " + probe.seat.keyName);
      }
    }

    JSONArray attempts = new JSONArray();
    if (eligible.isEmpty()) {
      long earliest = Long.MAX_VALUE;
      boolean anyRate = false;
      String reason = "没有可用线路";
      for (RankedSeat r : ranked) {
        try { attempts.put(r.info); } catch (Exception ignored) { }
        if (r.recoverAt > 0 && r.recoverAt < earliest) earliest = r.recoverAt;
        if (r.reason.contains("限流")) anyRate = true;
        if (!r.reason.isEmpty()) reason = r.reason;
      }
      JSONObject err = new JSONObject();
      try {
        JSONObject e = new JSONObject();
        e.put("message", "路由组 " + group.routeKey + " 当前没有可用线路: " + reason);
        e.put("type", "relayroute_unavailable");
        e.put("attempts", attempts);
        err.put("error", e);
      } catch (JSONException ignored) { }
      int code = anyRate ? 429 : 503;
      Map<String, String> extra = new TreeMap<>();
      if (earliest != Long.MAX_VALUE && earliest > now()) {
        extra.put("Retry-After", String.valueOf(Math.max(1, (earliest - now() + 999) / 1000)));
      }
      sendJson(socket, code, err.toString(), extra);
      return;
    }

    Failure lastFailure = null;
    byte[] lastBody = null;
    String lastContentType = "application/json; charset=utf-8";
    int lastStatus = 503;

    for (RankedSeat rankedSeat : eligible) {
      Seat seat = rankedSeat.seat;
      String secret = secretForSeat(seat);
      if (secret == null || secret.isEmpty()) continue;
      long startedAt = now();
      JSONObject upstreamBody;
      try {
        upstreamBody = new JSONObject(requestJson.toString());
        upstreamBody.put("model", seat.modelId);
      } catch (JSONException e) {
        continue;
      }
      String url = seat.baseUrl + "/" + relative + query;
      HttpURLConnection conn = null;
      boolean flushed = false;
      try {
        conn = openConnection(new URL(url), seat.proxyUrl);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(180_000);
        conn.setInstanceFollowRedirects(false);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + secret);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "text/event-stream, application/json");
        conn.setRequestProperty("Accept-Encoding", "identity");
        conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
        byte[] outBytes = upstreamBody.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(outBytes.length);
        OutputStream os = conn.getOutputStream();
        os.write(outBytes);
        os.flush();
        os.close();

        int status = conn.getResponseCode();
        String contentType = conn.getContentType();
        if (contentType == null || contentType.isEmpty()) contentType = "application/json; charset=utf-8";
        if (status < 200 || status >= 300) {
          String errBody = "";
          try {
            InputStream es = conn.getErrorStream();
            if (es != null) errBody = readAllText(es, 128 * 1024);
          } catch (Exception ignored) { }
          Failure failure = classify(status, errBody, headersFrom(conn));
          boolean retryable = failure.retryable;
          if (!retryable) {
            sendRaw(socket, status, contentType, errBody.getBytes(StandardCharsets.UTF_8));
            addLog("warn", "客户端请求错误，未切换: " + seat.providerName + " [" + status + "] " + snippet(errBody, 160));
            return;
          }
          if (relative.equals("responses") && shouldTryChatFallback(status, errBody)) {
            try { conn.disconnect(); } catch (Exception ignored) { }
            BridgeResult bridge = attemptChatBridge(socket, seat, secret, requestJson, attempts);
            if (bridge.answered) return;
            Failure bridgedFailure = bridge.failure;
            if (bridgedFailure == null) bridgedFailure = failure;
            recordFailure(seat, bridgedFailure, false);
            addAttempt(attempts, seat, bridgedFailure.status,
                "Responses 回退 Chat: " + bridgedFailure.reason);
            lastFailure = bridgedFailure;
            lastStatus = bridgedFailure.status;
            lastBody = bridge.body == null ? null : bridge.body.getBytes(StandardCharsets.UTF_8);
            lastContentType = contentType;
            continue;
          }
          recordFailure(seat, failure, false);
          try {
            JSONObject at = new JSONObject();
            at.put("provider", seat.providerName);
            at.put("key", seat.keyName);
            at.put("model", seat.modelId);
            at.put("status", status);
            at.put("reason", snippet(errBody, 200));
            attempts.put(at);
          } catch (Exception ignored) { }
          lastFailure = failure;
          lastStatus = status;
          lastBody = errBody.getBytes(StandardCharsets.UTF_8);
          lastContentType = contentType;
          continue;
        }

        boolean looksSse = contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
        if (looksSse) {
          InputStream in = conn.getInputStream();
          ByteArrayOutputStream headBuf = new ByteArrayOutputStream();
          byte[] buf = new byte[8192];
          SseAnalysis analysis = new SseAnalysis();
          boolean done = false;
          while (!done) {
            int n = in.read(buf);
            if (n < 0) break;
            headBuf.write(buf, 0, n);
            String text = new String(headBuf.toByteArray(), StandardCharsets.UTF_8);
            analysis = analyzeSse(text);
            if (analysis.error != null && !analysis.positive) {
              Failure failure = failureFromSseError(analysis.error);
              recordFailure(seat, failure, false);
              addAttempt(attempts, seat, failure.status, failure.reason);
              lastFailure = failure;
              lastStatus = failure.status;
              lastBody = failure.body.getBytes(StandardCharsets.UTF_8);
              done = true;
              break;
            }
            if (analysis.positive || headBuf.size() > 512 * 1024) {
              long ttftMs = Math.max(0, now() - startedAt);
              StreamUsageBuffer usageBuf = new StreamUsageBuffer();
              usageBuf.append(new String(headBuf.toByteArray(), StandardCharsets.UTF_8));
              writeStreamHeaders(socket, contentType, null);
              OutputStream out = socket.getOutputStream();
              headBuf.writeTo(out);
              out.flush();
              flushed = true;
              try {
                while ((n = in.read(buf)) >= 0) {
                  out.write(buf, 0, n);
                  out.flush();
                  usageBuf.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
                conn.disconnect();
                recordSuccess(seat, startedAt, ttftMs, usageBuf.usage());
              } catch (IOException streamError) {
                Failure f = failureFromThrowable(streamError);
                f.reason = "流中断: " + safeMessage(streamError);
                recordFailure(seat, f, true);
                addLog("warn", "向客户端转发时流中断: " + seat.providerName + " · " + seat.keyName);
              }
              return;
            }
          }
          if (done) continue;
          // Stream ended before any content marker.
          Failure failure = new Failure();
          failure.status = 502;
          failure.reason = headBuf.size() == 0 ? "上游返回空流" : "上游流在输出前结束";
          failure.body = "{\"error\":{\"message\":\"" + jsonEscape(failure.reason) + "\"}}";
          failure.retryable = true;
          recordFailure(seat, failure, false);
          addAttempt(attempts, seat, 502, failure.reason);
          lastFailure = failure;
          lastStatus = 502;
          lastBody = failure.body.getBytes(StandardCharsets.UTF_8);
          continue;
        }

        // Non-streaming response: buffer fully so it can still fail over on an error object.
        InputStream in = conn.getInputStream();
        String text = readAllText(in, MAX_RESPONSE_BYTES);
        boolean errorObject = false;
        String errorMessage = "";
        try {
          JSONObject obj = new JSONObject(text);
          Object err = obj.opt("error");
          if (err != null && err != JSONObject.NULL) {
            errorObject = true;
            if (err instanceof JSONObject) errorMessage = ((JSONObject) err).optString("message", err.toString());
            else errorMessage = String.valueOf(err);
          }
        } catch (Exception ignored) { }
        if (errorObject) {
          Failure failure = new Failure();
          String low = errorMessage.toLowerCase(Locale.ROOT);
          failure.status = isQuotaText(low) ? 402 : (isRateLimitText(low) ? 429 : 502);
          failure.body = text;
          failure.reason = errorMessage.isEmpty() ? "上游返回错误对象" : errorMessage;
          failure.retryable = true;
          recordFailure(seat, failure, false);
          addAttempt(attempts, seat, failure.status, failure.reason);
          lastFailure = failure;
          lastStatus = failure.status;
          lastBody = text.getBytes(StandardCharsets.UTF_8);
          lastContentType = contentType;
          continue;
        }
        sendRaw(socket, 200, contentType, text.getBytes(StandardCharsets.UTF_8));
        Usage usage = null;
        try { usage = extractUsage(new JSONObject(text)); } catch (Exception ignored) { }
        recordSuccess(seat, startedAt, Math.max(0, now() - startedAt), usage);
        return;
      } catch (Exception e) {
        if (flushed) {
          addLog("warn", "流已开始，无法切换线路: " + seat.providerName + " · " + safeMessage(e));
          return;
        }
        Failure failure = failureFromThrowable(e);
        recordFailure(seat, failure, false);
        addAttempt(attempts, seat, 0, failure.reason);
        lastFailure = failure;
        lastStatus = 0;
        lastBody = null;
        continue;
      } finally {
        if (conn != null && !flushed) {
          try { conn.disconnect(); } catch (Exception ignored) { }
        }
      }
    }

    // All candidates failed.
    JSONObject err = new JSONObject();
    try {
      JSONObject e = new JSONObject();
      String msg = lastFailure != null ? lastFailure.reason : "上游全部失败";
      e.put("message", "路由组 " + group.routeKey + " 全部线路失败: " + msg);
      e.put("type", "relayroute_unavailable");
      e.put("attempts", attempts);
      err.put("error", e);
    } catch (JSONException ignored) { }
    Map<String, String> extra = new TreeMap<>();
    if (lastFailure != null && lastFailure.retryAfterMs > 0) {
      extra.put("Retry-After", String.valueOf(Math.max(1, (lastFailure.retryAfterMs + 999) / 1000)));
    }
    int code = 503;
    if (lastStatus == 429) code = 429;
    else if (lastStatus == 402) code = 503;
    sendJson(socket, code, err.toString(), extra);
  }

  private void addAttempt(JSONArray attempts, Seat seat, int status, String reason) {
    try {
      JSONObject at = new JSONObject();
      at.put("provider", seat.providerName);
      at.put("key", seat.keyName);
      at.put("model", seat.modelId);
      at.put("status", status);
      at.put("reason", snippet(reason, 200));
      attempts.put(at);
    } catch (Exception ignored) { }
  }

  private Failure failureFromSseError(String message) {
    Failure f = new Failure();
    String low = message.toLowerCase(Locale.ROOT);
    f.status = isQuotaText(low) ? 402 : (isRateLimitText(low) ? 429 : 502);
    f.reason = message;
    f.body = "{\"error\":{\"message\":\"" + jsonEscape(message) + "\"}}";
    f.retryable = true;
    return f;
  }

  // ------------------------------------------------------------------ Chat Completions fallback for Codex

  private static boolean shouldTryChatFallback(int status, String body) {
    String low = body == null ? "" : body.toLowerCase(Locale.ROOT);
    if (status == 404 || status == 405 || status == 501) return true;
    if (status == 400 && (low.contains("not support") || low.contains("unsupported") ||
        low.contains("unknown endpoint") || low.contains("invalid url") || low.contains("not found") ||
        low.contains("不支持") || low.contains("不存在"))) return true;
    return false;
  }

  private static final class BridgeResult {
    boolean answered;
    Failure failure;
    String body;
  }

  private final class DeferredStream extends OutputStream {
    private final Socket socket;
    private final String contentType;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private OutputStream socketOut;
    private boolean committed;

    DeferredStream(Socket socket, String contentType) {
      this.socket = socket;
      this.contentType = contentType;
    }

    @Override
    public void write(int b) throws IOException {
      if (committed && socketOut != null) socketOut.write(b);
      else buffer.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (committed && socketOut != null) socketOut.write(b, off, len);
      else buffer.write(b, off, len);
    }

    void commit() throws IOException {
      if (committed) return;
      writeStreamHeaders(socket, contentType, null);
      socketOut = socket.getOutputStream();
      buffer.writeTo(socketOut);
      socketOut.flush();
      buffer.reset();
      committed = true;
    }

    boolean isCommitted() {
      return committed;
    }

    @Override
    public void flush() throws IOException {
      if (committed && socketOut != null) socketOut.flush();
    }

    @Override
    public void close() throws IOException {
      flush();
    }
  }

  /**
   * Translates a Responses API request into Chat Completions and translates the
   * reply back. Returns answered=true when the downstream socket has already
   * been answered (success, streamed partial answer, or non-retryable error).
   */
  private BridgeResult attemptChatBridge(Socket socket, Seat seat, String secret,
                                         JSONObject responsesRequest, JSONArray attempts) {
    BridgeResult result = new BridgeResult();
    long startedAt = now();
    HttpURLConnection conn = null;
    DeferredStream deferred = null;
    try {
      JSONObject chatReq = ResponsesChatBridge.toChatRequest(responsesRequest);
      chatReq.put("model", seat.modelId);
      boolean wantStream = responsesRequest.optBoolean("stream", false);
      chatReq.put("stream", wantStream);

      conn = openConnection(new URL(seat.baseUrl + "/chat/completions"), seat.proxyUrl);
      conn.setRequestMethod("POST");
      conn.setConnectTimeout(15_000);
      conn.setReadTimeout(180_000);
      conn.setInstanceFollowRedirects(false);
      conn.setDoOutput(true);
      conn.setRequestProperty("Authorization", "Bearer " + secret);
      conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
      conn.setRequestProperty("Accept", "text/event-stream, application/json");
      conn.setRequestProperty("Accept-Encoding", "identity");
      conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
      byte[] outBytes = chatReq.toString().getBytes(StandardCharsets.UTF_8);
      conn.setFixedLengthStreamingMode(outBytes.length);
      OutputStream os = conn.getOutputStream();
      os.write(outBytes);
      os.flush();
      os.close();

      int status = conn.getResponseCode();
      String contentType = conn.getContentType();
      if (contentType == null || contentType.isEmpty()) contentType = "application/json; charset=utf-8";
      if (status < 200 || status >= 300) {
        String errBody = "";
        try {
          InputStream es = conn.getErrorStream();
          if (es != null) errBody = readAllText(es, 128 * 1024);
        } catch (Exception ignored) { }
        Failure failure = classify(status, errBody, headersFrom(conn));
        if (!failure.retryable) {
          sendRaw(socket, status, contentType, errBody.getBytes(StandardCharsets.UTF_8));
          addLog("warn", "Chat 转换请求被拒绝: " + seat.providerName + " [" + status + "] " + snippet(errBody, 160));
          result.answered = true;
          return result;
        }
        result.failure = failure;
        result.body = errBody;
        return result;
      }

      boolean sse = contentType.toLowerCase(Locale.ROOT).contains("text/event-stream");
      if (wantStream && sse) {
        DeferredStream out = new DeferredStream(socket, "text/event-stream; charset=utf-8");
        deferred = out;
        ResponsesChatBridge.StreamConverter converter = new ResponsesChatBridge.StreamConverter(seat.modelId);
        converter.start(out);
        BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
        String line;
        long ttftMs = -1;
        while ((line = reader.readLine()) != null) {
          if (!line.startsWith("data:")) continue;
          String payload = line.substring(5).trim();
          converter.feed(payload, out);
          if (converter.error != null && !converter.hasOutput) {
            Failure failure = failureFromSseError(converter.error);
            result.failure = failure;
            result.body = failure.body;
            return result;
          }
          if (converter.hasOutput && ttftMs < 0) ttftMs = Math.max(0, now() - startedAt);
          if (converter.hasOutput && !out.isCommitted()) out.commit();
          if (out.isCommitted()) out.flush();
        }
        if (!converter.sawFinish && !converter.sawDone && !converter.hasOutput && converter.error == null) {
          Failure failure = new Failure();
          failure.status = 502;
          failure.reason = "Chat 上游流在输出前结束";
          failure.body = "{\"error\":{\"message\":\"Chat 上游流在输出前结束\"}}";
          failure.retryable = true;
          result.failure = failure;
          result.body = failure.body;
          return result;
        }
        boolean normal = converter.sawFinish || converter.sawDone;
        converter.finish(out);
        if (!out.isCommitted()) out.commit();
        out.flush();
        if (normal) {
          recordSuccess(seat, startedAt, ttftMs, extractUsage(converter.usageObject()));
        } else {
          Failure failure = new Failure();
          failure.status = 502;
          failure.reason = "Chat 上游流提前结束";
          failure.body = "{\"error\":{\"message\":\"Chat 上游流提前结束\"}}";
          recordFailure(seat, failure, true);
        }
        result.answered = true;
        return result;
      }

      // Non-streaming reply (or an upstream that ignored stream=true and sent JSON).
      String text = readAllText(conn.getInputStream(), MAX_RESPONSE_BYTES);
      JSONObject chatJson;
      try {
        chatJson = new JSONObject(text);
      } catch (Exception e) {
        Failure failure = new Failure();
        failure.status = 502;
        failure.reason = "Chat 上游返回的不是 JSON";
        failure.body = text;
        failure.retryable = true;
        result.failure = failure;
        result.body = text;
        return result;
      }
      Object err = chatJson.opt("error");
      if (err != null && err != JSONObject.NULL) {
        String m = err instanceof JSONObject ? ((JSONObject) err).optString("message", err.toString()) : String.valueOf(err);
        String low = (m + " " + text).toLowerCase(Locale.ROOT);
        Failure failure = new Failure();
        failure.status = isQuotaText(low) ? 402 : (isRateLimitText(low) ? 429 : 502);
        failure.reason = m.isEmpty() ? "Chat 上游返回错误对象" : m;
        failure.body = text;
        failure.retryable = true;
        result.failure = failure;
        result.body = text;
        return result;
      }
      JSONObject responseJson = ResponsesChatBridge.chatToResponses(chatJson, seat.modelId);
      sendJson(socket, 200, responseJson.toString());
      recordSuccess(seat, startedAt, Math.max(0, now() - startedAt), extractUsage(chatJson));
      result.answered = true;
      return result;
    } catch (Exception e) {
      if (deferred != null && deferred.isCommitted()) {
        addLog("warn", "Chat 转换流已开始，无法切换线路: " + seat.providerName + " · " + safeMessage(e));
        result.answered = true;
        return result;
      }
      result.failure = failureFromThrowable(e);
      result.body = null;
      return result;
    } finally {
      if (conn != null && (deferred == null || !deferred.isCommitted())) {
        try { conn.disconnect(); } catch (Exception ignored) { }
      }
    }
  }

  private static final class SseAnalysis {
    boolean positive;
    String error;
  }

  private SseAnalysis analyzeSse(String text) {
    SseAnalysis result = new SseAnalysis();
    String[] lines = text.split("\n");
    StringBuilder data = new StringBuilder();
    for (String rawLine : lines) {
      String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
      if (line.startsWith("data:")) {
        if (data.length() > 0) data.append('\n');
        data.append(line.substring(5).trim());
      } else if (line.startsWith("event:")) {
        // event field names are mirrored by the JSON type in both Responses and chat SSE.
      } else if (line.isEmpty()) {
        analyzeEventData(data.toString(), result);
        data.setLength(0);
      }
    }
    if (data.length() > 0) analyzeEventData(data.toString(), result);
    return result;
  }

  private void analyzeEventData(String payload, SseAnalysis result) {
    if (result.positive && result.error == null) return;
    String trimmed = payload.trim();
    if (trimmed.isEmpty()) return;
    if (trimmed.equals("[DONE]")) { result.positive = true; return; }
    try {
      JSONObject obj = new JSONObject(trimmed);
      Object err = obj.opt("error");
      if (err != null && err != JSONObject.NULL) {
        String m = err instanceof JSONObject ? ((JSONObject) err).optString("message", err.toString()) : String.valueOf(err);
        if (!m.isEmpty()) { result.error = m; return; }
      }
      String type = obj.optString("type", "");
      if (type.equals("error") || type.equals("response.failed")) {
        String m = "";
        JSONObject eo = obj.optJSONObject("error");
        if (eo != null) m = eo.optString("message", "");
        if (m.isEmpty()) {
          JSONObject resp = obj.optJSONObject("response");
          if (resp != null) {
            JSONObject re = resp.optJSONObject("error");
            if (re != null) m = re.optString("message", "");
          }
        }
        if (m.isEmpty()) m = trimmed.substring(0, Math.min(trimmed.length(), 240));
        result.error = m;
        return;
      }
      // Anthropic Messages streaming events.
      if (type.equals("content_block_delta")) {
        JSONObject delta = obj.optJSONObject("delta");
        if (delta != null) {
          String text = delta.optString("text", "");
          String thinking = delta.optString("thinking", "");
          String partialJson = delta.optString("partial_json", "");
          if (!text.isEmpty() || !thinking.isEmpty() || !partialJson.isEmpty()) {
            result.positive = true;
          }
        }
        return;
      }
      if (type.equals("content_block_start")) {
        JSONObject block = obj.optJSONObject("content_block");
        if (block != null) {
          String text = block.optString("text", "");
          String blockType = block.optString("type", "");
          if (!text.isEmpty() || blockType.equals("tool_use")) {
            result.positive = true;
          }
        }
        return;
      }
      if (type.equals("message_delta")) {
        JSONObject delta = obj.optJSONObject("delta");
        String stopReason = delta == null ? "" : delta.optString("stop_reason", "");
        if (stopReason.isEmpty()) stopReason = obj.optString("stop_reason", "");
        if (!stopReason.isEmpty() && !stopReason.equals("null")) {
          result.positive = true;
        }
        return;
      }
      if (type.equals("message_stop")) {
        result.positive = true;
        return;
      }
      if (type.startsWith("response.")) {
        if (type.contains("output_text.delta") || type.contains("function_call_arguments.delta") ||
            type.contains("reasoning_summary_text.delta") || type.contains("reasoning_text.delta") ||
            type.equals("response.output_text.done") || type.equals("response.function_call_arguments.done") ||
            type.equals("response.output_item.done") || type.equals("response.completed") ||
            type.equals("response.incomplete") || type.equals("response.content_part.done")) {
          result.positive = true;
        }
        return;
      }
      // Gemini generateContent / streamGenerateContent chunks.
      JSONArray candidates = obj.optJSONArray("candidates");
      if (candidates != null && candidates.length() > 0) {
        for (int i = 0; i < candidates.length(); i++) {
          JSONObject cand = candidates.optJSONObject(i);
          if (cand == null) continue;
          String finishReason = cand.optString("finishReason", "");
          if (!finishReason.isEmpty() && !finishReason.equals("null")) {
            result.positive = true;
            return;
          }
          JSONObject content = cand.optJSONObject("content");
          JSONArray parts = content == null ? null : content.optJSONArray("parts");
          if (parts != null) {
            for (int p = 0; p < parts.length(); p++) {
              JSONObject part = parts.optJSONObject(p);
              if (part != null && hasGeminiPartContent(part)) {
                result.positive = true;
                return;
              }
            }
          }
        }
      }
      JSONObject usageMeta = obj.optJSONObject("usageMetadata");
      if (usageMeta != null &&
          (usageMeta.optLong("candidatesTokenCount", 0) > 0 || usageMeta.optLong("totalTokenCount", 0) > 0)) {
        result.positive = true;
        return;
      }
      // Chat Completions chunk.
      JSONArray choices = obj.optJSONArray("choices");
      if (choices != null && choices.length() > 0) {
        JSONObject choice = choices.optJSONObject(0);
        if (choice != null) {
          JSONObject delta = choice.optJSONObject("delta");
          if (delta == null) delta = choice.optJSONObject("message");
          if (delta != null) {
            String content = delta.optString("content", "");
            String reasoning = delta.optString("reasoning_content", delta.optString("reasoning", ""));
            boolean hasTool = delta.has("tool_calls") && delta.optJSONArray("tool_calls") != null &&
                delta.optJSONArray("tool_calls").length() > 0;
            boolean hasFn = delta.opt("function_call") instanceof JSONObject;
            if (!content.isEmpty() || !reasoning.isEmpty() || hasTool || hasFn) {
              result.positive = true;
              return;
            }
          }
          String finish = choice.optString("finish_reason", "");
          if (!finish.isEmpty() && !finish.equals("null")) result.positive = true;
        }
      }
    } catch (Exception ignored) { }
  }

  private static boolean hasGeminiPartContent(JSONObject part) {
    if (part == null) return false;
    String text = part.optString("text", "");
    if (!text.isEmpty()) return true;
    String[] keys = {"functionCall", "functionResponse", "executableCode", "inlineData"};
    for (String key : keys) {
      if (part.has(key) && !part.isNull(key)) {
        Object v = part.opt(key);
        if (v instanceof JSONObject) return true;
      }
    }
    return false;
  }

  private void writeStreamHeaders(Socket socket, String contentType, Map<String, String> extra) throws IOException {
    StringBuilder sb = new StringBuilder();
    sb.append("HTTP/1.1 200 OK\r\n");
    sb.append("Content-Type: ").append(sanitizeHeader(contentType)).append("\r\n");
    sb.append("Cache-Control: no-cache\r\n");
    sb.append("X-Accel-Buffering: no\r\n");
    sb.append("Connection: close\r\n");
    if (extra != null) {
      for (Map.Entry<String, String> e : extra.entrySet()) {
        sb.append(sanitizeHeader(e.getKey())).append(": ").append(sanitizeHeader(e.getValue())).append("\r\n");
      }
    }
    sb.append("\r\n");
    OutputStream out = socket.getOutputStream();
    out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    out.flush();
  }

  private void sendJson(Socket socket, int status, String json) throws IOException {
    sendJson(socket, status, json, null);
  }

  private void sendJson(Socket socket, int status, String json, Map<String, String> extra) throws IOException {
    sendRaw(socket, status, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8), extra);
  }

  private void sendRaw(Socket socket, int status, String contentType, byte[] body) throws IOException {
    sendRaw(socket, status, contentType, body, null);
  }

  private void sendRaw(Socket socket, int status, String contentType, byte[] body, Map<String, String> extra) throws IOException {
    if (body == null) body = new byte[0];
    StringBuilder sb = new StringBuilder();
    sb.append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n");
    sb.append("Content-Type: ").append(sanitizeHeader(contentType)).append("\r\n");
    sb.append("Content-Length: ").append(body.length).append("\r\n");
    sb.append("Connection: close\r\n");
    if (extra != null) {
      for (Map.Entry<String, String> e : extra.entrySet()) {
        sb.append(sanitizeHeader(e.getKey())).append(": ").append(sanitizeHeader(e.getValue())).append("\r\n");
      }
    }
    sb.append("\r\n");
    OutputStream out = socket.getOutputStream();
    out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    out.write(body);
    out.flush();
  }

  private static String reasonPhrase(int status) {
    switch (status) {
      case 200: return "OK";
      case 201: return "Created";
      case 202: return "Accepted";
      case 204: return "No Content";
      case 400: return "Bad Request";
      case 401: return "Unauthorized";
      case 402: return "Payment Required";
      case 403: return "Forbidden";
      case 404: return "Not Found";
      case 405: return "Method Not Allowed";
      case 408: return "Request Timeout";
      case 409: return "Conflict";
      case 413: return "Payload Too Large";
      case 422: return "Unprocessable Entity";
      case 429: return "Too Many Requests";
      case 500: return "Internal Server Error";
      case 502: return "Bad Gateway";
      case 503: return "Service Unavailable";
      case 504: return "Gateway Timeout";
      default: return "Error";
    }
  }

  private static Map<String, String> headersFrom(HttpURLConnection conn) {
    Map<String, String> out = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    try {
      Map<String, List<String>> fields = conn.getHeaderFields();
      if (fields != null) {
        for (Map.Entry<String, List<String>> e : fields.entrySet()) {
          if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) continue;
          out.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue().get(0));
        }
      }
    } catch (Exception ignored) { }
    return out;
  }

  private static byte[] readHeaderBytes(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int state = 0;
    while (buf.size() < 64 * 1024) {
      int b = in.read();
      if (b < 0) return null;
      buf.write(b);
      if (b == '\r' || b == '\n') {
        if (state == 0 && b == '\r') state = 1;
        else if (state == 1 && b == '\n') state = 2;
        else if (state == 2 && b == '\r') state = 3;
        else if (state == 3 && b == '\n') {
          byte[] all = buf.toByteArray();
          return java.util.Arrays.copyOf(all, all.length - 4);
        } else state = 0;
      } else state = 0;
    }
    throw new IOException("请求头过大");
  }

  private static byte[] readRequestBody(InputStream in, Map<String, String> headers) throws IOException {
    String te = headers.get("transfer-encoding");
    if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      while (true) {
        String line = readAsciiLine(in);
        if (line == null) break;
        int semi = line.indexOf(';');
        if (semi >= 0) line = line.substring(0, semi);
        int size;
        try { size = Integer.parseInt(line.trim(), 16); } catch (Exception e) { throw new IOException("无效的 chunk 长度"); }
        if (size == 0) {
          // consume trailers until blank line
          String trailer;
          do { trailer = readAsciiLine(in); } while (trailer != null && !trailer.isEmpty());
          break;
        }
        if (out.size() + size > MAX_REQUEST_BYTES) throw new IOException("请求体过大");
        byte[] chunk = new byte[size];
        int read = 0;
        while (read < size) {
          int n = in.read(chunk, read, size - read);
          if (n < 0) throw new IOException("请求体意外结束");
          read += n;
        }
        out.write(chunk);
        readAsciiLine(in); // trailing CRLF
      }
      return out.toByteArray();
    }
    String cl = headers.get("content-length");
    if (cl == null) return new byte[0];
    int length;
    try { length = Integer.parseInt(cl.trim()); } catch (Exception e) { throw new IOException("无效的 Content-Length"); }
    if (length < 0 || length > MAX_REQUEST_BYTES) throw new IOException("请求体过大");
    byte[] body = new byte[length];
    int read = 0;
    while (read < length) {
      int n = in.read(body, read, length - read);
      if (n < 0) throw new IOException("请求体意外结束");
      read += n;
    }
    return body;
  }

  private static String readAsciiLine(InputStream in) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    int prev = -1;
    while (true) {
      int b = in.read();
      if (b < 0) return buf.size() == 0 ? null : buf.toString("ISO-8859-1");
      if (b == '\n') {
        byte[] arr = buf.toByteArray();
        int len = arr.length;
        if (len > 0 && arr[len - 1] == '\r') len--;
        return new String(arr, 0, len, StandardCharsets.ISO_8859_1);
      }
      buf.write(b);
      if (buf.size() > 64 * 1024) throw new IOException("行过长");
    }
  }

  // ------------------------------------------------------------------ GitHub Gist cloud sync

  private static final String GIST_FILE_NAME = "relayroute-sync.json";

  private JSONObject collectSyncSecrets() {
    JSONObject secrets = new JSONObject();
    try {
      JSONArray providers = config.optJSONArray("providers");
      if (providers != null) {
        for (int i = 0; i < providers.length(); i++) {
          JSONObject p = providers.optJSONObject(i);
          if (p == null) continue;
          JSONArray keys = p.optJSONArray("keys");
          if (keys == null) continue;
          for (int k = 0; k < keys.length(); k++) {
            JSONObject key = keys.optJSONObject(k);
            if (key == null) continue;
            String id = "key." + key.optString("id", "");
            String secret = store.getSecret(id);
            if (secret != null && !secret.isEmpty()) secrets.put(id, secret);
          }
        }
      }
      JSONArray gatewayKeys = config.optJSONArray("gatewayKeys");
      if (gatewayKeys != null) {
        for (int i = 0; i < gatewayKeys.length(); i++) {
          JSONObject key = gatewayKeys.optJSONObject(i);
          if (key == null) continue;
          String id = "gateway." + key.optString("id", "");
          String secret = store.getSecret(id);
          if (secret != null && !secret.isEmpty()) secrets.put(id, secret);
        }
      }
    } catch (Exception ignored) { }
    return secrets;
  }

  static JSONObject encryptSecrets(JSONObject secrets, String passphrase) throws Exception {
    if (passphrase == null || passphrase.length() < 4) throw new Exception("同步口令至少需要 4 个字符");
    byte[] salt = new byte[16];
    byte[] iv = new byte[12];
    java.security.SecureRandom random = new java.security.SecureRandom();
    random.nextBytes(salt);
    random.nextBytes(iv);
    int iterations = 120000;
    SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
    SecretKey derived = factory.generateSecret(new PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256));
    SecretKey key = new SecretKeySpec(derived.getEncoded(), "AES");
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
    byte[] ciphertext = cipher.doFinal(secrets.toString().getBytes(StandardCharsets.UTF_8));
    JSONObject blob = new JSONObject();
    blob.put("v", 1);
    blob.put("kdf", "PBKDF2WithHmacSHA256");
    blob.put("iter", iterations);
    blob.put("salt", Base64.getEncoder().encodeToString(salt));
    blob.put("iv", Base64.getEncoder().encodeToString(iv));
    blob.put("data", Base64.getEncoder().encodeToString(ciphertext));
    return blob;
  }

  static JSONObject decryptSecrets(JSONObject blob, String passphrase) throws Exception {
    if (blob == null) throw new Exception("同步数据缺少加密密钥段");
    if (passphrase == null || passphrase.isEmpty()) throw new Exception("请填写同步口令");
    int iterations = blob.optInt("iter", 120000);
    byte[] salt = Base64.getDecoder().decode(blob.getString("salt"));
    byte[] iv = Base64.getDecoder().decode(blob.getString("iv"));
    byte[] ciphertext = Base64.getDecoder().decode(blob.getString("data"));
    SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
    SecretKey derived = factory.generateSecret(new PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256));
    SecretKey key = new SecretKeySpec(derived.getEncoded(), "AES");
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
    byte[] plain = cipher.doFinal(ciphertext);
    return new JSONObject(new String(plain, StandardCharsets.UTF_8));
  }

  private String buildSyncPayload(String passphrase) throws Exception {
    JSONObject cfgCopy = new JSONObject(config.toString());
    JSONObject gh = cfgCopy.optJSONObject("github");
    if (gh != null) {
      gh.remove("lastSyncAt");
      gh.remove("autoUpload");
    }
    JSONObject payload = new JSONObject();
    payload.put("app", "RelayRoute");
    payload.put("version", 2);
    payload.put("updatedAt", now());
    payload.put("config", cfgCopy);
    payload.put("secrets", encryptSecrets(collectSyncSecrets(), passphrase));
    return payload.toString();
  }

  public JSONObject githubUpload(String token, String passphrase) throws Exception {
    if (token == null || token.trim().isEmpty()) throw new Exception("请填写 GitHub Token（需要 gist 权限）");
    if (passphrase == null || passphrase.length() < 4) throw new Exception("请填写至少 4 位的同步口令");
    token = token.trim();
    String content = buildSyncPayload(passphrase);
    JSONObject gh = config.optJSONObject("github");
    String gistId = gh == null ? "" : gh.optString("gistId", "").trim();
    JSONObject file = new JSONObject();
    file.put("content", content);
    JSONObject files = new JSONObject();
    files.put(GIST_FILE_NAME, file);
    JSONObject body = new JSONObject();
    body.put("description", "RelayRoute 网关配置同步");
    body.put("files", files);
    JSONObject response;
    if (gistId.isEmpty()) {
      body.put("public", false);
      response = githubRequest("POST", "https://api.github.com/gists", token, body);
      gistId = response.optString("id", "");
    } else {
      try {
        response = githubRequest("PATCH", "https://api.github.com/gists/" + gistId, token, body);
      } catch (Exception e) {
        if (safeMessage(e).contains("404")) {
          body.put("public", false);
          response = githubRequest("POST", "https://api.github.com/gists", token, body);
          gistId = response.optString("id", "");
        } else {
          throw e;
        }
      }
    }
    if (gistId == null || gistId.isEmpty()) throw new Exception("GitHub 没有返回 Gist ID");
    long syncedAt = now();
    JSONObject newCfg = new JSONObject(config.toString());
    JSONObject newGh = newCfg.optJSONObject("github");
    if (newGh == null) { newGh = new JSONObject(); newCfg.put("github", newGh); }
    newGh.put("gistId", gistId);
    newGh.put("lastSyncAt", syncedAt);
    updateConfig(newCfg.toString());
    addLog("info", "GitHub 云同步已上传: " + gistId);
    JSONObject result = new JSONObject();
    result.put("ok", true);
    result.put("gistId", gistId);
    result.put("updatedAt", syncedAt);
    return result;
  }

  public JSONObject githubDownload(String token, String passphrase) throws Exception {
    if (token == null || token.trim().isEmpty()) throw new Exception("请填写 GitHub Token（需要 gist 权限）");
    if (passphrase == null || passphrase.isEmpty()) throw new Exception("请填写同步口令");
    JSONObject gh = config.optJSONObject("github");
    String gistId = gh == null ? "" : gh.optString("gistId", "").trim();
    if (gistId.isEmpty()) throw new Exception("请先填写 Gist ID，或先上传一次创建云端同步");
    JSONObject gist = githubRequest("GET", "https://api.github.com/gists/" + gistId, token.trim(), null);
    JSONObject files = gist.optJSONObject("files");
    JSONObject file = files == null ? null : files.optJSONObject(GIST_FILE_NAME);
    if (file == null) throw new Exception("这个 Gist 里找不到 " + GIST_FILE_NAME);
    String content = file.optString("content", "");
    if (file.optBoolean("truncated", false) && file.optString("raw_url", "").length() > 0) {
      content = githubRawGet(file.optString("raw_url", ""), token.trim());
    }
    JSONObject payload = new JSONObject(content);
    if (!"RelayRoute".equals(payload.optString("app", ""))) throw new Exception("这不是 RelayRoute 的同步文件");
    JSONObject secrets = decryptSecrets(payload.optJSONObject("secrets"), passphrase);
    JSONObject remoteCfg = payload.optJSONObject("config");
    if (remoteCfg == null) throw new Exception("同步文件缺少 config");
    JSONObject remoteGh = remoteCfg.optJSONObject("github");
    if (remoteGh == null) { remoteGh = new JSONObject(); remoteCfg.put("github", remoteGh); }
    remoteGh.put("gistId", gistId);
    remoteGh.put("lastSyncAt", now());
    Iterator<String> sk = secrets.keys();
    while (sk.hasNext()) {
      String id = sk.next();
      if (!id.startsWith("key.") && !id.startsWith("gateway.")) continue;
      String value = secrets.optString(id, "");
      if (!value.isEmpty()) store.putSecret(id, value);
    }
    JSONObject normalized = updateConfig(remoteCfg.toString());
    addLog("info", "GitHub 云同步已恢复: " + gistId);
    JSONObject result = new JSONObject();
    result.put("ok", true);
    result.put("gistId", gistId);
    result.put("providers", normalized.optJSONArray("providers").length());
    return result;
  }

  private JSONObject githubRequest(String method, String url, String token, JSONObject body) throws Exception {
    HttpURLConnection conn = null;
    try {
      conn = openConnection(new URL(url), "");
      conn.setRequestMethod(method);
      conn.setConnectTimeout(15000);
      conn.setReadTimeout(30000);
      conn.setInstanceFollowRedirects(true);
      conn.setRequestProperty("Authorization", "Bearer " + token);
      conn.setRequestProperty("Accept", "application/vnd.github+json");
      conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
      conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
      if (body != null) {
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
      }
      int status = conn.getResponseCode();
      InputStream stream = status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream();
      String text = stream == null ? "" : readAllText(stream, 8 * 1024 * 1024);
      if (status < 200 || status >= 300) {
        String msg = text;
        try { JSONObject err = new JSONObject(text); msg = err.optString("message", text); } catch (Exception ignored) { }
        throw new Exception("GitHub HTTP " + status + (msg.isEmpty() ? "" : " · " + snippet(msg, 200)));
      }
      if (text.trim().isEmpty()) return new JSONObject();
      return new JSONObject(text);
    } finally {
      if (conn != null) conn.disconnect();
    }
  }

  private String githubRawGet(String url, String token) throws Exception {
    HttpURLConnection conn = null;
    try {
      conn = openConnection(new URL(url), "");
      conn.setRequestMethod("GET");
      conn.setConnectTimeout(15000);
      conn.setReadTimeout(30000);
      conn.setRequestProperty("Authorization", "Bearer " + token);
      conn.setRequestProperty("User-Agent", "RelayRoute/2.0");
      int status = conn.getResponseCode();
      if (status < 200 || status >= 300) throw new Exception("GitHub raw HTTP " + status);
      InputStream in = conn.getInputStream();
      return in == null ? "" : readAllText(in, 16 * 1024 * 1024);
    } finally {
      if (conn != null) conn.disconnect();
    }
  }

  // ------------------------------------------------------------------ native gateway middleware (Magpie-compatible subset)

  private static final Set<String> SUPPORTED_MIDDLEWARE = new HashSet<>();
  static {
    SUPPORTED_MIDDLEWARE.add("@magpie-community/middleware-model-map");
    SUPPORTED_MIDDLEWARE.add("@magpie-community/middleware-param-override");
    SUPPORTED_MIDDLEWARE.add("@magpie-community/middleware-system-prompt");
    SUPPORTED_MIDDLEWARE.add("@magpie-community/middleware-required-array");
    SUPPORTED_MIDDLEWARE.add("@magpie-community/middleware-word-guard");
  }

  /** Applies enabled installed middleware plugins to the incoming request. Returns a reject reason or null. */
  private String applyPlugins(JSONObject requestJson) {
    JSONArray plugins = config.optJSONArray("plugins");
    if (plugins == null) return null;
    for (int i = 0; i < plugins.length(); i++) {
      JSONObject plugin = plugins.optJSONObject(i);
      if (plugin == null || !plugin.optBoolean("enabled", true)) continue;
      String pkg = plugin.optString("package", "");
      JSONObject options = plugin.optJSONObject("options");
      if (options == null) options = new JSONObject();
      try {
        if (pkg.equals("@magpie-community/middleware-model-map")) {
          applyModelMap(requestJson, options);
        } else if (pkg.equals("@magpie-community/middleware-param-override")) {
          applyParamOverride(requestJson, options);
        } else if (pkg.equals("@magpie-community/middleware-system-prompt")) {
          applySystemPrompt(requestJson, options);
        } else if (pkg.equals("@magpie-community/middleware-required-array")) {
          applyRequiredArray(requestJson);
        } else if (pkg.equals("@magpie-community/middleware-word-guard")) {
          String reject = applyWordGuard(requestJson, options);
          if (reject != null) {
            addLog("warn", "插件拦截请求: " + pkg + " - " + reject);
            return reject;
          }
        }
      } catch (Exception e) {
        addLog("warn", "插件执行失败: " + pkg + " - " + safeMessage(e));
      }
    }
    return null;
  }

  private static void applyModelMap(JSONObject requestJson, JSONObject options) throws Exception {
    JSONObject mapping = options.optJSONObject("mapping");
    if (mapping == null) mapping = options;
    String model = requestJson.optString("model", "");
    if (model.isEmpty() || mapping.length() == 0) return;
    Iterator<String> keys = mapping.keys();
    String mapped = null;
    while (keys.hasNext()) {
      String key = keys.next();
      if (key.equals(model)) { mapped = mapping.optString(key, model); break; }
    }
    if (mapped == null) {
      keys = mapping.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        try {
          if (Pattern.compile(key).matcher(model).matches()) { mapped = mapping.optString(key, model); break; }
        } catch (Exception ignored) { }
      }
    }
    if (mapped != null && !mapped.isEmpty()) requestJson.put("model", mapped);
  }

  private static void applyParamOverride(JSONObject requestJson, JSONObject options) throws Exception {
    String model = requestJson.optString("model", "");
    JSONObject models = options.optJSONObject("models");
    if (models != null) {
      JSONObject rule = findModelRule(models, model);
      if (rule != null) applyParamRule(requestJson, rule);
    }
    applyParamRule(requestJson, options);
  }

  private static JSONObject findModelRule(JSONObject models, String model) {
    if (models == null || model == null) return null;
    JSONObject exact = models.optJSONObject(model);
    if (exact != null) return exact;
    Iterator<String> keys = models.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      try {
        if (Pattern.compile(key).matcher(model).matches()) return models.optJSONObject(key);
      } catch (Exception ignored) { }
    }
    return null;
  }

  private static void applyParamRule(JSONObject requestJson, JSONObject rule) throws Exception {
    if (rule == null) return;
    JSONObject rename = rule.optJSONObject("rename");
    if (rename != null) {
      Iterator<String> rk = rename.keys();
      while (rk.hasNext()) {
        String from = rk.next();
        String to = rename.optString(from, "");
        if (to.isEmpty() || !requestJson.has(from)) continue;
        Object value = requestJson.opt(from);
        requestJson.remove(from);
        requestJson.put(to, value);
      }
    }
    Object deleteRaw = rule.opt("delete");
    if (deleteRaw instanceof JSONArray) {
      JSONArray del = (JSONArray) deleteRaw;
      for (int i = 0; i < del.length(); i++) requestJson.remove(del.optString(i, ""));
    } else if (deleteRaw instanceof String) {
      for (String k : ((String) deleteRaw).split("[,\\s]+")) if (!k.isEmpty()) requestJson.remove(k);
    }
    JSONObject set = rule.optJSONObject("set");
    if (set != null) {
      Iterator<String> sk = set.keys();
      while (sk.hasNext()) {
        String key = sk.next();
        requestJson.put(key, set.opt(key));
      }
    }
  }

  private static void applySystemPrompt(JSONObject requestJson, JSONObject options) throws Exception {
    String prompt = options.optString("prompt", options.optString("text", "")).trim();
    if (prompt.isEmpty()) return;
    String mode = options.optString("mode", "prepend").trim().toLowerCase(Locale.ROOT);
    if (requestJson.has("instructions") || requestJson.has("input")) {
      String old = requestJson.optString("instructions", "");
      String combined = old.isEmpty() ? prompt : ("append".equals(mode) ? old + "\n\n" + prompt : prompt + "\n\n" + old);
      requestJson.put("instructions", combined);
    } else if (requestJson.has("messages")) {
      JSONArray messages = requestJson.optJSONArray("messages");
      if (messages == null) messages = new JSONArray();
      JSONObject sys = new JSONObject();
      sys.put("role", "system");
      sys.put("content", prompt);
      JSONArray out = new JSONArray();
      if ("append".equals(mode)) {
        for (int i = 0; i < messages.length(); i++) out.put(messages.opt(i));
        out.put(sys);
      } else {
        out.put(sys);
        for (int i = 0; i < messages.length(); i++) out.put(messages.opt(i));
      }
      requestJson.put("messages", out);
    } else {
      requestJson.put("instructions", prompt);
    }
  }

  private static void applyRequiredArray(JSONObject requestJson) throws Exception {
    JSONArray tools = requestJson.optJSONArray("tools");
    if (tools == null) return;
    for (int i = 0; i < tools.length(); i++) {
      JSONObject tool = tools.optJSONObject(i);
      if (tool == null) continue;
      JSONObject params = tool.optJSONObject("parameters");
      if (params == null) {
        JSONObject fn = tool.optJSONObject("function");
        if (fn != null) params = fn.optJSONObject("parameters");
      }
      ensureRequiredArray(params);
    }
  }

  private static void ensureRequiredArray(JSONObject schema) throws Exception {
    if (schema == null) return;
    if (("object".equals(schema.optString("type", "")) || schema.has("properties")) && !schema.has("required")) {
      schema.put("required", new JSONArray());
    }
    JSONObject properties = schema.optJSONObject("properties");
    if (properties != null) {
      Iterator<String> keys = properties.keys();
      while (keys.hasNext()) {
        Object child = properties.opt(keys.next());
        if (child instanceof JSONObject) ensureRequiredArray((JSONObject) child);
      }
    }
    Object items = schema.opt("items");
    if (items instanceof JSONObject) ensureRequiredArray((JSONObject) items);
    for (String key : new String[]{"anyOf", "oneOf", "allOf", "prefixItems"}) {
      JSONArray arr = schema.optJSONArray(key);
      if (arr != null) {
        for (int i = 0; i < arr.length(); i++) {
          JSONObject child = arr.optJSONObject(i);
          if (child != null) ensureRequiredArray(child);
        }
      }
    }
    for (String key : new String[]{"$defs", "definitions"}) {
      JSONObject defs = schema.optJSONObject(key);
      if (defs != null) {
        Iterator<String> dk = defs.keys();
        while (dk.hasNext()) {
          JSONObject child = defs.optJSONObject(dk.next());
          if (child != null) ensureRequiredArray(child);
        }
      }
    }
  }

  private String applyWordGuard(JSONObject requestJson, JSONObject options) throws Exception {
    List<Pattern> patterns = new ArrayList<>();
    JSONArray words = options.optJSONArray("words");
    if (words != null) {
      for (int i = 0; i < words.length(); i++) {
        String w = words.optString(i, "");
        if (!w.isEmpty()) patterns.add(Pattern.compile(Pattern.quote(w)));
      }
    }
    JSONArray regexes = options.optJSONArray("patterns");
    if (regexes != null) {
      for (int i = 0; i < regexes.length(); i++) {
        String p = regexes.optString(i, "");
        if (!p.isEmpty()) patterns.add(Pattern.compile(p));
      }
    }
    if (patterns.isEmpty()) return null;
    String mode = options.optString("mode", "reject").toLowerCase(Locale.ROOT);
    boolean replace = mode.equals("replace") || mode.equals("mask");
    String replacement = options.optString("replacement", "***");
    boolean[] found = new boolean[]{false};
    String[] fields = {"input", "messages", "instructions", "prompt"};
    for (String field : fields) {
      if (!requestJson.has(field) || requestJson.isNull(field)) continue;
      Object original = requestJson.opt(field);
      Object rewritten = rewriteStrings(original, patterns, replace, replacement, found);
      if (replace && found[0]) requestJson.put(field, rewritten);
    }
    if (found[0] && !replace) return "请求内容命中敏感词规则";
    return null;
  }

  private static Object rewriteStrings(Object node, List<Pattern> patterns, boolean replace,
                                       String replacement, boolean[] found) throws Exception {
    if (node instanceof String) {
      String value = (String) node;
      for (Pattern p : patterns) {
        Matcher m = p.matcher(value);
        if (m.find()) {
          found[0] = true;
          if (replace) value = m.replaceAll(Matcher.quoteReplacement(replacement));
        }
      }
      return value;
    }
    if (node instanceof JSONArray) {
      JSONArray arr = (JSONArray) node;
      JSONArray out = new JSONArray();
      for (int i = 0; i < arr.length(); i++) {
        out.put(rewriteStrings(arr.opt(i), patterns, replace, replacement, found));
      }
      return out;
    }
    if (node instanceof JSONObject) {
      JSONObject obj = (JSONObject) node;
      JSONObject out = new JSONObject();
      Iterator<String> keys = obj.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        out.put(key, rewriteStrings(obj.opt(key), patterns, replace, replacement, found));
      }
      return out;
    }
    return node;
  }

  // ------------------------------------------------------------------ small helpers

  private void addLog(String level, String message) {
    try {
      JSONObject line = new JSONObject();
      line.put("t", now());
      line.put("level", level);
      line.put("message", message);
      synchronized (logLines) {
        logLines.addLast(line);
        while (logLines.size() > MAX_LOG_LINES) logLines.removeFirst();
      }
    } catch (Exception ignored) { }
  }

  private static String sanitizeHeader(String value) {
    if (value == null) return "";
    return value.replace("\r", "").replace("\n", "");
  }

  private static String readAllText(InputStream in, int limit) throws IOException {
    try {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) >= 0) {
        if (out.size() + n > limit) {
          int room = limit - out.size();
          if (room > 0) out.write(buf, 0, room);
          break;
        }
        out.write(buf, 0, n);
      }
      return new String(out.toByteArray(), StandardCharsets.UTF_8);
    } finally {
      try { in.close(); } catch (Exception ignored) { }
    }
  }

  private static String snippet(String value, int max) {
    if (value == null) return "";
    String v = value.replaceAll("\\s+", " ").trim();
    if (v.length() > max) return v.substring(0, max) + "…";
    return v;
  }

  private static String safeMessage(Throwable e) {
    if (e == null) return "未知错误";
    if (e instanceof SocketTimeoutException) return "请求超时";
    String m = e.getMessage();
    if (m == null || m.trim().isEmpty()) m = e.getClass().getSimpleName();
    return m;
  }

  private static String jsonEscape(String value) {
    if (value == null) return "";
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"': sb.append("\\\""); break;
        case '\\': sb.append("\\\\"); break;
        case '\n': sb.append("\\n"); break;
        case '\r': sb.append("\\r"); break;
        case '\t': sb.append("\\t"); break;
        default:
          if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
          else sb.append(c);
      }
    }
    return sb.toString();
  }

  private static String uid(String prefix) {
    return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
  }

  private static String randomToken() {
    java.security.SecureRandom r = new java.security.SecureRandom();
    byte[] b = new byte[18];
    r.nextBytes(b);
    StringBuilder sb = new StringBuilder("rr_");
    for (byte x : b) sb.append(String.format("%02x", x));
    return sb.toString();
  }

  private static ThreadFactory namedFactory(String prefix, boolean daemon) {
    final AtomicIntegerRef counter = new AtomicIntegerRef();
    return r -> {
      Thread t = new Thread(r, prefix + counter.next());
      t.setDaemon(daemon);
      return t;
    };
  }

  private static final class AtomicIntegerRef {
    private int value = 0;
    synchronized int next() { return ++value; }
  }

  private static long now() {
    return System.currentTimeMillis();
  }

  private static void closeQuietly(Socket socket) {
    try { if (socket != null) socket.close(); } catch (Exception ignored) { }
  }
}
