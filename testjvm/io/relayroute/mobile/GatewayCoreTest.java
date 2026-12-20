package io.relayroute.mobile;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public final class GatewayCoreTest {
  private static final String TOKEN = "test-token";
  private static int passed = 0;

  public static void main(String[] args) throws Exception {
    testStandardBalanceAndBasics();
    testBalanceOrdering();
    testRateLimitCooldownAndQuotaFailover();
    testPreOutputErrorFailsOver();
    testCreatedOnlyFailsOver();
    testPartialStreamDoesNotFailover();
    testManualAliasAndNonStreamErrorObject();
    testChatFallbackStreamingText();
    testChatFallbackToolCalls();
    testChatFallbackNonStreamJson();
    testBalanceFractionRanking();
    testRoutingModes();
    testSessionAffinity();
    testFailOpenWhenAllCooling();
    testUsageEndpointBalance();
    testUsageStatsAndTtft();
    testPluginModelMap();
    testPluginParamOverride();
    testPluginSystemPrompt();
    testPluginRequiredArray();
    testPluginWordGuard();
    testPluginConfigNormalization();
    testGatewayKeyAuthAndNetworkMode();
    testGithubSyncCrypto();
    testIntentRouting();
    testPricingCost();
    testAnthropicMessagesEndpoint();
    testGeminiPassthrough();
    testMcpTools();
    testOAuthTokenExchange();
    System.out.println("ALL TESTS PASSED (" + passed + ")");
  }

  // ------------------------------------------------------------------ tests

  private static void testStandardBalanceAndBasics() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 7.5;
    a.billingAvailable = true;
    GatewayCore core = null;
    try {
      JSONObject provider = provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1");
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider);
      core = startEngine(providers, new JSONArray(), "kA", "sk-A");
      waitForAllBalances(core);

      JSONObject status = core.status();
      JSONObject key = status.getJSONArray("providers").getJSONObject(0).getJSONArray("keys").getJSONObject(0);
      JSONObject bal = key.getJSONObject("balance");
      check(bal.optBoolean("known", false), "standard balance probe should be known");
      check(Math.abs(bal.optDouble("remaining", -1) - 7.5) < 0.01, "remaining should be 7.5, got " + bal);
      check(bal.optString("error", "").isEmpty(), "balance probe should not have error: " + bal.optString("error"));

      HttpResponse models = request(core, "GET", "/v1/models", null, TOKEN);
      check(models.status == 200, "models status");
      check(models.body.contains("\"gpt-6.1\""), "models list includes gpt-6.1: " + models.body);

      HttpResponse unauthorized = request(core, "GET", "/v1/models", null, "wrong");
      check(unauthorized.status == 401, "wrong token must get 401, got " + unauthorized.status);

      HttpResponse missing = request(core, "POST", "/v1/responses",
          "{\"model\":\"no-such-model\",\"input\":\"hi\"}", TOKEN);
      check(missing.status == 404, "unknown model must get 404, got " + missing.status);

      HttpResponse ok = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(ok.status == 200, "responses status " + ok.status + " " + ok.body);
      check(ok.body.contains("hello from A"), "stream answer should come from A: " + ok.body);
      check(a.requests.get() == 1, "A should receive one request");
      check(TOKEN.equals(core.getToken()), "token preserved");
      pass("standard balance + models + auth + stream");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testBalanceOrdering() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    MockRelay c = new MockRelay("C");
    a.balance = 10; b.balance = 5; c.balance = 1;
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pC", "C站", c.baseUrl(), "kC", "账号C", c.balanceUrl(), true, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B", "kC", "sk-C");
      waitForAllBalances(core);
      HttpResponse r1 = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r1.status == 200 && r1.body.contains("hello from A"), "highest balance A should serve: " + r1.body);
      check(a.requests.get() == 1 && b.requests.get() == 0 && c.requests.get() == 0, "only A should be called");

      a.balance = 1; b.balance = 20; c.balance = 5;
      core.refreshBalancesNow();
      Thread.sleep(100);
      HttpResponse r2 = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r2.status == 200 && r2.body.contains("hello from B"), "B with highest balance should serve: " + r2.body);
      check(b.requests.get() == 1, "B called once");
      pass("balance ordering and refresh");
    } finally {
      stop(core, a, b, c);
    }
  }

  private static void testRateLimitCooldownAndQuotaFailover() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    MockRelay c = new MockRelay("C");
    a.balance = 10; b.balance = 5; c.balance = 1;
    a.mode = "429";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pC", "C站", c.baseUrl(), "kC", "账号C", c.balanceUrl(), true, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B", "kC", "sk-C");
      waitForAllBalances(core);

      HttpResponse r1 = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r1.status == 200 && r1.body.contains("hello from B"), "A 429 should fail over to B: " + r1.status + " " + r1.body);
      check(a.requests.get() == 1 && b.requests.get() == 1, "A and B called once");

      HttpResponse r2 = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r2.status == 200 && r2.body.contains("hello from B"), "A should stay cooling: " + r2.body);
      check(a.requests.get() == 1, "A must not be retried while cooling, got " + a.requests.get());
      check(b.requests.get() == 2, "B should serve second request");

      b.mode = "402";
      HttpResponse r3 = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r3.status == 200 && r3.body.contains("hello from C"), "B 402 should fail over to C: " + r3.status + " " + r3.body);
      check(c.requests.get() == 1, "C called once");
      JSONObject status = core.status();
      String stateStr = status.toString();
      check(stateStr.contains("余额不足") || stateStr.contains("余额/额度不足"), "status should record quota exhaustion: " + stateStr.substring(0, Math.min(500, stateStr.length())));
      pass("429 cooldown + 402 quota failover");
    } finally {
      stop(core, a, b, c);
    }
  }

  private static void testPreOutputErrorFailsOver() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 10; b.balance = 5;
    a.mode = "pre_error_stream";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200 && r.body.contains("hello from B"), "pre-output error should fail over to B: " + r.status + " " + r.body);
      check(a.requests.get() == 1 && b.requests.get() == 1, "A and B each called once");
      expectCleanDownstream(r.body, "hello from B");
      pass("SSE error before output fails over");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testCreatedOnlyFailsOver() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 10; b.balance = 5;
    a.mode = "created_only";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200 && r.body.contains("hello from B"), "stream ending before output should fail over to B: " + r.status + " " + r.body);
      check(a.requests.get() == 1 && b.requests.get() == 1, "A and B each called once");
      pass("stream ending before output fails over");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testPartialStreamDoesNotFailover() throws Exception {
    RawPartialRelay a = new RawPartialRelay("A");
    MockRelay b = new MockRelay("B");
    b.billingAvailable = false; // keep balances unknown so configured order wins
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", null, false, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200, "partial stream status should be 200, got " + r.status + " " + r.body);
      check(r.body.contains("partial-A"), "client should get partial content: " + r.body);
      check(b.requests.get() == 0, "must not fail over after output started, B count=" + b.requests.get());

      HttpResponse next = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(next.status == 200 && next.body.contains("hello from B"), "A should be cooling after partial failure: " + next.status + " " + next.body);
      check(b.requests.get() == 1, "B called once on second request");
      pass("partial stream does not fail over mid-stream");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testManualAliasAndNonStreamErrorObject() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 1; b.balance = 10;
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1-alt"));
      JSONArray groups = new JSONArray();
      JSONObject g = new JSONObject();
      g.put("id", "g1");
      g.put("name", "GPT-6.1 池");
      JSONArray members = new JSONArray();
      members.put(new JSONObject().put("providerId", "pA").put("modelId", "gpt-6.1"));
      members.put(new JSONObject().put("providerId", "pB").put("modelId", "gpt-6.1-alt"));
      g.put("members", members);
      groups.put(g);
      core = startEngine(providers, groups, "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);

      HttpResponse models = request(core, "GET", "/v1/models", null, TOKEN);
      check(models.body.contains("group/GPT-6.1 池"), "manual group route key should be listed: " + models.body);
      check(models.body.contains("gpt-6.1-alt"), "auto model from B should be listed: " + models.body);

      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"group/GPT-6.1 池\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200 && r.body.contains("hello from B"), "manual alias with highest balance B should serve: " + r.status + " " + r.body);
      check("gpt-6.1-alt".equals(b.lastModel), "upstream B must receive its real model alias, got " + b.lastModel);
      check("Bearer sk-B".equals(b.lastAuth), "upstream B must receive its own key, got " + b.lastAuth);
      pass("manual alias group + per-station model/key mapping");
    } finally {
      stop(core, a, b, null);
    }

    MockRelay x = new MockRelay("X");
    MockRelay y = new MockRelay("Y");
    x.balance = 10; y.balance = 5;
    x.mode = "ok_error_object";
    y.mode = "ok_json";
    GatewayCore core2 = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pX", "X站", x.baseUrl(), "kX", "账号X", x.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pY", "Y站", y.baseUrl(), "kY", "账号Y", y.balanceUrl(), true, "gpt-6.1"));
      core2 = startEngine(providers, new JSONArray(), "kX", "sk-X", "kY", "sk-Y");
      waitForAllBalances(core2);
      HttpResponse r = request(core2, "POST", "/v1/chat/completions",
          "{\"model\":\"gpt-6.1\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":false}", TOKEN);
      check(r.status == 200 && r.body.contains("json from Y"), "200-with-error-object should fail over to Y: " + r.status + " " + r.body);
      check(x.requests.get() == 1 && y.requests.get() == 1, "X and Y each called once");
      pass("non-stream 200 error object fails over");
    } finally {
      stop(core2, x, y, null);
    }
  }

  private static void testChatFallbackStreamingText() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 10; b.balance = 5;
    a.mode = "only_chat_stream";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      String requestBody = "{\"model\":\"gpt-6.1\",\"instructions\":\"You are Codex.\",\"input\":[{\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\"hi\"}]}],\"stream\":true}";
      HttpResponse r = request(core, "POST", "/v1/responses", requestBody, TOKEN);
      check(r.status == 200, "chat fallback stream status should be 200: " + r.status + " " + r.body);
      check(r.body.contains("response.completed"), "converted stream should have response.completed: " + r.body);
      check(r.body.contains("hello from A"), "converted stream should include A's content: " + r.body);
      check(a.requests.get() == 2, "A should be called for /responses(404) and /chat/completions; got " + a.requests.get());
      check(a.lastPath.endsWith("/chat/completions"), "fallback must use chat/completions, got " + a.lastPath);
      check(b.requests.get() == 0, "B should not be called");
      JSONObject converted = jsonFromSse(r.body);
      check(converted != null, "converted stream should contain parseable SSE JSON");
      check("response.completed".equals(converted.getString("type")), "last event should be response.completed");
      JSONObject response = converted.getJSONObject("response");
      check("completed".equals(response.getString("status")), "response status completed");
      String outputText = response.getJSONArray("output").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text");
      check("hello from A".equals(outputText), "converted output text should match; got " + outputText);
      pass("Responses->Chat fallback streaming text");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testChatFallbackToolCalls() throws Exception {
    MockRelay a = new MockRelay("A");
    a.mode = "chat_tool_stream";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      JSONArray tools = new JSONArray();
      JSONObject tool = new JSONObject();
      tool.put("type", "function");
      tool.put("name", "shell");
      tool.put("description", "run shell");
      tool.put("parameters", new JSONObject().put("type", "object").put("properties", new JSONObject().put("cmd", new JSONObject().put("type", "string"))));
      tools.put(tool);
      JSONObject req = new JSONObject();
      req.put("model", "gpt-6.1");
      req.put("input", "run ls");
      req.put("tools", tools);
      req.put("stream", true);
      core = startEngine(providers, new JSONArray(), "kA", "sk-A");
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses", req.toString(), TOKEN);
      check(r.status == 200, "tool fallback status should be 200: " + r.status + " " + r.body);
      check(r.body.contains("response.function_call_arguments.delta"), "converted stream must emit function argument delta: " + r.body);
      check(r.body.contains("\"type\":\"function_call\""), "converted stream must emit function_call item: " + r.body);
      check(r.body.contains("\"call_id\":\"call_1\""), "converted call_id must be preserved: " + r.body);
      check(r.body.contains("\"name\":\"shell\""), "converted tool name must be preserved: " + r.body);
      JSONObject converted = jsonFromSse(r.body);
      check(converted != null && "response.completed".equals(converted.getString("type")), "stream should finish with response.completed");
      JSONArray output = converted.getJSONObject("response").getJSONArray("output");
      boolean found = false;
      for (int i = 0; i < output.length(); i++) {
        JSONObject item = output.getJSONObject(i);
        if ("function_call".equals(item.optString("type"))) {
          found = true;
          check("shell".equals(item.getString("name")), "function item name shell");
          check("call_1".equals(item.getString("call_id")), "function item call_id call_1");
          check("{\"cmd\":\"ls\"}".equals(item.getString("arguments")), "function arguments preserved; got " + item.getString("arguments"));
        }
      }
      check(found, "response.completed output must contain function_call item");
      pass("Responses->Chat fallback tool calls");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testChatFallbackNonStreamJson() throws Exception {
    MockRelay a = new MockRelay("A");
    a.mode = "only_chat_json";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A");
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":false}", TOKEN);
      check(r.status == 200, "non-stream chat fallback status: " + r.status + " " + r.body);
      JSONObject resp = new JSONObject(r.body);
      check("response".equals(resp.optString("object")), "response object type: " + r.body);
      check("completed".equals(resp.optString("status")), "response status completed: " + r.body);
      String text = resp.getJSONArray("output").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text");
      check("json from A".equals(text), "non-stream converted text should match; got " + text);
      pass("Responses->Chat fallback non-stream JSON");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testBalanceFractionRanking() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.limit = 5; a.balance = 5;       // 100% left of a small plan
    b.limit = 100; b.balance = 10;    // 10% left of a bigger plan (more raw balance)
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", null, false, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200 && r.body.contains("hello from A"),
          "higher remaining fraction A should be chosen over higher raw balance B: " + r.body);
      pass("balance fraction ranking");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testRoutingModes() throws Exception {
    // rotate + order
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 10; b.balance = 10;
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      JSONArray groups = new JSONArray();
      groups.put(makeGroup("rot", "rotate", "off", null, "pA|gpt-6.1", "pB|gpt-6.1"));
      groups.put(makeGroup("ord", "order", "off", null, "pB|gpt-6.1", "pA|gpt-6.1"));
      core = startEngine(providers, groups, "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      String body = "{\"model\":\"group/rot\",\"input\":\"hi\",\"stream\":true}";
      check(request(core, "POST", "/v1/responses", body, TOKEN).body.contains("hello from A"), "rotate 1 -> A");
      check(request(core, "POST", "/v1/responses", body, TOKEN).body.contains("hello from B"), "rotate 2 -> B");
      check(request(core, "POST", "/v1/responses", body, TOKEN).body.contains("hello from A"), "rotate 3 -> A");
      HttpResponse ord = request(core, "POST", "/v1/responses",
          "{\"model\":\"group/ord\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(ord.body.contains("hello from B"), "order should respect member priority B first: " + ord.body);
      pass("routing: rotate + order");
    } finally {
      stop(core, a, b, null);
    }

    // usage (least used first)
    MockRelay c = new MockRelay("C");
    MockRelay d = new MockRelay("D");
    c.balance = 10; d.balance = 10;
    GatewayCore coreUsage = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pC", "C站", c.baseUrl(), "kC", "账号C", c.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pD", "D站", d.baseUrl(), "kD", "账号D", d.balanceUrl(), true, "gpt-6.1"));
      JSONArray groups = new JSONArray();
      groups.put(makeGroup("use", "usage", "off", null, "pC|gpt-6.1", "pD|gpt-6.1"));
      coreUsage = startEngine(providers, groups, "kC", "sk-C", "kD", "sk-D");
      waitForAllBalances(coreUsage);
      String body = "{\"model\":\"group/use\",\"input\":\"hi\",\"stream\":true}";
      check(request(coreUsage, "POST", "/v1/responses", body, TOKEN).body.contains("hello from C"), "usage 1 -> C");
      check(request(coreUsage, "POST", "/v1/responses", body, TOKEN).body.contains("hello from D"), "usage 2 -> D");
      check(request(coreUsage, "POST", "/v1/responses", body, TOKEN).body.contains("hello from C"), "usage 3 -> C");
      pass("routing: least used");
    } finally {
      stop(coreUsage, c, d, null);
    }

    // fast (TTFT)
    MockRelay e = new MockRelay("E");
    MockRelay f = new MockRelay("F");
    e.balance = 10; f.balance = 10;
    e.delayMs = 20; f.delayMs = 150;
    GatewayCore coreFast = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pE", "E站", e.baseUrl(), "kE", "账号E", e.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pF", "F站", f.baseUrl(), "kF", "账号F", f.balanceUrl(), true, "gpt-6.1"));
      JSONArray groups = new JSONArray();
      groups.put(makeGroup("fast", "fast", "off", null, "pE|gpt-6.1", "pF|gpt-6.1"));
      coreFast = startEngine(providers, groups, "kE", "sk-E", "kF", "sk-F");
      waitForAllBalances(coreFast);
      String body = "{\"model\":\"group/fast\",\"input\":\"hi\",\"stream\":true}";
      check(request(coreFast, "POST", "/v1/responses", body, TOKEN).body.contains("hello from E"), "fast explore 1 -> E");
      check(request(coreFast, "POST", "/v1/responses", body, TOKEN).body.contains("hello from F"), "fast explore 2 -> F");
      check(request(coreFast, "POST", "/v1/responses", body, TOKEN).body.contains("hello from E"), "fast should pick faster E: ");
      pass("routing: fastest TTFT");
    } finally {
      stop(coreFast, e, f, null);
    }

    // weight (smooth 3:1)
    MockRelay g = new MockRelay("G");
    MockRelay h = new MockRelay("H");
    g.balance = 10; h.balance = 10;
    GatewayCore coreWeight = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pG", "G站", g.baseUrl(), "kG", "账号G", g.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pH", "H站", h.baseUrl(), "kH", "账号H", h.balanceUrl(), true, "gpt-6.1"));
      JSONObject weights = new JSONObject();
      weights.put("pG|gpt-6.1", 3);
      weights.put("pH|gpt-6.1", 1);
      JSONArray groups = new JSONArray();
      groups.put(makeGroup("wt", "weight", "off", weights, "pG|gpt-6.1", "pH|gpt-6.1"));
      coreWeight = startEngine(providers, groups, "kG", "sk-G", "kH", "sk-H");
      waitForAllBalances(coreWeight);
      String body = "{\"model\":\"group/wt\",\"input\":\"hi\",\"stream\":true}";
      String seq = "";
      for (int i = 0; i < 4; i++) {
        String resp = request(coreWeight, "POST", "/v1/responses", body, TOKEN).body;
        seq += resp.contains("hello from G") ? "G" : (resp.contains("hello from H") ? "H" : "?");
      }
      check("GGHG".equals(seq), "weight 3:1 should produce smooth GGHG, got " + seq);
      pass("routing: smooth weighted 3:1");
    } finally {
      stop(coreWeight, g, h, null);
    }
  }

  private static void testSessionAffinity() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 10; b.balance = 5;
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      JSONArray groups = new JSONArray();
      groups.put(makeGroup("sess", "smart", "session", null, "pA|gpt-6.1", "pB|gpt-6.1"));
      core = startEngine(providers, groups, "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      String body = "{\"model\":\"group/sess\",\"input\":\"hi\",\"stream\":true}";
      Map<String, String> s1 = new HashMap<>();
      s1.put("session_id", "sess-1");
      HttpResponse r1 = request(core, "POST", "/v1/responses", body, TOKEN, s1);
      check(r1.body.contains("hello from A"), "session first request should go to A: " + r1.body);
      a.balance = 1; b.balance = 20;
      core.refreshBalancesNow();
      Thread.sleep(100);
      HttpResponse r2 = request(core, "POST", "/v1/responses", body, TOKEN, s1);
      check(r2.body.contains("hello from A"), "session affinity should keep A even though B has more balance: " + r2.body);
      Map<String, String> s2 = new HashMap<>();
      s2.put("session_id", "sess-2");
      HttpResponse r3 = request(core, "POST", "/v1/responses", body, TOKEN, s2);
      check(r3.body.contains("hello from B"), "new session should go to higher-balance B: " + r3.body);
      a.mode = "429";
      a.retryAfterSec = 30;
      HttpResponse r4 = request(core, "POST", "/v1/responses", body, TOKEN, s1);
      check(r4.body.contains("hello from B"), "cooling affinity seat must be skipped and fail over to B: " + r4.body);
      pass("session affinity (stays=session)");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testFailOpenWhenAllCooling() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 10; b.balance = 10;
    a.mode = "429"; b.mode = "429";
    a.retryAfterSec = 30; b.retryAfterSec = 30;
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", b.balanceUrl(), true, "gpt-6.1"));
      JSONArray groups = new JSONArray();
      groups.put(makeGroup("fo", "smart", "off", null, "pA|gpt-6.1", "pB|gpt-6.1"));
      core = startEngine(providers, groups, "kA", "sk-A", "kB", "sk-B");
      waitForAllBalances(core);
      String body = "{\"model\":\"group/fo\",\"input\":\"hi\",\"stream\":true}";
      HttpResponse r1 = request(core, "POST", "/v1/responses", body, TOKEN);
      check(r1.status == 429, "all 429 should return 429, got " + r1.status + " " + r1.body);
      check(a.requests.get() == 1 && b.requests.get() == 1, "both seats tried once");
      a.mode = "ok_stream";
      HttpResponse r2 = request(core, "POST", "/v1/responses", body, TOKEN);
      check(r2.status == 200 && r2.body.contains("hello from A"),
          "when all seats are cooling, fail-open should probe the earliest-recovering A: " + r2.status + " " + r2.body);
      check(a.requests.get() == 2 && b.requests.get() == 1, "A probed once, B untouched");
      pass("fail-open probe when all cooling");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testUsageEndpointBalance() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    MockRelay c = new MockRelay("C");
    a.billingAvailable = false; a.usageMode = "quota";
    b.billingAvailable = false; b.usageMode = "windows";
    c.billingAvailable = false; c.usageMode = "balance";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      providers.add(provider("pB", "B站", b.baseUrl(), "kB", "账号B", null, false, "gpt-6.1"));
      providers.add(provider("pC", "C站", c.baseUrl(), "kC", "账号C", null, false, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A", "kB", "sk-B", "kC", "sk-C");
      waitForAllBalances(core);
      JSONObject status = core.status();
      JSONObject ba = balanceOf(status, "pA");
      JSONObject bb = balanceOf(status, "pB");
      JSONObject bc = balanceOf(status, "pC");
      check(ba.optBoolean("known", false) && Math.abs(ba.optDouble("remaining", -1) - 70) < 0.01,
          "quota remaining should be 70: " + ba);
      check(Math.abs(ba.optDouble("total", -1) - 100) < 0.01, "quota total 100: " + ba);
      check(bb.optBoolean("known", false) && Math.abs(bb.optDouble("remaining", -1) - 20) < 0.01,
          "windows min fraction should be 20%: " + bb);
      check("percent".equals(bb.optString("unit", "")), "windows unit percent: " + bb);
      check(bc.optBoolean("known", false) && Math.abs(bc.optDouble("remaining", -1) - 12.5) < 0.01,
          "wallet balance should be 12.5: " + bc);
      check("usd".equals(bc.optString("unit", "")), "wallet unit usd: " + bc);
      pass("sub2api /v1/usage balance parsing (quota/windows/wallet)");
    } finally {
      stop(core, a, b, c);
    }
  }

  private static void testUsageStatsAndTtft() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "A站", a.baseUrl(), "kA", "账号A", a.balanceUrl(), true, "gpt-6.1"));
      core = startEngine(providers, new JSONArray(), "kA", "sk-A");
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200, "request ok");
      JSONObject status = core.status();
      JSONObject stats = status.getJSONArray("providers").getJSONObject(0)
          .getJSONArray("keys").getJSONObject(0).getJSONObject("stats");
      check(stats.optInt("requests", 0) == 1, "requests should be 1: " + stats);
      check(stats.optInt("successes", 0) == 1, "successes should be 1: " + stats);
      check(stats.optLong("inputTokens", 0) == 10, "input tokens should be 10: " + stats);
      check(stats.optLong("outputTokens", 0) == 5, "output tokens should be 5: " + stats);
      check(stats.optLong("cachedTokens", 0) == 3, "cached tokens should be 3: " + stats);
      check(stats.optDouble("ttftMs", 0) > 0, "ttftMs should be measured: " + stats);
      JSONObject summary = status.optJSONObject("summary");
      check(summary != null && summary.optLong("inputTokens", 0) == 10, "summary stats should aggregate: " + summary);
      pass("usage token stats + TTFT");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testPluginModelMap() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      JSONObject options = new JSONObject();
      options.put("mapping", new JSONObject().put("alias-model", "gpt-6.1"));
      cfg.put("plugins", plugins(plugin("@magpie-community/middleware-model-map", options)));
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A"));
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"alias-model\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200, "model-map request should succeed: " + r.status + " " + r.body);
      check(r.body.contains("hello from A"), "model-map should route to A: " + r.body);
      check(a.requests.get() == 1, "upstream A should be called once, got " + a.requests.get());
      check(a.lastRequest != null, "mock should record last request");
      check("gpt-6.1".equals(a.lastRequest.optString("model", "")),
          "upstream should receive mapped model gpt-6.1, got " + a.lastRequest.optString("model", ""));
      pass("plugin model-map routes alias to real model");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testPluginParamOverride() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      JSONObject options = new JSONObject();
      options.put("set", new JSONObject().put("temperature", 0.25));
      options.put("delete", new JSONArray().put("top_p"));
      options.put("models", new JSONObject().put("gpt-6.1",
          new JSONObject().put("set", new JSONObject().put("max_tokens", 1234))));
      cfg.put("plugins", plugins(plugin("@magpie-community/middleware-param-override", options)));
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A"));
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"top_p\":0.9,\"stream\":true}", TOKEN);
      check(r.status == 200, "param-override request should succeed: " + r.status + " " + r.body);
      JSONObject sent = a.lastRequest;
      check(sent != null, "mock should record last request");
      check(Math.abs(sent.optDouble("temperature", -1) - 0.25) < 0.0001,
          "temperature should be overridden to 0.25, got " + sent.opt("temperature"));
      check(sent.optInt("max_tokens", -1) == 1234,
          "model rule max_tokens should be 1234, got " + sent.opt("max_tokens"));
      check(!sent.has("top_p"), "top_p should be deleted: " + sent);
      pass("plugin param-override set/delete/models rule");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testPluginSystemPrompt() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      JSONObject options = new JSONObject();
      options.put("prompt", "EXTRA_SYSTEM");
      options.put("mode", "prepend");
      cfg.put("plugins", plugins(plugin("@magpie-community/middleware-system-prompt", options)));
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A"));
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"instructions\":\"BASE\",\"stream\":true}", TOKEN);
      check(r.status == 200, "system-prompt request should succeed: " + r.status + " " + r.body);
      JSONObject sent = a.lastRequest;
      check(sent != null, "mock should record last request");
      String instructions = sent.optString("instructions", "");
      check(instructions.startsWith("EXTRA_SYSTEM"),
          "instructions should start with EXTRA_SYSTEM, got " + instructions);
      check(instructions.contains("BASE"), "instructions should retain BASE, got " + instructions);
      check(instructions.equals("EXTRA_SYSTEM\n\nBASE"),
          "prepend should place EXTRA_SYSTEM before BASE, got " + instructions);
      pass("plugin system-prompt prepend for Responses instructions");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testPluginRequiredArray() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      cfg.put("plugins", plugins(plugin("@magpie-community/middleware-required-array", new JSONObject())));
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A"));
      waitForAllBalances(core);
      JSONObject req = new JSONObject();
      req.put("model", "gpt-6.1");
      req.put("input", "hi");
      req.put("stream", true);
      JSONArray tools = new JSONArray();
      JSONObject tool = new JSONObject();
      tool.put("type", "function");
      tool.put("name", "foo");
      tool.put("parameters", new JSONObject()
          .put("type", "object")
          .put("properties", new JSONObject()
              .put("x", new JSONObject().put("type", "string"))));
      tools.put(tool);
      req.put("tools", tools);
      HttpResponse r = request(core, "POST", "/v1/responses", req.toString(), TOKEN);
      check(r.status == 200, "required-array request should succeed: " + r.status + " " + r.body);
      JSONObject sent = a.lastRequest;
      check(sent != null, "mock should record last request");
      JSONObject params = sent.getJSONArray("tools").getJSONObject(0).getJSONObject("parameters");
      check(params.has("required") && params.getJSONArray("required").length() == 0,
          "tool parameters should get empty required array: " + params);
      JSONObject x = params.getJSONObject("properties").getJSONObject("x");
      check("string".equals(x.optString("type", "")), "x schema should be preserved: " + x);
      check(!x.has("required"), "non-object property x must not get required: " + x);
      pass("plugin required-array adds required:[]");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testPluginWordGuard() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      JSONObject options = new JSONObject();
      options.put("words", new JSONArray().put("badword"));
      options.put("mode", "reject");
      cfg.put("plugins", plugins(plugin("@magpie-community/middleware-word-guard", options)));
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A"));
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"this is badword text\",\"stream\":true}", TOKEN);
      check(r.status == 400, "word-guard reject should return 400, got " + r.status + " " + r.body);
      check(a.requests.get() == 0, "upstream must not be called on reject, got " + a.requests.get());
      pass("plugin word-guard reject blocks request with 400");
    } finally {
      stop(core, a, null, null);
    }

    MockRelay b = new MockRelay("B");
    b.balance = 10;
    GatewayCore core2 = null;
    try {
      JSONObject cfg = baseConfig(provider("pB", "B站", b.baseUrl(), "kB", "账号B", null, false, "gpt-6.1"));
      JSONObject options = new JSONObject();
      options.put("words", new JSONArray().put("badword"));
      options.put("mode", "replace");
      options.put("replacement", "***");
      cfg.put("plugins", plugins(plugin("@magpie-community/middleware-word-guard", options)));
      core2 = startEngineWithConfig(cfg, map("key.kB", "sk-B"));
      waitForAllBalances(core2);
      HttpResponse r = request(core2, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"this is badword text\",\"stream\":true}", TOKEN);
      check(r.status == 200, "word-guard replace should pass through: " + r.status + " " + r.body);
      check(b.requests.get() == 1, "upstream B should be called once, got " + b.requests.get());
      JSONObject sent = b.lastRequest;
      check(sent != null, "mock should record last request");
      String input = sent.optString("input", "");
      check(input.contains("***"), "upstream input should contain replacement ***: " + input);
      check(!input.contains("badword"), "upstream input must not contain badword: " + input);
      pass("plugin word-guard replace masks word upstream");
    } finally {
      stop(core2, b, null, null);
    }
  }

  private static void testPluginConfigNormalization() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      JSONObject p = new JSONObject();
      p.put("package", "@magpie-community/middleware-model-map");
      p.put("options", "{\"mapping\":{\"m\":\"gpt-6.1\"}}");
      JSONArray arr = new JSONArray();
      arr.put(p);
      arr.put(new JSONObject().put("package", "@magpie-community/middleware-model-map"));
      cfg.put("plugins", arr);
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A"));
      JSONObject saved = new JSONObject(core.getConfigJson());
      JSONArray plugins = saved.optJSONArray("plugins");
      check(plugins != null && plugins.length() == 1,
          "plugins should dedupe by package: " + (plugins == null ? "null" : plugins.length()));
      JSONObject po = plugins.getJSONObject(0);
      check("@magpie-community/middleware-model-map".equals(po.optString("package")),
          "plugin package preserved: " + po);
      check("middleware".equals(po.optString("kind")), "default plugin kind middleware: " + po);
      check(po.optBoolean("enabled", false), "plugin should default enabled: " + po);
      check(po.optJSONObject("options") != null, "string options should normalize to JSONObject: " + po);
      pass("plugin config normalization");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testGatewayKeyAuthAndNetworkMode() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      JSONArray gatewayKeys = new JSONArray();
      gatewayKeys.put(new JSONObject().put("id", "g1").put("name", "客户端1").put("enabled", true));
      gatewayKeys.put(new JSONObject().put("id", "g2").put("name", "客户端2").put("enabled", false));
      cfg.put("gatewayKeys", gatewayKeys);
      Map<String, String> secrets = map("key.kA", "sk-A");
      secrets.put("gateway.g1", "gw-secret");
      secrets.put("gateway.g2", "gw-disabled");
      core = startEngineWithConfig(cfg, secrets);
      waitForAllBalances(core);

      JSONObject status = core.status();
      check("local".equals(status.optString("networkMode", "")),
          "default networkMode should be local, got " + status.opt("networkMode"));
      check("127.0.0.1".equals(status.optString("bind", "")),
          "local bind should be 127.0.0.1, got " + status.opt("bind"));
      JSONArray gks = status.optJSONArray("gatewayKeys");
      check(gks != null && gks.length() == 2, "status should list gatewayKeys: " + status);
      JSONObject g1 = gks.getJSONObject(0);
      check("g1".equals(g1.optString("id")), "gateway key id g1: " + g1);
      check("客户端1".equals(g1.optString("name")), "gateway key name preserved: " + g1);
      check(g1.optBoolean("enabled", false), "g1 enabled");
      check(g1.optBoolean("hasKey", false), "g1 should report hasKey true: " + g1);
      JSONObject g2 = gks.getJSONObject(1);
      check(!g2.optBoolean("enabled", true), "g2 disabled in status: " + g2);
      check(g2.optBoolean("hasKey", false), "g2 should report hasKey true: " + g2);

      HttpResponse local = request(core, "GET", "/v1/models", null, TOKEN);
      check(local.status == 200, "local token on loopback without proxy headers should work: " + local.status);

      Map<String, String> xff = new HashMap<>();
      xff.put("X-Forwarded-For", "1.2.3.4");
      HttpResponse proxiedLocal = request(core, "GET", "/v1/models", null, TOKEN, xff);
      check(proxiedLocal.status == 401,
          "local token with X-Forwarded-For must be 401, got " + proxiedLocal.status);

      HttpResponse gwModels = request(core, "GET", "/v1/models", null, "gw-secret", xff);
      check(gwModels.status == 200, "gateway key from proxied loopback should succeed: " + gwModels.status);

      HttpResponse gwResp = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", "gw-secret", xff);
      check(gwResp.status == 200 && gwResp.body.contains("hello from A"),
          "gateway key should serve responses: " + gwResp.status + " " + gwResp.body);

      HttpResponse invalid = request(core, "GET", "/v1/models", null, "not-a-key", xff);
      check(invalid.status == 401, "invalid gateway key must be 401, got " + invalid.status);

      HttpResponse disabled = request(core, "GET", "/v1/models", null, "gw-disabled", xff);
      check(disabled.status == 401, "disabled gateway key must be 401, got " + disabled.status);
      pass("gateway key auth + network mode + status.hasKey");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testGithubSyncCrypto() throws Exception {
    JSONObject secrets = new JSONObject();
    secrets.put("key.kA", "sk-very-secret-value");
    secrets.put("gateway.g1", "gw-secret-value");
    JSONObject blob = GatewayCore.encryptSecrets(secrets, "pass-1234");
    check(blob != null, "encrypted blob should be non-null");
    check(blob.optInt("v", 0) == 1, "blob version should be 1: " + blob);
    check("PBKDF2WithHmacSHA256".equals(blob.optString("kdf", "")),
        "blob kdf should be PBKDF2WithHmacSHA256: " + blob);
    check(blob.optInt("iter", 0) > 0, "blob iter should be positive: " + blob);
    String raw = blob.toString();
    check(!raw.contains("sk-very-secret-value"), "ciphertext must not contain provider secret: " + raw);
    check(!raw.contains("gw-secret-value"), "ciphertext must not contain gateway secret: " + raw);
    JSONObject decrypted = GatewayCore.decryptSecrets(blob, "pass-1234");
    check("sk-very-secret-value".equals(decrypted.optString("key.kA", "")),
        "decrypted provider secret should match: " + decrypted);
    check("gw-secret-value".equals(decrypted.optString("gateway.g1", "")),
        "decrypted gateway secret should match: " + decrypted);
    check(decrypted.similar(secrets), "roundtrip secrets should be similar: " + decrypted);
    boolean wrongThrew = false;
    try {
      GatewayCore.decryptSecrets(blob, "wrong-pass");
    } catch (Exception e) {
      wrongThrew = true;
    }
    check(wrongThrew, "wrong passphrase must throw");
    boolean shortThrew = false;
    try {
      GatewayCore.encryptSecrets(secrets, "abc");
    } catch (Exception e) {
      shortThrew = true;
    }
    check(shortThrew, "short sync passphrase must throw");
    pass("GitHub sync encryptSecrets/decryptSecrets roundtrip + wrong passphrase");
  }

  private static void testIntentRouting() throws Exception {
    MockRelay a = new MockRelay("A");
    MockRelay b = new MockRelay("B");
    a.balance = 10; b.balance = 10;
    a.mode = "classifier_label";
    a.classifierAnswer = "bug";
    GatewayCore core = null;
    try {
      List<JSONObject> providers = new ArrayList<>();
      providers.add(provider("pA", "分类站", a.baseUrl(), "kA", "账号A", null, false, "classifier-model"));
      providers.add(provider("pB", "目标站", b.baseUrl(), "kB", "账号B", null, false, "gpt-target"));
      JSONObject cfg = baseConfig(providers.toArray(new JSONObject[0]));
      JSONArray groups = new JSONArray();
      JSONObject g = new JSONObject();
      g.put("id", "g-intent");
      g.put("name", "intent-router");
      g.put("routing", "smart");
      JSONObject intent = new JSONObject();
      intent.put("enabled", true);
      intent.put("classifier", "classifier-model");
      intent.put("labels", new JSONObject().put("bug", "gpt-target"));
      g.put("intent", intent);
      JSONArray members = new JSONArray();
      members.put(new JSONObject().put("providerId", "pB").put("modelId", "gpt-target"));
      g.put("members", members);
      groups.put(g);
      cfg.put("groups", groups);
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A", "key.kB", "sk-B"));
      waitForAllBalances(core);

      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"group/intent-router\",\"input\":\"I found a crash bug in the app\",\"stream\":true}", TOKEN);
      check(r.status == 200, "intent request should succeed: " + r.status + " " + r.body);
      check(r.body.contains("hello from B"), "intent target B should serve the request: " + r.body);

      check(a.requests.get() == 1, "classifier A should be called once, got " + a.requests.get());
      check(a.lastPath.endsWith("/chat/completions"),
          "classifier should use chat/completions, got " + a.lastPath);
      check(a.lastRequest != null && !a.lastRequest.optBoolean("stream", true),
          "classifier request should be non-stream JSON: " + a.lastRequest);
      check("classifier-model".equals(a.lastModel),
          "classifier should receive classifier-model, got " + a.lastModel);

      check(b.requests.get() == 1, "target B should be called once, got " + b.requests.get());
      check(b.lastPath.endsWith("/responses"), "target should receive /responses, got " + b.lastPath);
      check("gpt-target".equals(b.lastModel),
          "target should receive gpt-target model, got " + b.lastModel);
      check("Bearer sk-B".equals(b.lastAuth),
          "target should use its own key, got " + b.lastAuth);
      check(b.lastRequest != null && b.lastRequest.optString("input", "").contains("crash bug"),
          "target should receive the original request body: " + b.lastRequest);
      pass("intent routing classifies and forwards to target group");
    } finally {
      stop(core, a, b, null);
    }
  }

  private static void testPricingCost() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1"));
      JSONObject pricing = new JSONObject();
      pricing.put("gpt-6.1", new JSONObject().put("input", 10).put("output", 20).put("cached", 5));
      cfg.put("pricing", pricing);
      core = startEngineWithConfig(cfg, map("key.kA", "sk-A"));
      waitForAllBalances(core);
      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200, "pricing request should succeed: " + r.status + " " + r.body);

      double expected = 0.000185;
      JSONObject status = waitForStats(core, 1);
      JSONObject summary = status.optJSONObject("summary");
      check(summary != null, "status should include summary");
      check(Math.abs(summary.optDouble("cost", -1) - expected) < 1e-9,
          "summary cost should be " + expected + ", got " + summary.opt("cost"));
      JSONObject keyStats = status.getJSONArray("providers").getJSONObject(0)
          .getJSONArray("keys").getJSONObject(0).getJSONObject("stats");
      check(Math.abs(keyStats.optDouble("cost", -1) - expected) < 1e-9,
          "key stats cost should be " + expected + ", got " + keyStats.opt("cost"));

      boolean foundGroupCost = false;
      JSONArray groups = status.optJSONArray("groups");
      for (int i = 0; groups != null && i < groups.length(); i++) {
        JSONObject g = groups.optJSONObject(i);
        if (g == null || !"gpt-6.1".equals(g.optString("routeKey", ""))) continue;
        JSONObject member = g.optJSONArray("members").optJSONObject(0);
        if (member != null) {
          check(Math.abs(member.optDouble("cost", -1) - expected) < 1e-9,
              "group member cost should be " + expected + ", got " + member.opt("cost"));
          foundGroupCost = true;
        }
      }
      check(foundGroupCost, "status groups should expose member cost");
      pass("pricing cost computation (input/output/cached)");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testAnthropicMessagesEndpoint() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    a.mode = "anthropic_stream";
    GatewayCore core = null;
    try {
      core = startEngineWithConfig(
          baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1")),
          map("key.kA", "sk-A"));
      waitForAllBalances(core);
      Map<String, String> headers = new HashMap<>();
      headers.put("x-api-key", TOKEN);
      String body = "{\"model\":\"gpt-6.1\",\"max_tokens\":64," +
          "\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"stream\":true}";
      HttpResponse r = request(core, "POST", "/v1/messages", body, null, headers);
      check(r.status == 200, "anthropic messages status: " + r.status + " " + r.body);
      check(r.body.contains("hello anthropic"), "response should contain anthropic text: " + r.body);
      check(r.body.contains("event: message_stop"), "response should forward message_stop event: " + r.body);
      check(a.requests.get() == 1, "upstream should receive one messages request, got " + a.requests.get());
      check(a.lastPath.endsWith("/messages"), "upstream path should be /messages, got " + a.lastPath);
      check(a.lastRequest != null && "gpt-6.1".equals(a.lastRequest.optString("model", "")),
          "upstream should receive model gpt-6.1: " + a.lastRequest);

      Map<String, String> goog = new HashMap<>();
      goog.put("x-goog-api-key", TOKEN);
      HttpResponse models = request(core, "GET", "/v1/models", null, null, goog);
      check(models.status == 200, "x-goog-api-key auth should be accepted: " + models.status);
      pass("/v1/messages Anthropic stream pass-through + x-api-key + x-goog-api-key auth");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testGeminiPassthrough() throws Exception {
    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      core = startEngineWithConfig(
          baseConfig(provider("pA", "A站", a.baseUrl(), "kA", "账号A", null, false, "gpt-6.1")),
          map("key.kA", "sk-A"));
      waitForAllBalances(core);

      Map<String, String> goog = new HashMap<>();
      goog.put("x-goog-api-key", TOKEN);
      String genBody = "{\"contents\":[{\"parts\":[{\"text\":\"hi\"}]}]}";
      HttpResponse r = request(core, "POST", "/v1beta/models/gpt-6.1:generateContent",
          genBody, null, goog);
      check(r.status == 200, "gemini generateContent status: " + r.status + " " + r.body);
      check(r.body.contains("gemini hi"), "gemini response text should pass through: " + r.body);
      check(a.lastPath.endsWith("/v1beta/models/gpt-6.1:generateContent"),
          "upstream should receive gemini path, got " + a.lastPath);
      check("sk-A".equals(a.lastGoogKey),
          "upstream should receive provider key in x-goog-api-key, got " + a.lastGoogKey);

      JSONObject status = waitForStats(core, 1);
      JSONObject keyStats = status.getJSONArray("providers").getJSONObject(0)
          .getJSONArray("keys").getJSONObject(0).getJSONObject("stats");
      check(keyStats.optLong("inputTokens", 0) == 4,
          "gemini promptTokenCount should record inputTokens 4, got " + keyStats);
      check(keyStats.optLong("outputTokens", 0) == 3,
          "gemini candidatesTokenCount should record outputTokens 3, got " + keyStats);
      check(keyStats.optLong("totalTokens", 0) == 7,
          "gemini totalTokenCount should record totalTokens 7, got " + keyStats);

      String streamBody = "{\"contents\":[{\"parts\":[{\"text\":\"hi\"}]}]}";
      HttpResponse s = request(core, "POST",
          "/v1beta/models/gpt-6.1:streamGenerateContent?key=" + TOKEN, streamBody, null);
      check(s.status == 200, "gemini streamGenerateContent status: " + s.status + " " + s.body);
      check(s.body.contains("gem hi"), "gemini stream response should pass through: " + s.body);
      pass("Gemini pass-through generateContent/streamGenerateContent + usage + query key auth");
    } finally {
      stop(core, a, null, null);
    }
  }

  private static void testMcpTools() throws Exception {
    final java.util.concurrent.atomic.AtomicReference<String> lastSearchBody =
        new java.util.concurrent.atomic.AtomicReference<>("");
    HttpServer mockServer = HttpServer.create(
        new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    final int mockPort = mockServer.getAddress().getPort();
    mockServer.createContext("/", new HttpHandler() {
      @Override public void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        byte[] bytes;
        if (path.equals("/search")) {
          lastSearchBody.set(readAll(ex.getRequestBody()));
          bytes = "{\"results\":[{\"title\":\"T\",\"url\":\"https://e.com\",\"content\":\"S\"}]}"
              .getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        } else {
          bytes = "<html><body><h1>Hi</h1><script>x</script>World</body></html>"
              .getBytes(StandardCharsets.UTF_8);
          ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        }
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
      }
    });
    mockServer.setExecutor(Executors.newCachedThreadPool(r -> {
      Thread t = new Thread(r, "mcp-mock-http");
      t.setDaemon(true);
      return t;
    }));
    mockServer.start();

    GatewayCore core = null;
    try {
      JSONObject cfg = baseConfig();
      JSONObject toolsCfg = new JSONObject();
      toolsCfg.put("searchProvider", "tavily");
      toolsCfg.put("searchBaseUrl", "http://127.0.0.1:" + mockPort + "/search");
      cfg.put("tools", toolsCfg);
      core = startEngineWithConfig(cfg, map("tools.searchKey", "k"));

      HttpResponse init = request(core, "POST", "/mcp",
          "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}", TOKEN);
      check(init.status == 200, "mcp initialize status: " + init.status + " " + init.body);
      JSONObject initJson = new JSONObject(init.body);
      JSONObject initResult = initJson.optJSONObject("result");
      check(initResult != null && initResult.optJSONObject("serverInfo") != null,
          "mcp initialize should return serverInfo: " + init.body);
      check("RelayRoute Magpie".equals(initResult.getJSONObject("serverInfo").optString("name")),
          "serverInfo name should be RelayRoute Magpie: " + initResult);

      HttpResponse note = request(core, "POST", "/mcp",
          "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", TOKEN);
      check(note.status == 202 || note.status == 200,
          "mcp notification should be 202 (or 200), got " + note.status);

      HttpResponse list = request(core, "POST", "/mcp",
          "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}", TOKEN);
      check(list.status == 200, "mcp tools/list status: " + list.status + " " + list.body);
      check(list.body.contains("\"web_search\""), "tools/list should include web_search: " + list.body);
      check(list.body.contains("\"web_fetch\""), "tools/list should include web_fetch: " + list.body);

      JSONObject fetchParams = new JSONObject();
      fetchParams.put("name", "web_fetch");
      fetchParams.put("arguments", new JSONObject().put("url", "http://127.0.0.1:" + mockPort + "/"));
      JSONObject fetchRpc = new JSONObject();
      fetchRpc.put("jsonrpc", "2.0");
      fetchRpc.put("id", 3);
      fetchRpc.put("method", "tools/call");
      fetchRpc.put("params", fetchParams);
      HttpResponse fetch = request(core, "POST", "/mcp", fetchRpc.toString(), TOKEN);
      check(fetch.status == 200, "mcp web_fetch status: " + fetch.status + " " + fetch.body);
      JSONObject fetchJson = new JSONObject(fetch.body);
      String fetchText = fetchJson.getJSONObject("result").getJSONArray("content")
          .getJSONObject(0).getString("text");
      check(fetchText.contains("Hi") && fetchText.contains("World"),
          "web_fetch text should contain Hi and World: " + fetchText);
      check(!fetchText.contains("x"), "web_fetch should strip script content: " + fetchText);

      JSONObject searchParams = new JSONObject();
      searchParams.put("name", "web_search");
      searchParams.put("arguments", new JSONObject().put("query", "hello").put("max_results", 3));
      JSONObject searchRpc = new JSONObject();
      searchRpc.put("jsonrpc", "2.0");
      searchRpc.put("id", 4);
      searchRpc.put("method", "tools/call");
      searchRpc.put("params", searchParams);
      HttpResponse search = request(core, "POST", "/mcp", searchRpc.toString(), TOKEN);
      check(search.status == 200, "mcp web_search status: " + search.status + " " + search.body);
      JSONObject searchJson = new JSONObject(search.body);
      String searchText = searchJson.getJSONObject("result").getJSONArray("content")
          .getJSONObject(0).getString("text");
      check(searchText.contains("\"title\":\"T\""), "web_search should include title T: " + searchText);
      check(searchText.contains("https://e.com"), "web_search should include url: " + searchText);
      check(searchText.contains("\"snippet\":\"S\""), "web_search should include snippet S: " + searchText);
      check(lastSearchBody.get().contains("\"api_key\":\"k\""),
          "web_search request should include search key: " + lastSearchBody.get());
      pass("MCP initialize/notifications/tools/list/web_fetch/web_search");
    } finally {
      stop(core);
      try { mockServer.stop(0); } catch (Exception ignored) { }
    }
  }

  private static void testOAuthTokenExchange() throws Exception {
    final java.util.concurrent.atomic.AtomicReference<String> lastTokenBody =
        new java.util.concurrent.atomic.AtomicReference<>("");
    final AtomicInteger tokenCalls = new AtomicInteger();
    HttpServer tokenServer = HttpServer.create(
        new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
    final int tokenPort = tokenServer.getAddress().getPort();
    tokenServer.createContext("/token", new HttpHandler() {
      @Override public void handle(HttpExchange ex) throws IOException {
        String form = readAll(ex.getRequestBody());
        lastTokenBody.set(form);
        tokenCalls.incrementAndGet();
        String resp;
        if (form.contains("grant_type=refresh_token")) {
          resp = "{\"access_token\":\"tok-new\",\"refresh_token\":\"ref-2\",\"expires_in\":3600,\"token_type\":\"Bearer\"}";
        } else {
          resp = "{\"access_token\":\"tok-abc\",\"refresh_token\":\"ref-1\",\"expires_in\":3600,\"token_type\":\"Bearer\"}";
        }
        byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
      }
    });
    tokenServer.setExecutor(Executors.newCachedThreadPool(r -> {
      Thread t = new Thread(r, "oauth-mock-token");
      t.setDaemon(true);
      return t;
    }));
    tokenServer.start();

    MockRelay a = new MockRelay("A");
    a.balance = 10;
    GatewayCore core = null;
    try {
      JSONObject p = new JSONObject();
      p.put("id", "pX");
      p.put("name", "X站");
      p.put("baseUrl", a.baseUrl());
      p.put("enabled", true);
      p.put("authMode", "oauth");
      JSONObject oauth = new JSONObject();
      oauth.put("authorizeUrl", "http://127.0.0.1:" + tokenPort + "/auth");
      oauth.put("tokenUrl", "http://127.0.0.1:" + tokenPort + "/token");
      oauth.put("clientId", "cid");
      oauth.put("redirectUri", "io.relayroute.mobile://oauth");
      oauth.put("usePkce", true);
      p.put("oauth", oauth);
      p.put("keys", new JSONArray());
      JSONArray models = new JSONArray();
      models.put(new JSONObject().put("id", "gpt-6.1").put("label", "gpt-6.1"));
      p.put("models", models);
      JSONObject cfg = baseConfig(p);
      MemoryStore store = new MemoryStore();
      core = startEngineWithConfig(cfg, new HashMap<String, String>(), store);

      String authorizeUrl = core.oauthStart("pX");
      check(authorizeUrl != null && authorizeUrl.contains("code_challenge="),
          "oauthStart should include PKCE code_challenge: " + authorizeUrl);
      check(authorizeUrl.contains("code_challenge_method=S256"),
          "oauthStart should use S256 code challenge: " + authorizeUrl);
      check(authorizeUrl.contains("client_id=cid"), "oauthStart should include client_id: " + authorizeUrl);
      check(authorizeUrl.contains("state="), "oauthStart should include state: " + authorizeUrl);
      String state = "";
      int q = authorizeUrl.indexOf('?');
      if (q >= 0) {
        for (String part : authorizeUrl.substring(q + 1).split("&")) {
          int eq = part.indexOf('=');
          if (eq > 0 && "state".equals(part.substring(0, eq))) {
            state = URLDecoder.decode(part.substring(eq + 1), "UTF-8");
          }
        }
      }
      check(!state.isEmpty(), "state should be parseable from authorize URL");

      JSONObject cb = core.oauthHandleCallback("the-code", state);
      check(cb.optBoolean("ok", false), "oauth callback should return ok: " + cb);
      check("pX".equals(cb.optString("providerId", "")), "callback providerId should be pX: " + cb);
      check("tok-abc".equals(store.getSecret("key.oauth_pX")),
          "secret key.oauth_pX should hold access token: " + store.getSecret("key.oauth_pX"));
      String storedRaw = store.getSecret("oauth.pX");
      check(storedRaw != null && !storedRaw.isEmpty(), "secret oauth.pX should be stored");
      JSONObject stored = new JSONObject(storedRaw);
      check("tok-abc".equals(stored.optString("access_token", "")),
          "oauth.pX access_token should be tok-abc: " + stored);
      check("ref-1".equals(stored.optString("refresh_token", "")),
          "oauth.pX refresh_token should be ref-1: " + stored);
      check(tokenCalls.get() == 1, "token endpoint should be called once for auth code");
      String authForm = lastTokenBody.get();
      check(authForm.contains("grant_type=authorization_code"),
          "token exchange should use authorization_code grant: " + authForm);
      check(authForm.contains("code=the-code"), "token exchange should send code: " + authForm);
      check(authForm.contains("code_verifier="), "PKCE code_verifier should be sent: " + authForm);
      check(authForm.contains("client_id=cid"), "client_id should be sent: " + authForm);

      HttpResponse r = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r.status == 200 && r.body.contains("hello from A"),
          "oauth-backed request should succeed: " + r.status + " " + r.body);
      check("Bearer tok-abc".equals(a.lastAuth),
          "upstream should receive Bearer access token, got " + a.lastAuth);

      JSONObject refreshed = core.oauthRefresh("pX");
      check(refreshed.optBoolean("ok", false), "oauthRefresh should return ok: " + refreshed);
      check("tok-new".equals(store.getSecret("key.oauth_pX")),
          "refresh should update key.oauth_pX: " + store.getSecret("key.oauth_pX"));
      JSONObject stored2 = new JSONObject(store.getSecret("oauth.pX"));
      check("tok-new".equals(stored2.optString("access_token", "")),
          "refresh should update access_token: " + stored2);
      check("ref-2".equals(stored2.optString("refresh_token", "")),
          "refresh should update refresh_token: " + stored2);
      String refreshForm = lastTokenBody.get();
      check(refreshForm.contains("grant_type=refresh_token"),
          "refresh should send refresh_token grant: " + refreshForm);
      check(refreshForm.contains("refresh_token=ref-1"),
          "refresh should send stored refresh_token: " + refreshForm);
      check(tokenCalls.get() == 2, "token endpoint should be called twice, got " + tokenCalls.get());

      HttpResponse r2 = request(core, "POST", "/v1/responses",
          "{\"model\":\"gpt-6.1\",\"input\":\"hi\",\"stream\":true}", TOKEN);
      check(r2.status == 200 && r2.body.contains("hello from A"),
          "request after refresh should succeed: " + r2.status + " " + r2.body);
      check("Bearer tok-new".equals(a.lastAuth),
          "upstream should receive refreshed token, got " + a.lastAuth);

      JSONObject pStatus = core.status().getJSONArray("providers").getJSONObject(0);
      JSONObject oauthStatus = pStatus.optJSONObject("oauth");
      check(oauthStatus != null && oauthStatus.optBoolean("connected", false),
          "status should report oauth connected: " + pStatus);
      check(oauthStatus.optBoolean("hasRefresh", false),
          "status should report oauth hasRefresh: " + oauthStatus);
      pass("OAuth PKCE start/callback/token use/refresh");
    } finally {
      stop(core, a, null);
      try { tokenServer.stop(0); } catch (Exception ignored) { }
    }
  }

  // ------------------------------------------------------------------ helpers

  private static JSONObject baseConfig(JSONObject... providers) throws Exception {
    JSONObject cfg = new JSONObject();
    cfg.put("port", freePort());
    cfg.put("token", TOKEN);
    cfg.put("balanceRefreshSec", 15);
    JSONArray provs = new JSONArray();
    for (JSONObject p : providers) provs.put(p);
    cfg.put("providers", provs);
    cfg.put("groups", new JSONArray());
    return cfg;
  }

  private static JSONObject plugin(String pkg, JSONObject options) throws Exception {
    JSONObject p = new JSONObject();
    p.put("package", pkg);
    p.put("enabled", true);
    p.put("options", options);
    return p;
  }

  private static JSONArray plugins(JSONObject... items) {
    JSONArray arr = new JSONArray();
    for (JSONObject item : items) arr.put(item);
    return arr;
  }

  private static Map<String, String> map(String... pairs) {
    Map<String, String> m = new HashMap<>();
    for (int i = 0; i + 1 < pairs.length; i += 2) m.put(pairs[i], pairs[i + 1]);
    return m;
  }

  private static GatewayCore startEngineWithConfig(JSONObject cfg, Map<String, String> secrets) throws Exception {
    return startEngineWithConfig(cfg, secrets, new MemoryStore());
  }

  private static GatewayCore startEngineWithConfig(JSONObject cfg, Map<String, String> secrets,
                                                   MemoryStore store) throws Exception {
    JSONObject copy = new JSONObject(cfg.toString());
    if (!copy.has("port")) copy.put("port", freePort());
    if (!copy.has("token")) copy.put("token", TOKEN);
    store.config = copy.toString();
    if (secrets != null) {
      for (Map.Entry<String, String> e : secrets.entrySet()) {
        store.putSecret(e.getKey(), e.getValue());
      }
    }
    GatewayCore core = new GatewayCore(store);
    core.start();
    return core;
  }

  private static JSONObject balanceOf(JSONObject status, String providerId) {
    JSONArray provs = status.optJSONArray("providers");
    for (int i = 0; provs != null && i < provs.length(); i++) {
      JSONObject p = provs.optJSONObject(i);
      if (p != null && providerId.equals(p.optString("id"))) {
        JSONObject k = p.optJSONArray("keys").optJSONObject(0);
        return k == null ? new JSONObject() : k.optJSONObject("balance");
      }
    }
    return new JSONObject();
  }

  private static JSONObject makeGroup(String name, String routing, String stays, JSONObject weights, String... members) throws Exception {
    JSONObject g = new JSONObject();
    g.put("id", "g-" + name);
    g.put("name", name);
    g.put("routing", routing);
    g.put("stays", stays);
    if (weights != null) g.put("weights", weights);
    JSONArray arr = new JSONArray();
    for (String spec : members) {
      int idx = spec.indexOf('|');
      if (idx <= 0) continue;
      arr.put(new JSONObject().put("providerId", spec.substring(0, idx)).put("modelId", spec.substring(idx + 1)));
    }
    g.put("members", arr);
    return g;
  }

  private static JSONObject jsonFromSse(String body) {
    JSONObject last = null;
    for (String line : body.split("\n")) {
      String t = line.trim();
      if (!t.startsWith("data:")) continue;
      String payload = t.substring(5).trim();
      if (payload.isEmpty() || payload.equals("[DONE]")) continue;
      try { last = new JSONObject(payload); } catch (Exception ignored) { }
    }
    return last;
  }

  private static void expectCleanDownstream(String body, String marker) {
    check(!body.contains("\"error\""), "client should not see upstream error object: " + body);
    check(body.contains("response.completed"), "client should receive complete stream from one station: " + body);
    check(body.indexOf(marker) >= 0, "client should see marker " + marker);
  }

  private static JSONObject provider(String id, String name, String baseUrl, String keyId, String keyName,
                                     String balanceUrl, boolean customBalance, String... models) throws Exception {
    JSONObject p = new JSONObject();
    p.put("id", id);
    p.put("name", name);
    p.put("baseUrl", baseUrl);
    p.put("enabled", true);
    if (customBalance && balanceUrl != null) {
      p.put("balanceUrl", balanceUrl);
      p.put("balancePath", "data.balance");
    }
    JSONArray keys = new JSONArray();
    keys.put(new JSONObject().put("id", keyId).put("name", keyName).put("enabled", true));
    p.put("keys", keys);
    JSONArray modelArray = new JSONArray();
    for (String model : models) modelArray.put(new JSONObject().put("id", model).put("label", model));
    p.put("models", modelArray);
    return p;
  }

  private static GatewayCore startEngine(List<JSONObject> providers, JSONArray groups, String... keyPairs) throws Exception {
    MemoryStore store = new MemoryStore();
    JSONObject cfg = new JSONObject();
    cfg.put("port", freePort());
    cfg.put("token", TOKEN);
    cfg.put("balanceRefreshSec", 15);
    JSONArray provs = new JSONArray();
    for (JSONObject p : providers) provs.put(p);
    cfg.put("providers", provs);
    cfg.put("groups", groups);
    store.config = cfg.toString();
    for (int i = 0; i + 1 < keyPairs.length; i += 2) {
      store.putSecret("key." + keyPairs[i], keyPairs[i + 1]);
    }
    GatewayCore core = new GatewayCore(store);
    core.start();
    return core;
  }

  private static void waitForAllBalances(GatewayCore core) throws Exception {
    long deadline = System.currentTimeMillis() + 6000;
    while (System.currentTimeMillis() < deadline) {
      JSONObject st = core.status();
      JSONArray provs = st.optJSONArray("providers");
      boolean allTried = true;
      boolean anyTried = false;
      if (provs == null) { allTried = false; }
      else {
        for (int i = 0; i < provs.length(); i++) {
          JSONObject p = provs.optJSONObject(i);
          JSONArray keys = p == null ? null : p.optJSONArray("keys");
          if (keys == null) { allTried = false; continue; }
          for (int k = 0; k < keys.length(); k++) {
            JSONObject ko = keys.optJSONObject(k);
            JSONObject bal = ko == null ? null : ko.optJSONObject("balance");
            if (bal == null || bal.optLong("triedAt", 0) <= 0) allTried = false;
            else anyTried = true;
          }
        }
      }
      if (allTried && anyTried) return;
      Thread.sleep(50);
    }
    throw new AssertionError("timed out waiting for balance probes");
  }

  private static JSONObject waitForStats(GatewayCore core, int minRequests) throws Exception {
    long deadline = System.currentTimeMillis() + 3000;
    JSONObject status = core.status();
    while (System.currentTimeMillis() < deadline) {
      JSONArray provs = status.optJSONArray("providers");
      JSONObject prov = provs == null ? null : provs.optJSONObject(0);
      JSONArray keys = prov == null ? null : prov.optJSONArray("keys");
      JSONObject key = keys == null ? null : keys.optJSONObject(0);
      JSONObject stats = key == null ? null : key.optJSONObject("stats");
      if (stats != null && stats.optInt("requests", 0) >= minRequests) return status;
      Thread.sleep(20);
      status = core.status();
    }
    return status;
  }

  private static HttpResponse request(GatewayCore core, String method, String path, String body, String token) throws Exception {
    return request(core, method, path, body, token, null);
  }

  private static HttpResponse request(GatewayCore core, String method, String path, String body, String token,
                                      Map<String, String> extraHeaders) throws Exception {
    HttpURLConnection conn = null;
    try {
      URL url = new URL("http://127.0.0.1:" + core.getPort() + path);
      conn = (HttpURLConnection) url.openConnection();
      conn.setRequestMethod(method);
      conn.setConnectTimeout(5000);
      conn.setReadTimeout(15000);
      if (token != null) conn.setRequestProperty("Authorization", "Bearer " + token);
      conn.setRequestProperty("Accept", "text/event-stream, application/json");
      if (extraHeaders != null) {
        for (Map.Entry<String, String> e : extraHeaders.entrySet()) conn.setRequestProperty(e.getKey(), e.getValue());
      }
      if (body != null) {
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
      }
      int status = conn.getResponseCode();
      InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
      String text = "";
      if (in != null) {
        try (InputStream s = in) {
          ByteArrayOutputStream out = new ByteArrayOutputStream();
          byte[] buf = new byte[4096];
          int n;
          while ((n = s.read(buf)) >= 0) out.write(buf, 0, n);
          text = new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
      }
      HttpResponse r = new HttpResponse();
      r.status = status;
      r.body = text;
      r.contentType = conn.getContentType();
      return r;
    } finally {
      if (conn != null) conn.disconnect();
    }
  }

  private static boolean freePortOpen(int port) {
    try (Socket s = new Socket("127.0.0.1", port)) {
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  private static int freePort() throws Exception {
    try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
      return socket.getLocalPort();
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) throw new AssertionError(message);
  }

  private static void pass(String name) {
    passed++;
    System.out.println("PASS " + name);
  }

  private static void stop(GatewayCore core, AutoCloseable... closeables) {
    if (core != null) {
      try { core.stop(); } catch (Exception ignored) { }
    }
    for (AutoCloseable c : closeables) {
      if (c == null) continue;
      try { c.close(); } catch (Exception ignored) { }
    }
  }

  private static String readAll(InputStream in) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[4096];
    int n;
    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
    return new String(out.toByteArray(), StandardCharsets.UTF_8);
  }

  private static final class HttpResponse {
    int status;
    String body;
    String contentType;
  }

  private static final class MockRelay implements AutoCloseable {
    final String label;
    final HttpServer server;
    final int port;
    final AtomicInteger requests = new AtomicInteger();
    volatile String mode = "ok_stream";
    volatile double balance = 10;
    volatile int limit = 100;
    volatile boolean billingAvailable = true;
    volatile String usageMode = "";
    volatile int delayMs = 0;
    volatile int retryAfterSec = 1;
    volatile String lastModel = "";
    volatile String lastAuth = "";
    volatile String lastPath = "";
    volatile JSONObject lastRequest;
    volatile String classifierAnswer = "bug";
    volatile String lastGoogKey = "";

    MockRelay(String label) throws Exception {
      this.label = label;
      this.server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
      this.port = server.getAddress().getPort();
      server.setExecutor(Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "mock-relay-" + label);
        t.setDaemon(true);
        return t;
      }));
      server.createContext("/", this::handle);
      server.start();
    }

    String baseUrl() { return "http://127.0.0.1:" + port + "/v1"; }
    String balanceUrl() { return "http://127.0.0.1:" + port + "/balance"; }

    private void handle(HttpExchange ex) throws IOException {
      String path = ex.getRequestURI().getPath();
      if (path.equals("/balance")) {
        sendJson(ex, 200, "{\"data\":{\"balance\":" + balance + "}}");
        return;
      }
      if (path.equals("/v1/dashboard/billing/subscription")) {
        if (!billingAvailable) { sendJson(ex, 404, "{\"error\":\"no billing\"}"); return; }
        sendJson(ex, 200, "{\"hard_limit_usd\":" + limit + "}");
        return;
      }
      if (path.equals("/v1/dashboard/billing/usage")) {
        if (!billingAvailable) { sendJson(ex, 404, "{\"error\":\"no billing\"}"); return; }
        long cents = Math.round(Math.max(0, limit - balance) * 100.0);
        sendJson(ex, 200, "{\"total_usage\":" + cents + "}");
        return;
      }
      if (path.equals("/v1/usage")) {
        if (usageMode.equals("quota")) {
          sendJson(ex, 200, "{\"quota\":{\"limit\":100,\"used\":30,\"remaining\":70}}");
        } else if (usageMode.equals("balance")) {
          sendJson(ex, 200, "{\"balance\":12.5}");
        } else if (usageMode.equals("windows")) {
          sendJson(ex, 200, "{\"rate_limits\":{\"5h\":{\"limit\":100,\"used\":80},\"7d\":{\"limit\":100,\"used\":20}}}");
        } else {
          sendJson(ex, 404, "{\"error\":\"no usage\"}");
        }
        return;
      }
      if (path.equals("/v1/models")) {
        sendJson(ex, 200, "{\"object\":\"list\",\"data\":[{\"id\":\"gpt-6.1\"}]}");
        return;
      }
      if (path.startsWith("/v1beta/models/")) {
        String body = readAll(ex.getRequestBody());
        lastPath = path;
        requests.incrementAndGet();
        JSONObject req;
        try { req = new JSONObject(body); } catch (Exception e) { req = new JSONObject(); }
        lastRequest = req;
        lastGoogKey = ex.getRequestHeaders().getFirst("x-goog-api-key");
        if (path.endsWith(":streamGenerateContent")) {
          sendSse(ex, "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"gem hi\"}]}}]}\n\n");
        } else {
          sendJson(ex, 200, "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"gemini hi\"}]}}]," +
              "\"usageMetadata\":{\"promptTokenCount\":4,\"candidatesTokenCount\":3,\"totalTokenCount\":7}}");
        }
        return;
      }
      if (path.endsWith("/responses") || path.endsWith("/chat/completions") || path.endsWith("/messages")) {
        String body = readAll(ex.getRequestBody());
        lastPath = path;
        requests.incrementAndGet();
        JSONObject req;
        try { req = new JSONObject(body); } catch (Exception e) { req = new JSONObject(); }
        lastRequest = req;
        lastModel = req.optString("model", "");
        lastAuth = ex.getRequestHeaders().getFirst("Authorization");
        boolean isChat = path.endsWith("/chat/completions");
        if (path.endsWith("/messages")) {
          if (mode.equals("anthropic_stream")) {
            sendSse(ex, "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"gpt-6.1\"}}\n\n" +
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"hello anthropic\"}}\n\n" +
                "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":3}}\n\n" +
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n");
          } else {
            sendJson(ex, 200, "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"text\",\"text\":\"hello anthropic\"}]}");
          }
          return;
        }
        if (mode.equals("classifier_label")) {
          if (isChat) {
            String answer = classifierAnswer == null || classifierAnswer.isEmpty() ? "bug" : classifierAnswer;
            sendJson(ex, 200, "{\"id\":\"c\",\"object\":\"chat.completion\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"" + answer + "\"},\"finish_reason\":\"stop\"}]}");
            return;
          }
        }
        if (mode.equals("only_chat_stream") || mode.equals("only_chat_json") || mode.equals("chat_tool_stream")) {
          if (!isChat) {
            sendJson(ex, 404, "{\"error\":{\"message\":\"Invalid URL (POST /v1/responses)\"}}");
            return;
          }
          if (mode.equals("chat_tool_stream")) {
            sendSse(ex, "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\",\"type\":\"function\",\"function\":{\"name\":\"shell\",\"arguments\":\"{\\\"cmd\\\":\\\"ls\\\"}\"}}]},\"finish_reason\":null}]}\n\n" +
                "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\n" +
                "data: [DONE]\n\n");
            return;
          }
          if (mode.equals("only_chat_json")) {
            sendJson(ex, 200, "{\"id\":\"c\",\"object\":\"chat.completion\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"json from " + label + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}");
            return;
          }
          sendSse(ex, "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello from " + label + "\"},\"finish_reason\":null}]}\n\ndata: [DONE]\n\n");
          return;
        }
        if (mode.equals("429")) {
          ex.getResponseHeaders().set("Retry-After", String.valueOf(retryAfterSec));
          sendJson(ex, 429, "{\"error\":{\"message\":\"rate limit exceeded\"}}");
          return;
        }
        if (mode.equals("402")) {
          sendJson(ex, 402, "{\"error\":{\"message\":\"insufficient quota\"}}");
          return;
        }
        if (mode.equals("500")) {
          sendJson(ex, 500, "{\"error\":{\"message\":\"upstream blew up\"}}");
          return;
        }
        if (mode.equals("ok_error_object")) {
          sendJson(ex, 200, "{\"error\":{\"message\":\"upstream returned error object\"}}");
          return;
        }
        if (mode.equals("ok_json")) {
          if (isChat) {
            sendJson(ex, 200, "{\"id\":\"c\",\"object\":\"chat.completion\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"json from " + label + "\"},\"finish_reason\":\"stop\"}]}");
          } else {
            sendJson(ex, 200, "{\"id\":\"r\",\"object\":\"response\",\"status\":\"completed\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"json from " + label + "\"}]}]}");
          }
          return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        if (mode.equals("pre_error_stream")) {
          sendSse(ex, "event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"r\"}}\n\n" +
              "event: error\ndata: {\"type\":\"error\",\"error\":{\"message\":\"rate limit exceeded\"}}\n\n");
          return;
        }
        if (mode.equals("created_only")) {
          sendSse(ex, "event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"r\",\"status\":\"in_progress\"}}\n\n");
          return;
        }
        if (isChat) {
          if (delayMs > 0) { try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { } }
          sendSse(ex, "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hello from " + label + "\"},\"finish_reason\":null}]}\n\n" +
              "data: {\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"choices\":[],\"usage\":{\"prompt_tokens\":7,\"completion_tokens\":2,\"total_tokens\":9,\"prompt_tokens_details\":{\"cached_tokens\":1}}}\n\n" +
              "data: [DONE]\n\n");
        } else {
          if (delayMs > 0) { try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { } }
          sendSse(ex, "event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"r\",\"status\":\"in_progress\"}}\n\n" +
              "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"hello from " + label + "\"}\n\n" +
              "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"r\",\"status\":\"completed\",\"usage\":{\"input_tokens\":10,\"output_tokens\":5,\"total_tokens\":15,\"input_tokens_details\":{\"cached_tokens\":3}}}}\n\n");
        }
        return;
      }
      sendJson(ex, 404, "{\"error\":\"not found\"}");
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
      byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
      ex.sendResponseHeaders(status, bytes.length);
      try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private static void sendSse(HttpExchange ex, String sse) throws IOException {
      ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
      ex.sendResponseHeaders(200, 0);
      try (OutputStream os = ex.getResponseBody()) { os.write(sse.getBytes(StandardCharsets.UTF_8)); }
    }

    @Override public void close() {
      try { server.stop(0); } catch (Exception ignored) { }
    }
  }

  /** Raw socket relay that sends one SSE content delta and then closes without finishing the chunked response. */
  private static final class RawPartialRelay implements AutoCloseable {
    final ServerSocket serverSocket;
    final int port;
    final AtomicInteger requests = new AtomicInteger();
    volatile boolean running = true;

    RawPartialRelay(String label) throws Exception {
      serverSocket = new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));
      port = serverSocket.getLocalPort();
      Thread t = new Thread(() -> {
        while (running) {
          try {
            Socket s = serverSocket.accept();
            handle(s);
          } catch (Exception e) {
            if (!running) break;
          }
        }
      }, "raw-partial-" + label);
      t.setDaemon(true);
      t.start();
    }

    String baseUrl() { return "http://127.0.0.1:" + port + "/v1"; }

    private void handle(Socket socket) {
      try (Socket s = socket) {
        s.setSoTimeout(5000);
        InputStream in = s.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
          int b = in.read();
          if (b < 0) return;
          head.write(b);
          if (b == '\r' || b == '\n') {
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') state = 4;
            else state = 0;
          } else state = 0;
        }
        String headers = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = headers.split("\r\n");
        String[] reqLine = lines[0].split(" ");
        String path = reqLine.length > 1 ? reqLine[1] : "/";
        int contentLength = 0;
        for (String line : lines) {
          if (line.toLowerCase().startsWith("content-length:")) {
            try { contentLength = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim()); } catch (Exception ignored) { }
          }
        }
        byte[] body = new byte[contentLength];
        int read = 0;
        while (read < contentLength) {
          int n = in.read(body, read, contentLength - read);
          if (n < 0) break;
          read += n;
        }
        OutputStream out = s.getOutputStream();
        if (path.contains("/responses")) {
          requests.incrementAndGet();
          String payload = "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"partial-A\"}\n\n";
          String headResp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n";
          out.write(headResp.getBytes(StandardCharsets.ISO_8859_1));
          byte[] data = payload.getBytes(StandardCharsets.UTF_8);
          out.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
          out.write(data);
          out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
          // Close without the final 0-length chunk: premature stream end.
        } else {
          String resp = "HTTP/1.1 404 Not Found\r\nContent-Type: application/json\r\nContent-Length: 22\r\nConnection: close\r\n\r\n{\"error\":\"not found\"}";
          out.write(resp.getBytes(StandardCharsets.ISO_8859_1));
          out.flush();
        }
      } catch (Exception ignored) {
      }
    }

    @Override public void close() {
      running = false;
      try { serverSocket.close(); } catch (Exception ignored) { }
    }
  }
}
