package io.relayroute.mobile;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Small Android Keystore backed secret vault. Shared by UI and gateway service. */
public final class Vault {
  private static final String KEY_ALIAS = "relayroute.vault.aes.v1";
  private static final String VAULT_PREFS = "relayroute_vault_v1";
  private final SharedPreferences prefs;

  public Vault(Context context) {
    this.prefs = context.getApplicationContext().getSharedPreferences(VAULT_PREFS, Context.MODE_PRIVATE);
  }

  public synchronized boolean has(String id) {
    return prefs.contains(id);
  }

  public synchronized String get(String id) {
    String packed = prefs.getString(id, null);
    if (packed == null) return "";
    try {
      String[] fields = packed.split(":", 2);
      if (fields.length != 2) return "";
      byte[] iv = Base64.decode(fields[0], Base64.NO_WRAP);
      byte[] encrypted = Base64.decode(fields[1], Base64.NO_WRAP);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
      return new String(cipher.doFinal(encrypted), StandardCharsets.UTF_8);
    } catch (Exception ignored) {
      return "";
    }
  }

  public synchronized boolean put(String id, String value) {
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, key());
      byte[] encrypted = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
      String packed = Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP) + ":" +
          Base64.encodeToString(encrypted, Base64.NO_WRAP);
      return prefs.edit().putString(id, packed).commit();
    } catch (Exception ignored) {
      return false;
    }
  }

  public synchronized boolean remove(String id) {
    return prefs.edit().remove(id).commit();
  }

  private SecretKey key() throws Exception {
    KeyStore store = KeyStore.getInstance("AndroidKeyStore");
    store.load(null);
    if (store.containsAlias(KEY_ALIAS)) {
      return ((KeyStore.SecretKeyEntry) store.getEntry(KEY_ALIAS, null)).getSecretKey();
    }
    KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
    generator.init(new KeyGenParameterSpec.Builder(
        KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setRandomizedEncryptionRequired(true)
        .setKeySize(256)
        .build());
    return generator.generateKey();
  }
}
