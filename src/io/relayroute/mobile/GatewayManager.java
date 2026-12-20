package io.relayroute.mobile;

import android.content.Context;

/** One gateway core per app process, shared by the UI and the foreground service. */
public final class GatewayManager {
  private static GatewayCore core;

  private GatewayManager() { }

  public static synchronized GatewayCore core(Context context) {
    if (core == null) {
      core = new GatewayCore(new AndroidStore(context.getApplicationContext()));
    }
    return core;
  }

  public static synchronized GatewayCore peek() {
    return core;
  }
}
