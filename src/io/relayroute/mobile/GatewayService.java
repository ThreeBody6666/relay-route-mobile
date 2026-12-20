package io.relayroute.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

/** Keeps the local gateway process alive with a foreground notification. */
public final class GatewayService extends Service {
  public static final String ACTION_START = "io.relayroute.mobile.action.START";
  public static final String ACTION_STOP = "io.relayroute.mobile.action.STOP";
  private static final String CHANNEL_ID = "relayroute_gateway";
  private static final int NOTIFICATION_ID = 3425;
  private PowerManager.WakeLock wakeLock;

  @Override
  public void onCreate() {
    super.onCreate();
    NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
    if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
      NotificationChannel channel = new NotificationChannel(
          CHANNEL_ID, "RelayRoute 网关", NotificationManager.IMPORTANCE_LOW);
      channel.setDescription("本地 Codex 路由网关运行状态");
      channel.setShowBadge(false);
      nm.createNotificationChannel(channel);
    }
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && ACTION_STOP.equals(intent.getAction())) {
      stopGateway();
      return START_NOT_STICKY;
    }
    // Must be called quickly after startForegroundService().
    startForeground(NOTIFICATION_ID, buildNotification("正在启动本地网关…"));
    GatewayCore core = GatewayManager.core(this);
    try {
      core.start();
      acquireWakeLock();
      NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
      if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(
          "运行中 · http://127.0.0.1:" + core.getPort() + "/v1"));
      return START_STICKY;
    } catch (Exception e) {
      releaseWakeLock();
      stopForeground(true);
      stopSelf();
      return START_NOT_STICKY;
    }
  }

  @Override
  public void onDestroy() {
    releaseWakeLock();
    GatewayCore core = GatewayManager.peek();
    if (core != null) core.stop();
    stopForeground(true);
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  private void stopGateway() {
    releaseWakeLock();
    GatewayCore core = GatewayManager.peek();
    if (core != null) core.stop();
    stopForeground(true);
    stopSelf();
  }

  private Notification buildNotification(String text) {
    Intent open = new Intent(this, MainActivity.class);
    open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    int flags = android.os.Build.VERSION.SDK_INT >= 23
        ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        : PendingIntent.FLAG_UPDATE_CURRENT;
    PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
    Notification.Builder builder = android.os.Build.VERSION.SDK_INT >= 26
        ? new Notification.Builder(this, CHANNEL_ID)
        : new Notification.Builder(this);
    builder.setSmallIcon(R.drawable.ic_notify)
        .setContentTitle("RelayRoute 网关")
        .setContentText(text)
        .setOngoing(true)
        .setContentIntent(pi);
    return builder.build();
  }

  private void acquireWakeLock() {
    if (wakeLock != null && wakeLock.isHeld()) return;
    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
    if (pm == null) return;
    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relayroute:gateway");
    wakeLock.setReferenceCounted(false);
    try { wakeLock.acquire(); } catch (Exception ignored) { }
  }

  private void releaseWakeLock() {
    if (wakeLock != null) {
      try { if (wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) { }
      wakeLock = null;
    }
  }
}
