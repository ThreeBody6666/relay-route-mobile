package io.relayroute.mobile;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class MemoryStore implements GatewayStore {
  public volatile String config = "";
  public volatile String state = "";
  public final Map<String, String> secrets = new ConcurrentHashMap<>();

  @Override public String loadConfig() { return config; }
  @Override public void saveConfig(String json) { config = json; }
  @Override public String loadState() { return state; }
  @Override public void saveState(String json) { state = json; }
  @Override public boolean hasSecret(String id) { return secrets.containsKey(id); }
  @Override public String getSecret(String id) { return secrets.getOrDefault(id, ""); }
  @Override public boolean putSecret(String id, String value) { secrets.put(id, value); return true; }
  @Override public boolean removeSecret(String id) { secrets.remove(id); return true; }
}
