package io.relayroute.mobile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Best-effort bridge between the OpenAI Responses API (used by Codex) and the
 * older Chat Completions API used by some relay stations.
 *
 * The gateway prefers native /v1/responses pass-through and only falls back to
 * this converter when an upstream reports that /responses is not available.
 */
final class ResponsesChatBridge {
  private ResponsesChatBridge() { }

  // ------------------------------------------------------------------ request: Responses -> Chat Completions

  static JSONObject toChatRequest(JSONObject req) throws JSONException {
    JSONObject chat = new JSONObject();
    boolean stream = req.optBoolean("stream", false);
    chat.put("stream", stream);
    if (stream) {
      JSONObject streamOptions = new JSONObject();
      streamOptions.put("include_usage", true);
      chat.put("stream_options", streamOptions);
    }

    JSONArray messages = new JSONArray();
    String instructions = req.optString("instructions", "");
    if (!instructions.isEmpty()) {
      JSONObject sys = new JSONObject();
      sys.put("role", "system");
      sys.put("content", instructions);
      messages.put(sys);
    }

    Object input = req.opt("input");
    if (input instanceof String) {
      JSONObject user = new JSONObject();
      user.put("role", "user");
      user.put("content", input);
      messages.put(user);
    } else if (input instanceof JSONArray) {
      JSONArray items = (JSONArray) input;
      for (int i = 0; i < items.length(); i++) {
        Object raw = items.opt(i);
        if (raw instanceof String) {
          JSONObject user = new JSONObject();
          user.put("role", "user");
          user.put("content", raw);
          messages.put(user);
          continue;
        }
        if (!(raw instanceof JSONObject)) continue;
        JSONObject item = (JSONObject) raw;
        String type = item.optString("type", "");
        if (type.isEmpty() || type.equals("message")) {
          messages.put(messageFromItem(item));
        } else if (type.equals("function_call") || type.equals("custom_tool_call") || type.equals("local_shell_call")) {
          addToolCallMessage(messages, item);
        } else if (type.equals("function_call_output") || type.equals("custom_tool_call_output") || type.equals("local_shell_call_output")) {
          JSONObject tool = new JSONObject();
          tool.put("role", "tool");
          tool.put("tool_call_id", item.optString("call_id", ""));
          tool.put("content", contentText(item.opt("output")));
          messages.put(tool);
        }
        // reasoning items cannot be carried across APIs and are skipped.
      }
    }
    chat.put("messages", messages);

    Object toolsRaw = req.opt("tools");
    if (toolsRaw instanceof JSONArray) {
      JSONArray tools = new JSONArray();
      JSONArray arr = (JSONArray) toolsRaw;
      for (int i = 0; i < arr.length(); i++) {
        Object t = arr.opt(i);
        if (!(t instanceof JSONObject)) continue;
        JSONObject tool = (JSONObject) t;
        String type = tool.optString("type", "function");
        String name = tool.optString("name", "");
        if (name.isEmpty()) continue;
        if (!type.equals("function") && !type.equals("custom")) continue;
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("description", tool.optString("description", ""));
        if (tool.has("parameters") && tool.opt("parameters") instanceof JSONObject) {
          fn.put("parameters", tool.opt("parameters"));
        } else if (type.equals("custom")) {
          JSONObject params = new JSONObject();
          params.put("type", "object");
          JSONObject props = new JSONObject();
          JSONObject inputProp = new JSONObject();
          inputProp.put("type", "string");
          props.put("input", inputProp);
          params.put("properties", props);
          params.put("required", new JSONArray().put("input"));
          fn.put("parameters", params);
        }
        JSONObject ct = new JSONObject();
        ct.put("type", "function");
        ct.put("function", fn);
        tools.put(ct);
      }
      if (tools.length() > 0) chat.put("tools", tools);
    }

    Object toolChoice = req.opt("tool_choice");
    if (toolChoice instanceof String) {
      chat.put("tool_choice", toolChoice);
    } else if (toolChoice instanceof JSONObject) {
      JSONObject tc = (JSONObject) toolChoice;
      String name = tc.optString("name", "");
      if (name.isEmpty()) {
        JSONObject nested = tc.optJSONObject("function");
        if (nested != null) name = nested.optString("name", "");
      }
      if (!name.isEmpty()) {
        JSONObject out = new JSONObject();
        out.put("type", "function");
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        out.put("function", fn);
        chat.put("tool_choice", out);
      }
    }

    if (req.has("max_output_tokens") && !req.isNull("max_output_tokens")) {
      chat.put("max_tokens", req.opt("max_output_tokens"));
    }
    for (String key : new String[]{"temperature", "top_p", "parallel_tool_calls", "user", "seed"}) {
      if (req.has(key) && !req.isNull(key)) chat.put(key, req.opt(key));
    }
    if (req.has("reasoning") && req.opt("reasoning") instanceof JSONObject) {
      JSONObject reasoning = (JSONObject) req.opt("reasoning");
      String effort = reasoning.optString("effort", "");
      if (!effort.isEmpty()) chat.put("reasoning_effort", effort);
    }
    return chat;
  }

  private static JSONObject messageFromItem(JSONObject item) throws JSONException {
    JSONObject msg = new JSONObject();
    String role = item.optString("role", "user");
    if (role.equals("developer")) role = "system";
    msg.put("role", role);
    msg.put("content", convertContent(item.opt("content")));
    return msg;
  }

  private static Object convertContent(Object content) throws JSONException {
    if (content == null || content == JSONObject.NULL) return "";
    if (content instanceof String) return content;
    StringBuilder text = new StringBuilder();
    JSONArray partsOut = new JSONArray();
    boolean hasNonText = false;
    if (content instanceof JSONArray) {
      JSONArray arr = (JSONArray) content;
      for (int i = 0; i < arr.length(); i++) {
        Object raw = arr.opt(i);
        if (raw instanceof String) { text.append((String) raw); continue; }
        if (!(raw instanceof JSONObject)) continue;
        JSONObject part = (JSONObject) raw;
        String type = part.optString("type", "");
        if (type.equals("input_image") || type.equals("image_url")) {
          hasNonText = true;
          String url = part.optString("image_url", "");
          Object iu = part.opt("image_url");
          if (iu instanceof JSONObject) url = ((JSONObject) iu).optString("url", url);
          JSONObject chatPart = new JSONObject();
          chatPart.put("type", "image_url");
          JSONObject iuObj = new JSONObject();
          iuObj.put("url", url);
          chatPart.put("image_url", iuObj);
          partsOut.put(chatPart);
        } else if (type.equals("input_audio") || type.equals("audio")) {
          hasNonText = true;
          partsOut.put(part);
        } else {
          String t = part.optString("text", part.optString("content", ""));
          if (!t.isEmpty()) text.append(t);
        }
      }
    } else {
      text.append(contentText(content));
    }
    if (hasNonText) {
      JSONObject textPart = new JSONObject();
      textPart.put("type", "text");
      textPart.put("text", text.toString());
      JSONArray all = new JSONArray();
      all.put(textPart);
      for (int i = 0; i < partsOut.length(); i++) all.put(partsOut.opt(i));
      return all;
    }
    return text.toString();
  }

  private static void addToolCallMessage(JSONArray messages, JSONObject item) throws JSONException {
    JSONObject last = messages.length() > 0 ? messages.optJSONObject(messages.length() - 1) : null;
    if (last == null || !"assistant".equals(last.optString("role")) || !(last.opt("tool_calls") instanceof JSONArray)) {
      last = new JSONObject();
      last.put("role", "assistant");
      last.put("content", JSONObject.NULL);
      last.put("tool_calls", new JSONArray());
      messages.put(last);
    }
    JSONObject tc = new JSONObject();
    tc.put("id", item.optString("call_id", item.optString("id", "call_" + messages.length())));
    tc.put("type", "function");
    JSONObject fn = new JSONObject();
    fn.put("name", item.optString("name", "tool"));
    Object args = item.opt("arguments");
    if (args == null || args == JSONObject.NULL) args = item.optString("input", "{}");
    fn.put("arguments", args instanceof String ? args : args.toString());
    tc.put("function", fn);
    last.getJSONArray("tool_calls").put(tc);
  }

  // ------------------------------------------------------------------ response: Chat -> Responses (non-stream)

  static JSONObject chatToResponses(JSONObject chat, String model) throws JSONException {
    String id = newId("resp");
    long created = System.currentTimeMillis() / 1000;
    JSONArray output = new JSONArray();
    JSONObject choice = firstChoice(chat);
    JSONObject message = choice == null ? null : choice.optJSONObject("message");
    String text = message == null ? "" : contentText(message.opt("content"));
    JSONArray toolCalls = message == null ? null : message.optJSONArray("tool_calls");
    if (message != null && (!text.isEmpty() || toolCalls == null || toolCalls.length() == 0)) {
      output.put(messageItem(newId("msg"), "completed", text));
    }
    if (toolCalls != null) {
      for (int i = 0; i < toolCalls.length(); i++) {
        JSONObject tc = toolCalls.optJSONObject(i);
        if (tc == null) continue;
        JSONObject fn = tc.optJSONObject("function");
        String callId = tc.optString("id", "call_" + i);
        String name = fn == null ? "tool" : fn.optString("name", "tool");
        String args = fn == null ? "" : fn.optString("arguments", "");
        output.put(functionCallItem(newId("fc"), "completed", callId, name, args));
      }
    }
    JSONObject resp = responseObject(id, created, model, "completed", output, usageFromChat(chat));
    return resp;
  }

  private static JSONObject firstChoice(JSONObject chat) {
    JSONArray choices = chat.optJSONArray("choices");
    if (choices == null || choices.length() == 0) return null;
    return choices.optJSONObject(0);
  }

  private static String contentText(Object content) {
    if (content == null || content == JSONObject.NULL) return "";
    if (content instanceof String) return (String) content;
    StringBuilder sb = new StringBuilder();
    if (content instanceof JSONArray) {
      JSONArray arr = (JSONArray) content;
      for (int i = 0; i < arr.length(); i++) {
        Object raw = arr.opt(i);
        if (raw instanceof String) { sb.append((String) raw); continue; }
        if (raw instanceof JSONObject) {
          JSONObject part = (JSONObject) raw;
          sb.append(part.optString("text", part.optString("content", "")));
        }
      }
    } else {
      sb.append(content);
    }
    return sb.toString();
  }

  private static JSONObject messageItem(String id, String status, String text) throws JSONException {
    JSONObject item = new JSONObject();
    item.put("id", id);
    item.put("type", "message");
    item.put("status", status);
    item.put("role", "assistant");
    JSONArray content = new JSONArray();
    JSONObject part = new JSONObject();
    part.put("type", "output_text");
    part.put("text", text == null ? "" : text);
    part.put("annotations", new JSONArray());
    content.put(part);
    item.put("content", content);
    return item;
  }

  private static JSONObject functionCallItem(String id, String status, String callId, String name, String arguments) throws JSONException {
    JSONObject item = new JSONObject();
    item.put("id", id);
    item.put("type", "function_call");
    item.put("status", status);
    item.put("call_id", callId);
    item.put("name", name == null ? "" : name);
    item.put("arguments", arguments == null ? "" : arguments);
    return item;
  }

  private static JSONObject usageFromChat(JSONObject chat) throws JSONException {
    JSONObject u = chat.optJSONObject("usage");
    if (u == null) return new JSONObject();
    JSONObject out = new JSONObject();
    int prompt = u.optInt("prompt_tokens", 0);
    int completion = u.optInt("completion_tokens", 0);
    out.put("input_tokens", prompt);
    out.put("output_tokens", completion);
    out.put("total_tokens", u.optInt("total_tokens", prompt + completion));
    JSONObject inDetails = new JSONObject();
    JSONObject promptDetails = u.optJSONObject("prompt_tokens_details");
    inDetails.put("cached_tokens", promptDetails == null ? 0 : promptDetails.optInt("cached_tokens", 0));
    out.put("input_tokens_details", inDetails);
    JSONObject outDetails = new JSONObject();
    JSONObject completionDetails = u.optJSONObject("completion_tokens_details");
    outDetails.put("reasoning_tokens", completionDetails == null ? 0 : completionDetails.optInt("reasoning_tokens", 0));
    out.put("output_tokens_details", outDetails);
    return out;
  }

  private static JSONObject responseObject(String id, long created, String model, String status,
                                           JSONArray output, JSONObject usage) throws JSONException {
    JSONObject r = new JSONObject();
    r.put("id", id);
    r.put("object", "response");
    r.put("created_at", created);
    r.put("status", status);
    r.put("error", JSONObject.NULL);
    r.put("incomplete_details", JSONObject.NULL);
    r.put("instructions", JSONObject.NULL);
    r.put("max_output_tokens", JSONObject.NULL);
    r.put("model", model == null ? "" : model);
    r.put("output", output == null ? new JSONArray() : output);
    r.put("parallel_tool_calls", true);
    r.put("previous_response_id", JSONObject.NULL);
    JSONObject reasoning = new JSONObject();
    reasoning.put("effort", JSONObject.NULL);
    reasoning.put("summary", JSONObject.NULL);
    r.put("reasoning", reasoning);
    r.put("store", false);
    r.put("temperature", JSONObject.NULL);
    JSONObject text = new JSONObject();
    JSONObject format = new JSONObject();
    format.put("type", "text");
    text.put("format", format);
    r.put("text", text);
    r.put("tool_choice", "auto");
    r.put("tools", new JSONArray());
    r.put("top_p", JSONObject.NULL);
    r.put("truncation", "disabled");
    r.put("usage", usage == null || usage.length() == 0 ? JSONObject.NULL : usage);
    r.put("user", JSONObject.NULL);
    r.put("metadata", new JSONObject());
    return r;
  }

  private static String newId(String prefix) {
    return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
  }

  // ------------------------------------------------------------------ streaming converter

  static final class StreamConverter {
    private final String model;
    private final String responseId = newId("resp");
    private final long createdAt = System.currentTimeMillis() / 1000;
    private final StringBuilder text = new StringBuilder();
    private final JSONArray outputItems = new JSONArray();
    private final Map<Integer, ToolState> tools = new TreeMap<>();
    private int sequence = 0;
    private int nextOutputIndex = 0;
    private boolean messageStarted = false;
    private boolean messageDone = false;
    private String messageId = newId("msg");
    private int messageOutputIndex = -1;
    private JSONObject usage = null;
    boolean hasOutput = false;
    boolean sawFinish = false;
    boolean sawDone = false;
    String error = null;
    private boolean finished = false;

    private static final class ToolState {
      int chatIndex;
      String callId;
      String name;
      final StringBuilder arguments = new StringBuilder();
      String itemId;
      int outputIndex;
      boolean added;
    }

    StreamConverter(String model) {
      this.model = model == null ? "" : model;
    }

    JSONObject usageObject() {
      return usage;
    }

    void start(OutputStream out) throws IOException {
      try {
        JSONObject created = new JSONObject();
        created.put("type", "response.created");
        created.put("sequence_number", sequence++);
        created.put("response", responseObject(responseId, createdAt, model, "in_progress", new JSONArray(), null));
        writeEvent(out, "response.created", created);
        JSONObject progress = new JSONObject();
        progress.put("type", "response.in_progress");
        progress.put("sequence_number", sequence++);
        progress.put("response", responseObject(responseId, createdAt, model, "in_progress", new JSONArray(), null));
        writeEvent(out, "response.in_progress", progress);
      } catch (JSONException e) {
        error = e.getMessage() == null ? "转换出错" : e.getMessage();
      }
    }

    void feed(String payload, OutputStream out) throws IOException {
      if (finished || payload == null) return;
      String trimmed = payload.trim();
      if (trimmed.isEmpty()) return;
      if (trimmed.equals("[DONE]")) { sawDone = true; return; }
      JSONObject chunk;
      try {
        chunk = new JSONObject(trimmed);
      } catch (Exception e) {
        return;
      }
      Object err = chunk.opt("error");
      if (err != null && err != JSONObject.NULL) {
        String m = err instanceof JSONObject ? ((JSONObject) err).optString("message", err.toString()) : String.valueOf(err);
        error = m;
        return;
      }
      if (chunk.has("usage") && chunk.opt("usage") instanceof JSONObject) {
        usage = chunk.optJSONObject("usage");
      }
      JSONArray choices = chunk.optJSONArray("choices");
      if (choices == null || choices.length() == 0) return;
      JSONObject choice = choices.optJSONObject(0);
      if (choice == null) return;
      JSONObject delta = choice.optJSONObject("delta");
      if (delta == null) delta = choice.optJSONObject("message");
      if (delta != null) {
        String content = delta.optString("content", "");
        if (!content.isEmpty()) {
          ensureMessageStarted(out);
          text.append(content);
          emitTextDelta(out, content);
          hasOutput = true;
        }
        JSONArray toolCalls = delta.optJSONArray("tool_calls");
        if (toolCalls != null) {
          for (int i = 0; i < toolCalls.length(); i++) {
            JSONObject tc = toolCalls.optJSONObject(i);
            if (tc == null) continue;
            int idx = tc.optInt("index", i);
            ToolState ts = tools.get(idx);
            JSONObject fn = tc.optJSONObject("function");
            if (ts == null) {
              ts = new ToolState();
              ts.chatIndex = idx;
              ts.callId = tc.optString("id", "");
              if (ts.callId.isEmpty()) ts.callId = "call_" + idx + "_" + System.currentTimeMillis();
              ts.name = fn == null ? "" : fn.optString("name", "");
              if (ts.name.isEmpty()) ts.name = "tool";
              ts.itemId = newId("fc");
              ts.outputIndex = nextOutputIndex++;
              tools.put(idx, ts);
              ensureToolAdded(ts, out);
              hasOutput = true;
            } else if (ts.name.equals("tool") && fn != null && !fn.optString("name", "").isEmpty()) {
              ts.name = fn.optString("name", "");
            }
            if (fn != null) {
              String argsDelta = fn.optString("arguments", "");
              if (!argsDelta.isEmpty()) {
                ensureToolAdded(ts, out);
                ts.arguments.append(argsDelta);
                try {
                  JSONObject ev = new JSONObject();
                  ev.put("type", "response.function_call_arguments.delta");
                  ev.put("sequence_number", sequence++);
                  ev.put("item_id", ts.itemId);
                  ev.put("output_index", ts.outputIndex);
                  ev.put("delta", argsDelta);
                  writeEvent(out, "response.function_call_arguments.delta", ev);
                } catch (JSONException ignored) { }
                hasOutput = true;
              }
            }
          }
        }
      }
      String finish = choice.optString("finish_reason", "");
      if (!finish.isEmpty() && !finish.equals("null")) sawFinish = true;
    }

    void finish(OutputStream out) throws IOException {
      if (finished) return;
      finished = true;
      try {
        if (messageStarted && !messageDone) {
          emitTextDone(out);
        }
        for (ToolState ts : new ArrayList<>(tools.values())) {
          if (!ts.added) ensureToolAdded(ts, out);
          JSONObject argsDone = new JSONObject();
          argsDone.put("type", "response.function_call_arguments.done");
          argsDone.put("sequence_number", sequence++);
          argsDone.put("item_id", ts.itemId);
          argsDone.put("output_index", ts.outputIndex);
          argsDone.put("arguments", ts.arguments.toString());
          writeEvent(out, "response.function_call_arguments.done", argsDone);
          JSONObject item = functionCallItem(ts.itemId, "completed", ts.callId, ts.name, ts.arguments.toString());
          JSONObject done = new JSONObject();
          done.put("type", "response.output_item.done");
          done.put("sequence_number", sequence++);
          done.put("output_index", ts.outputIndex);
          done.put("item", item);
          writeEvent(out, "response.output_item.done", done);
          outputItems.put(item);
        }
        boolean normal = sawFinish || sawDone;
        if (error != null && !hasOutput) {
          emitFailed(out, error);
        } else if (!normal) {
          emitFailed(out, "上游 Chat 流提前结束");
        } else {
          JSONObject completed = new JSONObject();
          completed.put("type", "response.completed");
          completed.put("sequence_number", sequence++);
          completed.put("response", responseObject(responseId, createdAt, model, "completed", outputItems, usageFromChatObject(usage)));
          writeEvent(out, "response.completed", completed);
        }
      } catch (JSONException e) {
        emitFailed(out, e.getMessage() == null ? "转换出错" : e.getMessage());
      }
    }

    private void emitFailed(OutputStream out, String message) throws IOException {
      try {
        JSONObject err = new JSONObject();
        err.put("message", message);
        err.put("type", "relayroute_chat_bridge_error");
        JSONObject resp = responseObject(responseId, createdAt, model, "failed", outputItems, null);
        resp.put("error", err);
        JSONObject failed = new JSONObject();
        failed.put("type", "response.failed");
        failed.put("sequence_number", sequence++);
        failed.put("response", resp);
        writeEvent(out, "response.failed", failed);
      } catch (JSONException ignored) { }
    }

    private void ensureMessageStarted(OutputStream out) throws IOException {
      if (messageStarted) return;
      messageStarted = true;
      messageOutputIndex = nextOutputIndex++;
      try {
        JSONObject added = new JSONObject();
        added.put("type", "response.output_item.added");
        added.put("sequence_number", sequence++);
        added.put("output_index", messageOutputIndex);
        added.put("item", messageItem(messageId, "in_progress", ""));
        writeEvent(out, "response.output_item.added", added);
        JSONObject partAdded = new JSONObject();
        partAdded.put("type", "response.content_part.added");
        partAdded.put("sequence_number", sequence++);
        partAdded.put("item_id", messageId);
        partAdded.put("output_index", messageOutputIndex);
        partAdded.put("content_index", 0);
        JSONObject part = new JSONObject();
        part.put("type", "output_text");
        part.put("text", "");
        part.put("annotations", new JSONArray());
        partAdded.put("part", part);
        writeEvent(out, "response.content_part.added", partAdded);
      } catch (JSONException ignored) { }
    }

    private void emitTextDelta(OutputStream out, String delta) throws IOException {
      try {
        JSONObject ev = new JSONObject();
        ev.put("type", "response.output_text.delta");
        ev.put("sequence_number", sequence++);
        ev.put("item_id", messageId);
        ev.put("output_index", messageOutputIndex);
        ev.put("content_index", 0);
        ev.put("delta", delta);
        writeEvent(out, "response.output_text.delta", ev);
      } catch (JSONException ignored) { }
    }

    private void emitTextDone(OutputStream out) throws IOException {
      messageDone = true;
      try {
        String full = text.toString();
        JSONObject done = new JSONObject();
        done.put("type", "response.output_text.done");
        done.put("sequence_number", sequence++);
        done.put("item_id", messageId);
        done.put("output_index", messageOutputIndex);
        done.put("content_index", 0);
        done.put("text", full);
        writeEvent(out, "response.output_text.done", done);
        JSONObject partDone = new JSONObject();
        partDone.put("type", "response.content_part.done");
        partDone.put("sequence_number", sequence++);
        partDone.put("item_id", messageId);
        partDone.put("output_index", messageOutputIndex);
        partDone.put("content_index", 0);
        JSONObject part = new JSONObject();
        part.put("type", "output_text");
        part.put("text", full);
        part.put("annotations", new JSONArray());
        partDone.put("part", part);
        writeEvent(out, "response.content_part.done", partDone);
        JSONObject item = messageItem(messageId, "completed", full);
        JSONObject itemDone = new JSONObject();
        itemDone.put("type", "response.output_item.done");
        itemDone.put("sequence_number", sequence++);
        itemDone.put("output_index", messageOutputIndex);
        itemDone.put("item", item);
        writeEvent(out, "response.output_item.done", itemDone);
        outputItems.put(item);
      } catch (JSONException ignored) { }
    }

    private void ensureToolAdded(ToolState ts, OutputStream out) throws IOException {
      if (ts.added) return;
      ts.added = true;
      try {
        JSONObject added = new JSONObject();
        added.put("type", "response.output_item.added");
        added.put("sequence_number", sequence++);
        added.put("output_index", ts.outputIndex);
        added.put("item", functionCallItem(ts.itemId, "in_progress", ts.callId, ts.name, ""));
        writeEvent(out, "response.output_item.added", added);
      } catch (JSONException ignored) { }
    }

    private static JSONObject usageFromChatObject(JSONObject u) throws JSONException {
      if (u == null) return null;
      return usageFromChat(new JSONObject().put("usage", u));
    }

    private static void writeEvent(OutputStream out, String name, JSONObject data) throws IOException {
      String s = "event: " + name + "\ndata: " + data.toString() + "\n\n";
      out.write(s.getBytes(StandardCharsets.UTF_8));
    }
  }
}
