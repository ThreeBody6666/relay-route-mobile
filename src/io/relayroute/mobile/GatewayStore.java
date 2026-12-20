package io.relayroute.mobile;

public interface GatewayStore {
  String loadConfig();
  void saveConfig(String json);
  String loadState();
  void saveState(String json);
  boolean hasSecret(String id);
  String getSecret(String id);
  boolean putSecret(String id, String value);
  boolean removeSecret(String id);
}
