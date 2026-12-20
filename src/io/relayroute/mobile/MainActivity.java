package io.relayroute.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.util.HashMap;

/** Native connection controls around the real upstream page. No JavaScript bridge. */
public final class MainActivity extends Activity {
  private final Handler handler = new Handler(Looper.getMainLooper());
  private WebView web;
  private LinearLayout shell, toolbar, offline;
  private FrameLayout content;
  private TextView title, detail, offlineTitle, offlineText, engineNotice;
  private ProgressBar progress;
  private MagpieEndpoint endpoint;
  private SharedPreferences prefs;
  private boolean localEngine, pageFailed, destroyed, loading, awaitingEngine;
  private boolean pendingStartAfterNotification;
  private String lastEngineStatus = "";
  private ValueCallback<Uri[]> upload;
  private AlertDialog externalDialog;
  private static final int FILE_PICKER = 81;
  private static boolean webStorageConfigured;

  private final Runnable engineWatch = new Runnable() {
    @Override public void run() {
      if (destroyed) return;
      if (localEngine) {
        String current = MagpieService.status();
        if (!current.equals(lastEngineStatus)) {
          lastEngineStatus = current;
          detail.setText(current);
          updateEngineNotice(current);
           if (pageFailed) offlineText.setText(current + "\n\n本机引擎由 App 内的原版 Magpie 与 Bun 运行。供应商、账号、额度与插件均由原版管理。\n\n旧中转站数据仍保留在原位置，不会自动导入或启动旧网关。");
        }
        if (awaitingEngine && MagpieService.running()) {
          awaitingEngine = false;
          connect(true);
        }
      }
      handler.postDelayed(this, 1000);
    }
  };

  @Override public void onCreate(Bundle saved) {
    super.onCreate(saved);
    prefs = getSharedPreferences("magpie.client", MODE_PRIVATE);
    localEngine = prefs.getBoolean("localEngine", true);
    try { endpoint = MagpieEndpoint.parse(localEngine ? MagpieEndpoint.LOCAL : prefs.getString("endpoint", MagpieEndpoint.LOCAL)); }
    catch (IllegalArgumentException e) { endpoint = MagpieEndpoint.parse(MagpieEndpoint.LOCAL); localEngine = true; }
    getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    // Separate new management cookies/storage from the former asset-origin UI.
    synchronized (MainActivity.class) {
      if (Build.VERSION.SDK_INT >= 28 && !webStorageConfigured) {
        WebView.setDataDirectorySuffix("magpie-management");
        webStorageConfigured = true;
      }
    }
    createLayout();
    createWebView();
    applyColors();
    handler.post(engineWatch);
    if (localEngine && !MagpieService.running()) {
      showOffline("本机引擎", MagpieService.status());
      if (prefs.getBoolean("startOnOpen", true) && MagpieService.available(this)) startLocal();
      else if (!MagpieService.available(this)) showOffline("本机引擎不可用", "本安装包没有可执行的 Android Magpie/Bun。请安装完整引擎版，或在连接设置中指定已启动的可信 Magpie 服务。此时连接 Ubuntu 服务需要先在那里启动 Magpie。");
    } else connect(localEngine);
  }

  private void createLayout() {
    shell = new LinearLayout(this); shell.setOrientation(LinearLayout.VERTICAL);
    toolbar = new LinearLayout(this); toolbar.setGravity(Gravity.CENTER_VERTICAL); toolbar.setPadding(dp(16), dp(8), dp(10), dp(8));
    toolbar.setMinimumHeight(dp(60));
    LinearLayout label = new LinearLayout(this); label.setOrientation(LinearLayout.VERTICAL);
    title = text("Magpie", 19); title.setTypeface(null, 1); title.setLetterSpacing(.01f);
    detail = text(localEngine ? MagpieService.status() : endpoint.url, 11); detail.setSingleLine(true); detail.setAlpha(.78f);
    label.addView(title); label.addView(detail);
    toolbar.addView(label, new LinearLayout.LayoutParams(0, dp(44), 1));
    Button retry = compactButton("重连", () -> { if (localEngine && !MagpieService.running()) startLocal(); else connect(localEngine); });
    Button setup = compactButton("连接", this::connectionSettings);
    LinearLayout.LayoutParams compact = new LinearLayout.LayoutParams(dp(58), dp(40));
    compact.setMargins(dp(4), 0, 0, 0);
    toolbar.addView(retry, compact);
    toolbar.addView(setup, new LinearLayout.LayoutParams(dp(58), dp(40)));
    shell.addView(toolbar);
    engineNotice = text("", 12);
    engineNotice.setPadding(dp(14), dp(10), dp(14), dp(10));
    engineNotice.setLineSpacing(dp(2), 1f);
    engineNotice.setBackground(roundBackground(Color.TRANSPARENT, Color.TRANSPARENT, 12));
    engineNotice.setVisibility(View.GONE);
    LinearLayout.LayoutParams noticeParams = new LinearLayout.LayoutParams(-1, -2);
    noticeParams.setMargins(dp(12), dp(8), dp(12), dp(2));
    shell.addView(engineNotice, noticeParams);
    progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal); progress.setMax(100);
    shell.addView(progress, new LinearLayout.LayoutParams(-1, dp(2)));
    content = new FrameLayout(this); shell.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
    ScrollView scroll = new ScrollView(this);
    offline = new LinearLayout(this); offline.setOrientation(LinearLayout.VERTICAL); offline.setPadding(dp(18), dp(28), dp(18), dp(28));
    LinearLayout card = new LinearLayout(this); card.setOrientation(LinearLayout.VERTICAL); card.setPadding(dp(20), dp(22), dp(20), dp(20));
    card.setBackground(roundBackground(Color.TRANSPARENT, Color.TRANSPARENT, 18));
    offlineTitle = text("正在连接", 25); offlineTitle.setTypeface(null, 1); offlineTitle.setLetterSpacing(-.01f);
    offlineText = text("", 14); offlineText.setPadding(0, dp(12), 0, dp(18)); offlineText.setLineSpacing(dp(3), 1);
    card.addView(offlineTitle); card.addView(offlineText);
    Button start = button("启动 / 重新连接", () -> { if (localEngine && !MagpieService.running()) startLocal(); else connect(localEngine); }, true);
    card.addView(start, new LinearLayout.LayoutParams(-1, dp(48)));
    Button settings = button("连接设置", this::connectionSettings, false);
    LinearLayout.LayoutParams settingsParams = new LinearLayout.LayoutParams(-1, dp(46));
    settingsParams.setMargins(0, dp(10), 0, 0);
    card.addView(settings, settingsParams);
    offline.addView(card, new LinearLayout.LayoutParams(-1, -2));
    scroll.addView(offline); content.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
    scroll.setTag("offline");
    setContentView(shell);
  }

  private void createWebView() {
    web = new WebView(this);
    WebSettings settings = web.getSettings();
    settings.setJavaScriptEnabled(true);
    settings.setDomStorageEnabled(true);
    settings.setAllowFileAccess(false);
    settings.setAllowContentAccess(false);
    settings.setJavaScriptCanOpenWindowsAutomatically(false);
    settings.setSupportMultipleWindows(true);
    settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
    settings.setUseWideViewPort(true);
    settings.setLoadWithOverviewMode(true);
    settings.setMediaPlaybackRequiresUserGesture(true);
    if (Build.VERSION.SDK_INT >= 33) settings.setAlgorithmicDarkeningAllowed(false);
    CookieManager.getInstance().setAcceptCookie(true);
    CookieManager.getInstance().setAcceptThirdPartyCookies(web, false);
    // Never addJavascriptInterface: neither the old vault nor a native HTTP proxy
    // is available to the upstream UI, login pages, or plugin frames.
    web.setWebChromeClient(new WebChromeClient() {
      @Override public void onProgressChanged(WebView view, int value) {
        progress.setProgress(value);
        progress.setVisibility(loading && value < 100 ? View.VISIBLE : View.GONE);
      }
      @Override public void onPermissionRequest(PermissionRequest request) { request.deny(); }
      @Override public boolean onCreateWindow(WebView view, boolean dialog, boolean gesture, Message result) {
        if (!gesture) { toast("请点击页面中的登录链接，或使用原版的粘贴回调流程"); return false; }
        WebView popup = new WebView(MainActivity.this);
        popup.getSettings().setJavaScriptEnabled(false);
        popup.getSettings().setAllowFileAccess(false);
        popup.getSettings().setAllowContentAccess(false);
        popup.setWebViewClient(new WebViewClient() {
          private boolean handled;
          private void open(String raw) {
            if (handled || raw == null || "about:blank".equals(raw)) return;
            handled = true;
            popup.stopLoading();
            confirmBrowser(raw);
            handler.post(popup::destroy);
          }
          @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { open(r.getUrl().toString()); return true; }
          @Override public boolean shouldOverrideUrlLoading(WebView v, String url) { open(url); return true; }
          @Override public void onPageStarted(WebView v, String url, Bitmap icon) { open(url); }
          @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
            String raw = r.getUrl().toString();
            if (r.isForMainFrame()) handler.post(() -> open(raw));
            return blockedResponse();
          }
        });
        ((WebView.WebViewTransport) result.obj).setWebView(popup);
        result.sendToTarget();
        handler.postDelayed(() -> { try { popup.destroy(); } catch (Exception ignored) { } }, 10000);
        return true;
      }
      @Override public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
        if (upload != null) upload.onReceiveValue(null);
        upload = callback;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE);
        try { startActivityForResult(intent, FILE_PICKER); }
        catch (Exception e) { upload.onReceiveValue(null); upload = null; toast("系统文件选择器不可用"); }
        return true;
      }
    });
    web.setWebViewClient(new WebViewClient() {
      @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
        if (!request.isForMainFrame()) return false;
        String raw = request.getUrl().toString();
        if (endpoint.owns(raw)) return false;
        if (request.hasGesture()) confirmBrowser(raw);
        else toast("已拦截跨站跳转，请点击外部登录链接后打开浏览器");
        return true;
      }
      @Override public boolean shouldOverrideUrlLoading(WebView view, String raw) { return !endpoint.owns(raw); }
      @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
        // Check initial requests as well as redirects; no external main frame can
        // receive the management cookie or inherit the embedded UI's privileges.
        if (request.isForMainFrame() && !endpoint.owns(request.getUrl().toString())) return blockedResponse();
        return null;
      }
      @Override public void onPageStarted(WebView view, String raw, Bitmap icon) {
        if (!endpoint.owns(raw)) { view.stopLoading(); showOffline("跳转已停止", "管理页只允许当前配置的服务地址。外部登录请使用系统浏览器。"); return; }
        loading = true; pageFailed = false; showNativeChrome(true); progress.setVisibility(View.VISIBLE);
      }
      @Override public void onPageFinished(WebView view, String raw) {
        loading = false; progress.setVisibility(View.GONE);
        if (!pageFailed && endpoint.owns(raw)) {
          hideAgentManagement();
          web.setVisibility(View.VISIBLE); content.findViewWithTag("offline").setVisibility(View.GONE); showNativeChrome(false);
          CookieManager.getInstance().flush();
          syncPageColors();
        }
      }
      @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
        if (request.isForMainFrame()) showOffline("无法连接 Magpie", localEngine ? MagpieService.status() + "\n\n请启动或重新连接本机引擎。" :
            "服务没有响应。请确认 " + endpoint.url + " 已运行；若使用手机 Ubuntu，请先启动其中的原版 Magpie 服务，再点重新连接。");
      }
      @Override public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response) {
        // Upstream intentionally serves its real key sign-in form with HTTP 401.
        if (request.isForMainFrame() && response.getStatusCode() >= 500) showOffline("服务暂不可用", "Magpie 返回 HTTP " + response.getStatusCode() + "，请检查引擎后重连。");
      }
      @Override public void onReceivedSslError(WebView view, SslErrorHandler callback, SslError error) {
        callback.cancel(); showOffline("HTTPS 证书未通过验证", "连接已停止。请为服务配置有效证书，或使用本机 loopback 地址。");
      }
    });
    web.setDownloadListener((url, agent, disposition, type, size) -> confirmBrowser(url));
    web.setVisibility(View.GONE);
    content.addView(web, 0, new FrameLayout.LayoutParams(-1, -1));
  }

  private void connect(boolean bootstrap) {
    if (localEngine && !MagpieService.running()) { awaitingEngine = true; showOffline("本机引擎", MagpieService.status()); return; }
    String raw = bootstrap && localEngine ? MagpieService.loginUrl() : endpoint.url;
    if (raw == null) { awaitingEngine = true; showOffline("本机引擎尚未就绪", MagpieService.status() + "\n\n请稍候再点重连。"); return; }
    if (!endpoint.owns(raw)) { showOffline("管理地址无效", "当前服务地址与登录链接不一致，请在连接设置中重新选择服务。"); return; }
    pageFailed = false; loading = true; showNativeChrome(true); progress.setVisibility(View.VISIBLE);
    offlineTitle.setText("正在连接 Magpie"); offlineText.setText(localEngine ? MagpieService.status() : endpoint.url);
    content.findViewWithTag("offline").setVisibility(View.VISIBLE); web.setVisibility(View.GONE);
    web.loadUrl(raw);
  }

  private void startLocal() {
    if (!MagpieService.available(this)) { showOffline("本机引擎不可用", "此安装包缺少可执行的 Android Magpie/Bun；请安装完整引擎版，或在连接设置中连接已启动的可信服务。"); return; }
    if (MagpieService.running()) { connect(true); return; }
    awaitingEngine = true;
    prefs.edit().putBoolean("startOnOpen", true).apply();
    showOffline("正在启动本机引擎", "原版 Magpie 和 Bun 正在启动；首次准备插件可能需要稍候。");
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
      pendingStartAfterNotification = true;
      requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 7);
      return;
    }
    beginLocalService();
  }

  private void beginLocalService() {
    try { startForegroundService(new Intent(this, MagpieService.class).setAction(MagpieService.START)); }
    catch (Exception e) { awaitingEngine = false; showOffline("启动失败", "Android 未允许启动前台引擎服务，请回到 App 后重试。"); }
  }

  private void connectionSettings() {
    final Dialog dialog = sheetDialog();
    LinearLayout root = dialogRoot();
    LinearLayout heading = new LinearLayout(this); heading.setGravity(Gravity.CENTER_VERTICAL);
    LinearLayout headingText = new LinearLayout(this); headingText.setOrientation(LinearLayout.VERTICAL);
    TextView headingTitle = text("连接 Magpie", 20); headingTitle.setTypeface(null, 1);
    TextView headingSub = text(localEngine ? "本机引擎" : endpoint.url, 12); headingSub.setAlpha(.72f);
    headingText.addView(headingTitle); headingText.addView(headingSub);
    heading.addView(headingText, new LinearLayout.LayoutParams(0, -2, 1));
    Button close = compactButton("关闭", dialog::dismiss); close.setTextSize(12);
    heading.addView(close, new LinearLayout.LayoutParams(dp(58), dp(40)));
    root.addView(heading, new LinearLayout.LayoutParams(-1, dp(46)));
    root.addView(dialogAction("本机引擎", "在手机内启动 Magpie 与 Bun", () -> {
      dialog.dismiss(); localEngine = true; endpoint = MagpieEndpoint.parse(MagpieEndpoint.LOCAL);
      prefs.edit().putBoolean("localEngine", true).apply(); resetPage(); startLocal();
    }, false), dialogRowParams());
    root.addView(dialogAction("连接其他可信服务", "输入已启动的 HTTPS Magpie 管理地址", () -> { dialog.dismiss(); editEndpoint(); }, false), dialogRowParams());
    root.addView(dialogAction("重新连接当前服务", localEngine ? MagpieService.status() : endpoint.url, () -> {
      dialog.dismiss(); if (localEngine && !MagpieService.running()) startLocal(); else connect(localEngine);
    }, false), dialogRowParams());
    root.addView(dialogAction("停止本机引擎", "进行中的请求会中断，配置会保留", () -> {
      dialog.dismiss(); confirmStopEngine();
    }, true), dialogRowParams());
    root.addView(dialogAction("在系统浏览器打开当前服务", "用于登录或粘贴 OAuth 回调", () -> { dialog.dismiss(); confirmBrowser(endpoint.url); }, false), dialogRowParams());
    dialog.setContentView(root);
    dialog.show(); sizeSheet(dialog);
  }

  private void editEndpoint() {
    final Dialog dialog = sheetDialog();
    LinearLayout root = dialogRoot();
    TextView heading = text("服务地址", 20); heading.setTypeface(null, 1); root.addView(heading);
    TextView help = text("只连接你信任的 Magpie 管理端。非本机地址必须使用 HTTPS；输入根地址，不含登录密钥。", 13);
    help.setPadding(0, dp(8), 0, dp(14)); help.setLineSpacing(dp(2), 1f); help.setAlpha(.78f); root.addView(help);
    EditText field = new EditText(this); field.setSingleLine(true); field.setTextSize(14); field.setPadding(dp(12), 0, dp(12), 0);
    field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI); field.setSelectAllOnFocus(false);
    field.setText(prefs.getString("endpoint", MagpieEndpoint.LOCAL)); field.setBackground(roundBackground(currentCard(), currentLine(), 12));
    root.addView(field, new LinearLayout.LayoutParams(-1, dp(48)));
    LinearLayout actions = new LinearLayout(this); actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
    Button cancel = compactButton("取消", dialog::dismiss); Button save = button("连接", () -> {
      try {
        MagpieEndpoint selected = MagpieEndpoint.parse(field.getText().toString());
        endpoint = selected; localEngine = false; awaitingEngine = false;
        prefs.edit().putString("endpoint", endpoint.url).putBoolean("localEngine", false).apply();
        dialog.dismiss(); resetPage(); updateEngineNotice(""); detail.setText(endpoint.url); connect(false);
      } catch (IllegalArgumentException e) { field.setError(e.getMessage()); }
    }, true);
    actions.addView(cancel, new LinearLayout.LayoutParams(dp(70), dp(44)));
    LinearLayout.LayoutParams saveParams = new LinearLayout.LayoutParams(dp(82), dp(44)); saveParams.setMargins(dp(8), 0, 0, 0); actions.addView(save, saveParams);
    LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(-1, dp(52)); actionParams.setMargins(0, dp(12), 0, 0); root.addView(actions, actionParams);
    dialog.setContentView(root); dialog.show(); sizeSheet(dialog);
  }

  private void resetPage() { web.stopLoading(); web.clearHistory(); lastEngineStatus = ""; }

  private void showNativeChrome(boolean show) {
    toolbar.setVisibility(show ? View.VISIBLE : View.GONE);
    if (show && pageFailed) updateEngineNotice(lastEngineStatus);
    if (!show) engineNotice.setVisibility(View.GONE);
  }

  private void updateEngineNotice(String current) {
    boolean failed = localEngine && (current.contains("自检失败") || current.contains("运行时无法启动"));
    boolean pageVisible = web != null && web.getVisibility() == View.VISIBLE;
    engineNotice.setVisibility(failed && !pageVisible ? View.VISIBLE : View.GONE);
    if (failed) engineNotice.setText("供应商插件自检未通过。管理页仍可使用；需要插件时，请在“连接”中切换到兼容的 Magpie 服务。");
  }

  private void hideAgentManagement() {
    if (web == null) return;
    String script = "(()=>{const id='relayroute-hide-agents';let s=document.getElementById(id);if(!s){s=document.createElement('style');s.id=id;s.textContent='[data-view=\\\"agents\\\"],#view-agents,#agentsManage{display:none!important}';document.head.appendChild(s);}const current=document.querySelector('#nav button[data-view=\\\"agents\\\"].on');if(current){const next=document.querySelector('#nav button[data-view]:not([data-view=\\\"agents\\\"]):not([hidden])');if(next)next.click();}return 'ok';})()";
    web.evaluateJavascript(script, ignored -> { });
  }

  private void confirmBrowser(String raw) {
    if (!MagpieEndpoint.browserLink(raw)) { toast("只允许 HTTPS 或本机 HTTP 浏览器链接"); return; }
    if (externalDialog != null && externalDialog.isShowing()) return;
    externalDialog = new AlertDialog.Builder(this).setTitle("打开系统浏览器？")
        .setMessage("将打开 " + MagpieEndpoint.displayOrigin(raw) + "\n登录完成后回到 App；需要时在 Magpie 原版页面粘贴完整回调地址。")
        .setNegativeButton("取消", null).setPositiveButton("打开", (d, w) -> {
          try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(raw)).addCategory(Intent.CATEGORY_BROWSABLE)); }
          catch (Exception e) { toast("没有可用的系统浏览器"); }
        }).create();
    externalDialog.show();
  }

  private void showOffline(String heading, String message) {
    pageFailed = true; loading = false; progress.setVisibility(View.GONE);
    offlineTitle.setText(heading); offlineText.setText(message);
    showNativeChrome(true); content.findViewWithTag("offline").setVisibility(View.VISIBLE); web.setVisibility(View.GONE);
  }
  private static WebResourceResponse blockedResponse() {
    return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked navigation", new HashMap<>(), new ByteArrayInputStream(new byte[0]));
  }
  private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
  private TextView text(String value, int size) { TextView view = new TextView(this); view.setText(value); view.setTextSize(size); view.setIncludeFontPadding(false); return view; }
  private Button compactButton(String label, Runnable action) {
    Button view = button(label, action, false); view.setTextSize(12); view.setPadding(0, 0, 0, 0); return view;
  }
  private Button button(String label, Runnable action, boolean primary) {
    Button view = new Button(this); view.setText(label); view.setTextSize(13); view.setAllCaps(false);
    view.setGravity(Gravity.CENTER); view.setMinHeight(0); view.setMinWidth(0); view.setMinimumHeight(0); view.setMinimumWidth(0);
    view.setPadding(dp(12), 0, dp(12), 0); view.setStateListAnimator(null); view.setOnClickListener(v -> action.run());
    view.setTag(primary ? "primary" : "secondary"); styleButton(view, primary); return view;
  }
  private LinearLayout dialogRoot() {
    LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); root.setPadding(dp(18), dp(18), dp(18), dp(18));
    root.setBackground(roundBackground(currentCard(), Color.TRANSPARENT, 22)); return root;
  }
  private Dialog sheetDialog() {
    Dialog dialog = new Dialog(this); dialog.requestWindowFeature(Window.FEATURE_NO_TITLE); dialog.setCanceledOnTouchOutside(true); return dialog;
  }
  private void sizeSheet(Dialog dialog) {
    Window window = dialog.getWindow();
    if (window == null) return;
    window.setBackgroundDrawable(roundBackground(Color.TRANSPARENT, Color.TRANSPARENT, 22));
    WindowManager.LayoutParams attrs = window.getAttributes(); attrs.gravity = Gravity.BOTTOM; attrs.dimAmount = .42f; window.setAttributes(attrs); window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
    window.setLayout(-1, -2);
  }
  private LinearLayout.LayoutParams dialogRowParams() {
    LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(58)); params.setMargins(0, dp(8), 0, 0); return params;
  }
  private View dialogAction(String label, String sub, Runnable action, boolean danger) {
    LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.VERTICAL); row.setGravity(Gravity.CENTER_VERTICAL); row.setPadding(dp(14), dp(7), dp(14), dp(7));
    row.setBackground(roundBackground(currentPill(), Color.TRANSPARENT, 13));
    TextView name = text(label, 14); name.setTypeface(null, 1); if (danger) name.setTextColor(currentDanger());
    TextView detailText = text(sub, 11); detailText.setAlpha(.68f); row.addView(name); row.addView(detailText);
    row.setOnClickListener(v -> action.run()); return row;
  }
  private void confirmStopEngine() {
    final Dialog dialog = sheetDialog(); LinearLayout root = dialogRoot();
    TextView heading = text("停止本机引擎？", 20); heading.setTypeface(null, 1); root.addView(heading);
    TextView message = text("进行中的请求会中断，账号和插件配置会保留。", 13); message.setPadding(0, dp(10), 0, dp(4)); message.setAlpha(.78f); root.addView(message);
    LinearLayout actions = new LinearLayout(this); actions.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
    actions.addView(compactButton("取消", dialog::dismiss), new LinearLayout.LayoutParams(dp(70), dp(44)));
    Button stop = button("停止", () -> {
      dialog.dismiss(); awaitingEngine = false; prefs.edit().putBoolean("startOnOpen", false).apply();
      startService(new Intent(this, MagpieService.class).setAction(MagpieService.STOP));
      if (localEngine) { web.stopLoading(); showOffline("本机引擎已停止", "点击启动 / 重新连接可再次启动。配置会保留。"); }
    }, false); stop.setTextColor(currentDanger());
    LinearLayout.LayoutParams stopParams = new LinearLayout.LayoutParams(dp(70), dp(44)); stopParams.setMargins(dp(8), 0, 0, 0); actions.addView(stop, stopParams);
    LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(-1, dp(52)); actionParams.setMargins(0, dp(12), 0, 0); root.addView(actions, actionParams);
    dialog.setContentView(root); dialog.show(); sizeSheet(dialog);
  }
  private void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_SHORT).show(); }

  private void applyColors() {
    boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    setBarColors(dark ? Color.rgb(26, 26, 30) : Color.rgb(244, 244, 246), dark);
    int fg = dark ? Color.rgb(237, 237, 241) : Color.rgb(28, 28, 33);
    int bg = dark ? Color.rgb(26, 26, 30) : Color.rgb(244, 244, 246);
    shell.setBackgroundColor(bg); toolbar.setBackgroundColor(bg); offline.setBackgroundColor(bg); web.setBackgroundColor(bg);
    if (offline.getChildCount() > 0) offline.getChildAt(0).setBackground(roundBackground(dark ? Color.rgb(35, 35, 39) : Color.WHITE, Color.TRANSPARENT, 18));
    if (engineNotice != null) engineNotice.setBackground(roundBackground(dark ? Color.rgb(63, 50, 32) : Color.rgb(251, 240, 223), Color.TRANSPARENT, 12));
    for (View v : new View[]{toolbar.getChildAt(1), toolbar.getChildAt(2)}) if (v != null) styleButton(v, false);
    styleButtons(offline);
    for (TextView v : new TextView[]{title, detail, offlineTitle, offlineText}) v.setTextColor(fg);
    engineNotice.setTextColor(dark ? Color.rgb(242, 181, 68) : Color.rgb(153, 86, 10));
  }
  private void styleButtons(View root) {
    if (!(root instanceof LinearLayout)) return;
    LinearLayout group = (LinearLayout) root;
    for (int i = 0; i < group.getChildCount(); i++) {
      View child = group.getChildAt(i); if (child instanceof Button) styleButton(child, "primary".equals(child.getTag()));
      styleButtons(child);
    }
  }
  private void styleButton(View view, boolean primary) {
    if (!(view instanceof Button)) return;
    Button button = (Button) view; boolean dark = isDark();
    int fill = primary ? (dark ? Color.rgb(165, 180, 252) : Color.rgb(79, 70, 229)) : (dark ? Color.rgb(45, 45, 51) : Color.rgb(241, 241, 244));
    int ink = primary ? (dark ? Color.rgb(20, 20, 42) : Color.WHITE) : (dark ? Color.rgb(237, 237, 241) : Color.rgb(28, 28, 33));
    button.setBackground(roundBackground(fill, primary ? Color.TRANSPARENT : currentLine(), 12)); button.setTextColor(ink);
  }
  private boolean isDark() { return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES; }
  private int currentCard() { return isDark() ? Color.rgb(35, 35, 39) : Color.WHITE; }
  private int currentPill() { return isDark() ? Color.rgb(45, 45, 51) : Color.rgb(241, 241, 244); }
  private int currentLine() { return isDark() ? Color.rgb(51, 51, 57) : Color.rgb(227, 227, 232); }
  private int currentDanger() { return isDark() ? Color.rgb(242, 139, 130) : Color.rgb(214, 69, 69); }
  private GradientDrawable roundBackground(int fill, int stroke, int radiusDp) {
    GradientDrawable drawable = new GradientDrawable(); drawable.setColor(fill); drawable.setCornerRadius(dp(radiusDp));
    if (stroke != Color.TRANSPARENT) drawable.setStroke(dp(1), stroke); return drawable;
  }
  private void setBarColors(int color, boolean dark) {
    getWindow().setStatusBarColor(color); getWindow().setNavigationBarColor(color);
    int flags = getWindow().getDecorView().getSystemUiVisibility();
    int light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
    getWindow().getDecorView().setSystemUiVisibility(dark ? flags & ~light : flags | light);
  }
  private void syncPageColors() {
    if (web == null || !endpoint.owns(web.getUrl()) || pageFailed) return;
    // Reads a computed color only, never text, cookies, form values or credentials.
    web.evaluateJavascript("(()=>{const c=getComputedStyle(document.body).backgroundColor;return /^rgb\\(\\d+, \\d+, \\d+\\)$/.test(c)?c:''})()", value -> {
      if (destroyed || pageFailed || value == null) return;
      try {
        String raw = new org.json.JSONArray("[" + value + "]").optString(0);
        if (!raw.matches("rgb\\(\\d+, \\d+, \\d+\\)")) return;
        String[] rgb = raw.substring(4, raw.length() - 1).split(", ");
        int r = Integer.parseInt(rgb[0]), g = Integer.parseInt(rgb[1]), b = Integer.parseInt(rgb[2]);
        setBarColors(Color.rgb(r, g, b), r * 0.2126 + g * 0.7152 + b * 0.0722 < 128);
      } catch (Exception ignored) { }
    });
  }
  @Override public void onConfigurationChanged(Configuration config) { super.onConfigurationChanged(config); applyColors(); syncPageColors(); }
  @Override protected void onResume() { super.onResume(); if (web != null) { web.onResume(); applyColors(); handler.postDelayed(this::syncPageColors, 400); } }
  @Override protected void onPause() { if (web != null) { CookieManager.getInstance().flush(); web.onPause(); } super.onPause(); }
  @Override protected void onActivityResult(int code, int result, Intent data) {
    super.onActivityResult(code, result, data);
    if (code == FILE_PICKER && upload != null) {
      upload.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data)); upload = null;
    }
  }
  @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(requestCode, permissions, results);
    if (requestCode == 7 && pendingStartAfterNotification) {
      pendingStartAfterNotification = false;
      // A denied notification permission should not strand the connection flow;
      // Android may still run the foreground service in the task manager.
      beginLocalService();
    }
  }
  @Override public void onBackPressed() {
    if (web != null && web.getVisibility() == View.VISIBLE && web.canGoBack()) {
      android.webkit.WebBackForwardList list = web.copyBackForwardList();
      int previous = list.getCurrentIndex() - 1;
      if (previous >= 0 && endpoint.owns(list.getItemAtIndex(previous).getUrl())) { web.goBack(); return; }
    }
    super.onBackPressed();
  }
  @Override protected void onDestroy() {
    destroyed = true; handler.removeCallbacksAndMessages(null);
    if (upload != null) { upload.onReceiveValue(null); upload = null; }
    if (externalDialog != null) externalDialog.dismiss();
    if (web != null) { CookieManager.getInstance().flush(); content.removeView(web); web.destroy(); web = null; }
    super.onDestroy();
  }
}
