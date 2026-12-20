package io.relayroute.mobile;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Owns only the bundled upstream engine, in its own Android-private HOME. */
public final class MagpieService extends Service {
  public static final String START = "io.relayroute.mobile.MAGPIE_START";
  public static final String STOP = "io.relayroute.mobile.MAGPIE_STOP";
  private static final String CHANNEL = "magpie-engine";
  private static final int NOTIFICATION = 3470;
  private static volatile MagpieService live;
  private static volatile String status = "本机引擎尚未启动";
  private final Handler main = new Handler(Looper.getMainLooper());
  private volatile Process process;
  private volatile Process preparation;
  private volatile boolean stopping;
  private volatile boolean ready;
  private volatile boolean starting;
  private String key;
  private String pluginHealth = "插件运行时尚未检查";

  public static boolean available(Context context) {
    File dir = new File(context.getApplicationInfo().nativeLibraryDir);
    return new File(dir, "libmagpie.so").canExecute() && new File(dir, "libbun.so").canExecute();
  }

  public static String status() { return status; }
  public static boolean running() {
    MagpieService service = live;
    return service != null && service.ready && service.process != null && service.process.isAlive();
  }
  public static boolean busy() {
    MagpieService service = live;
    return service != null && (service.starting || service.stopping);
  }
  public static String loginUrl() {
    MagpieService service = live;
    return running() ? MagpieEndpoint.LOCAL + "?k=" + service.key : null;
  }

  @Override public void onCreate() {
    super.onCreate();
    live = this;
    NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Magpie 本机引擎", NotificationManager.IMPORTANCE_LOW));
  }

  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent != null && STOP.equals(intent.getAction())) {
      stopEngine();
      return START_NOT_STICKY;
    }
    startForeground(NOTIFICATION, notification("正在启动原版 Magpie"));
    if (!starting && !ready && !stopping) {
      starting = true;
      status = "正在启动原版 Magpie 与 Bun…";
      new Thread(this::startEngine, "magpie-native-start").start();
    }
    // Restart only after another explicit start; never start the legacy gateway.
    return START_NOT_STICKY;
  }

  private void startEngine() {
    try {
      if (!available(this)) throw new IllegalStateException("本安装包未包含可执行的 Android Magpie/Bun 引擎；请安装完整引擎版，或连接已启动的外部服务。");
      checkFreePort(3470);
      checkFreePort(3471);
      File home = new File(getFilesDir(), "magpie-home");
      File config = directory(home, ".config");
      File cache = directory(home, ".cache");
      File data = directory(home, ".local/share");
      File state = directory(home, ".local/state");
      File temp = directory(getCacheDir(), "magpie-tmp");
      File settingsDir = directory(config, "magpie");
      File settingsFile = new File(settingsDir, "settings.json");
      if (settingsFile.createNewFile()) {
        // Keep the full upstream navigation on a fresh Android HOME even
        // though other Android apps' agent installations are not visible.
        try (FileOutputStream out = new FileOutputStream(settingsFile)) {
          out.write("{\"gatewayMode\":\"off\",\"noAutoUpdate\":true,\"noAutoDownload\":true,\"signInLinkOnly\":true}".getBytes(StandardCharsets.UTF_8));
          out.getFD().sync();
        }
      }
      key = getSharedPreferences("magpie.engine", MODE_PRIVATE).getString("webKey", "");
      if (key == null || !key.matches("[0-9a-f]{64}")) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        StringBuilder out = new StringBuilder();
        for (byte b : bytes) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        key = out.toString();
        if (!getSharedPreferences("magpie.engine", MODE_PRIVATE).edit().putString("webKey", key).commit()) {
          throw new IllegalStateException("无法保存本机管理凭据，引擎未启动");
        }
      }
      File lib = new File(getApplicationInfo().nativeLibraryDir);
      ProcessBuilder builder = new ProcessBuilder(new File(lib, "libmagpie.so").getAbsolutePath(),
          "web", "--addr", "127.0.0.1:3470", "--no-open");
      builder.directory(home).redirectErrorStream(true);
      Map<String, String> env = builder.environment();
      env.clear();
      env.put("PATH", lib.getAbsolutePath() + ":/system/bin:/system/xbin");
      env.put("HOME", home.getAbsolutePath());
      env.put("XDG_CONFIG_HOME", config.getAbsolutePath());
      env.put("XDG_CACHE_HOME", cache.getAbsolutePath());
      env.put("XDG_DATA_HOME", data.getAbsolutePath());
      env.put("XDG_STATE_HOME", state.getAbsolutePath());
      env.put("TMPDIR", temp.getAbsolutePath());
      env.put("MAGPIE_ADDR", "127.0.0.1:3471");
      env.put("MAGPIE_WEB_KEY", key);
      env.put("MAGPIE_BUN", new File(lib, "libbun.so").getAbsolutePath());
      // A private Android HOME cannot discover other apps' sign-ins. Keep
      // account support enabled for providers the user explicitly adds here;
      // NO_ACCOUNTS=1 also disables those plugin accounts upstream.
      env.put("MAGPIE_NO_ACCOUNTS", "0");
      env.put("MAGPIE_NO_KEYCHAIN", "1");
      env.put("DO_NOT_TRACK", "1");
      env.put("NO_COLOR", "1");
      env.put("MAGPIE_DRAIN", "3s");
      env.put("ANDROID_ROOT", "/system");
      env.put("ANDROID_DATA", "/data");
      // APK engines live in read-only nativeLibraryDir. Let the upstream CLI
      // preserve/validate settings, but never let its updater replace them.
      configure(builder, "noAutoUpdate", "true");
      configure(builder, "noAutoDownload", "true");
      pluginHealth = checkBun(builder, new File(lib, "libbun.so"));
      synchronized (this) {
        if (stopping) return;
        process = builder.start();
      }
      final Process child = process;
      // Only the child process's own startup announcement may authorize local
      // cookie bootstrap. Never probe a pre-existing port with our management key.
      new Thread(() -> drain(child), "magpie-native-output").start();
      // Some Android loaders buffer the child stdout. Probe the child-owned
      // management URL as a second readiness signal so the WebView does not
      // wait forever even when the launch line is not flushed.
      new Thread(() -> probeManagement(child), "magpie-native-probe").start();
      main.postDelayed(() -> {
        if (!stopping && !ready && process == child && child.isAlive()) {
          status = "引擎启动超时，请重试；没有连接其他占用端口的服务。";
          stopEngineKeepingError();
        }
      }, 45000);
      int code = child.waitFor();
      main.post(() -> {
        if (!stopping && process == child) {
          ready = false;
          status = "原版引擎已退出（代码 " + code + "），请重新启动。";
          stopSelf();
        }
      });
    } catch (Exception e) {
      final String message = e instanceof IllegalStateException ? e.getMessage() :
          "引擎无法启动（" + e.getClass().getSimpleName() + "）；请检查安装包与端口占用。";
      main.post(() -> { if (!stopping) { status = message; ready = false; stopSelf(); } });
    } finally { starting = false; }
  }

  private void drain(Process child) {
    // Output can contain provider secrets and launch URLs. It is never logged,
    // persisted, or exposed to WebView. Keep memory bounded even for long lines.
    try (InputStreamReader input = new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8)) {
      StringBuilder line = new StringBuilder();
      int c;
      while ((c = input.read()) != -1) {
        if (c == '\n' || c == '\r') {
          String text = line.toString();
          if (text.contains("magpie web on") && text.contains(MagpieEndpoint.LOCAL + "?k=" + key)) {
            markReady(child);
          }
          line.setLength(0);
        } else if (line.length() < 8192) line.append((char) c);
      }
    } catch (Exception ignored) { }
  }

  private void probeManagement(Process child) {
    for (int attempt = 0; attempt < 180 && !stopping && !ready && process == child && child.isAlive(); attempt++) {
      HttpURLConnection connection = null;
      try {
        URL url = new URL(MagpieEndpoint.LOCAL + "?k=" + key);
        connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(400);
        connection.setReadTimeout(700);
        connection.setInstanceFollowRedirects(false);
        if (connection.getResponseCode() == HttpURLConnection.HTTP_OK) {
          markReady(child);
          return;
        }
      } catch (Exception ignored) {
        // The listener is expected to refuse connections until startup settles.
      } finally {
        if (connection != null) connection.disconnect();
      }
      try { Thread.sleep(250); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
    }
  }

  private void markReady(Process child) {
    main.post(() -> {
      if (!stopping && process == child && child.isAlive() && !ready) {
        ready = true;
        starting = false;
        status = "本机引擎运行中 · 网关 3471 · " + pluginHealth;
        ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTIFICATION, notification(status));
      }
    });
  }

  private void configure(ProcessBuilder template, String name, String value) throws Exception {
    ProcessBuilder command = command(template, template.command().get(0), "settings", "set", name, value);
    if (runPreparation(command, 15, null) != 0) {
      throw new IllegalStateException("无法设置原版引擎 " + name + "，引擎未启动；请重试。");
    }
  }

  private String checkBun(ProcessBuilder template, File bun) throws Exception {
    try {
      StringBuilder output = new StringBuilder();
      int code = runPreparation(command(template, bun.getAbsolutePath(), "-e",
          "console.log('MAGPIE_JS_READY')"), 8, output);
      if (code == 0 && output.toString().contains("MAGPIE_JS_READY")) return "插件 JS 自检通过";
      return "插件 JS 自检失败（" + code + "），请连接兼容服务使用供应商插件";
    } catch (java.io.IOException e) {
      return "插件运行时无法启动，请连接兼容服务使用供应商插件";
    }
  }

  private ProcessBuilder command(ProcessBuilder template, String... args) {
    ProcessBuilder command = new ProcessBuilder(args).directory(template.directory()).redirectErrorStream(true);
    command.environment().clear();
    command.environment().putAll(template.environment());
    return command;
  }

  private int runPreparation(ProcessBuilder builder, int seconds, StringBuilder captured) throws Exception {
    final Process child;
    synchronized (this) {
      if (stopping) throw new InterruptedException("Engine stopped");
      child = builder.start();
      preparation = child;
    }
    Thread reader = new Thread(() -> {
      try (InputStreamReader input = new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8)) {
        int value;
        while ((value = input.read()) != -1) {
          if (captured != null) {
            captured.append((char) value);
            if (captured.length() > 4096) captured.delete(0, captured.length() - 4096);
          }
        }
      } catch (Exception ignored) { }
    }, "magpie-native-check-output");
    reader.start();
    try {
      if (!child.waitFor(seconds, TimeUnit.SECONDS)) {
        terminate(child);
        return -1;
      }
      reader.join(1000);
      synchronized (this) {
        if (stopping) throw new InterruptedException("Engine stopped");
      }
      return child.exitValue();
    } finally {
      terminate(child);
      synchronized (this) { if (preparation == child) preparation = null; }
    }
  }

  private static File directory(File parent, String path) {
    File dir = new File(parent, path);
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("无法建立本机引擎私有目录");
    return dir;
  }

  private static void checkFreePort(int port) {
    try (ServerSocket socket = new ServerSocket()) {
      socket.setReuseAddress(false);
      socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
    } catch (Exception e) {
      throw new IllegalStateException("端口 " + port + " 已占用。若是已有 Magpie，请用“连接其他服务”；本机引擎未接管它。");
    }
  }

  private void stopEngine() {
    status = "正在停止本机引擎…";
    stopEngineKeepingError();
  }

  private void stopEngineKeepingError() {
    if (stopping) return;
    stopping = true;
    ready = false;
    final Process child;
    final Process check;
    synchronized (this) { child = process; check = preparation; }
    new Thread(() -> {
      terminate(check);
      terminate(child);
      main.post(() -> {
        if ("正在停止本机引擎…".equals(status)) status = "本机引擎已停止";
        stopSelf();
      });
    }, "magpie-native-stop").start();
  }

  private static void terminate(Process child) {
    if (child == null) return;
    child.destroy();
    try {
      if (!child.waitFor(8, TimeUnit.SECONDS)) {
        child.destroyForcibly();
        child.waitFor(2, TimeUnit.SECONDS);
      }
    } catch (InterruptedException e) { Thread.currentThread().interrupt(); child.destroyForcibly(); }
  }

  private Notification notification(String message) {
    Intent open = new Intent(this, MainActivity.class);
    PendingIntent pending = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Intent stop = new Intent(this, MagpieService.class).setAction(STOP);
    PendingIntent stopPending = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    return new Notification.Builder(this, CHANNEL).setSmallIcon(io.relayroute.mobile.R.drawable.ic_notify)
        .setContentTitle("Magpie 本机引擎").setContentText(message).setContentIntent(pending)
        .setOngoing(true).addAction(new Notification.Action.Builder(null, "停止引擎", stopPending).build()).build();
  }

  @Override public void onDestroy() {
    stopping = true;
    ready = false;
    main.removeCallbacksAndMessages(null);
    final Process child;
    final Process check;
    synchronized (this) { child = process; process = null; check = preparation; preparation = null; }
    new Thread(() -> { terminate(check); terminate(child); }, "magpie-native-cleanup").start();
    if (live == this) live = null;
    stopForeground(true);
    super.onDestroy();
  }
  @Override public IBinder onBind(Intent intent) { return null; }
}
