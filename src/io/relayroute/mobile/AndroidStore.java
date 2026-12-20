package io.relayroute.mobile;

import android.content.Context;
import android.content.SharedPreferences;

/** SharedPreferences + Keystore implementation used by the Android app. */
public final class AndroidStore implements GatewayStore {
  private static final String PREFS = "relayroute_gateway_v2";
  private final SharedPreferences prefs;
  private final Vault vault;

  public AndroidStore(Context context) {
    Context app = context.getApplicationContext();
    this.prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    this.vault = new Vault(app);
  }

  @Override
  public String loadConfig() {
    return prefs.getString("config", "");
  }

  @Override
  public void saveConfig(String json) {
    prefs.edit().putString("config", json).commit();
  }

  @Override
  public String loadState() {
    return prefs.getString("state", "");
  }

  @Override
  public void saveState(String json) {
    prefs.edit().putString("state", json).apply();
  }

  @Override
  public boolean hasSecret(String id) {
    return vault.has(id);
  }

  @Override
  public String getSecret(String id) {
    return vault.get(id);
  }

  @Override
  public boolean putSecret(String id, String value) {
    return vault.put(id, value);
  }

  @Override
  public boolean removeSecret(String id) {
    return vault.remove(id);
  }
}
