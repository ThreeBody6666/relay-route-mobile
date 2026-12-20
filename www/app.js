const N = window.RelayApp || null;
const byId = (id) => document.getElementById(id);
const esc = (value) => String(value ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
const parseJson = (raw, fallback) => {
  try {
    const value = typeof raw === 'string' ? JSON.parse(raw) : raw;
    return value && typeof value === 'object' ? value : fallback;
  } catch (_) { return fallback; }
};
const uid = (prefix) => prefix + '_' + (globalThis.crypto?.randomUUID?.() || (Math.random().toString(16).slice(2) + Date.now().toString(16))).replace(/[^a-z0-9]/gi, '').slice(0, 12);
const short = (value, max = 40) => {
  const text = String(value || '').replace(/\s+/g, ' ').trim();
  return text.length > max ? text.slice(0, max - 1) + '…' : text;
};
const fmtNum = (value) => {
  const n = Number(value);
  if (!Number.isFinite(n)) return '—';
  return Math.abs(n) >= 1000 ? n.toLocaleString('zh-CN', { maximumFractionDigits: 2 }) : n.toFixed(2).replace(/\.00$/, '');
};
const fmtBalance = (bal) => {
  if (!bal || bal.known !== true || typeof bal.remaining !== 'number') return '余额未知';
  if (bal.unit === 'percent') return '余量 ' + fmtNum(bal.remaining) + '%';
  return '余额 ' + fmtNum(bal.remaining);
};
const fmtCost = (cost) => {
  const n = Number(cost);
  if (!Number.isFinite(n) || n <= 0) return '';
  return '$' + (n >= 0.1 ? n.toFixed(2) : n.toFixed(4));
};
const fmtStats = (st) => {
  if (!st || !st.requests) return '';
  let line = '用量 ' + st.requests + ' 次';
  const input = Number(st.inputTokens || 0), output = Number(st.outputTokens || 0);
  if (input || output) line += ' · ↑' + input + ' ↓' + output;
  if (st.cachedTokens > 0) line += ' · 缓存 ' + st.cachedTokens;
  if (st.ttftMs > 0) line += ' · 首字 ' + (st.ttftMs / 1000).toFixed(2) + 's';
  if (Number(st.cost) > 0) line += ' · ' + fmtCost(st.cost);
  return line;
};
const timeText = (ms) => {
  try { return new Date(ms).toLocaleTimeString('zh-CN', { hour12: false }); } catch (_) { return ''; }
};

let state = { cfg: normalizeCfg(parseJson(N?.getConfig?.(), {})), status: parseJson(N?.getStatus?.(), {}) };
let lastStatusRaw = '';
let toastTimer = 0;
let providerDraft = null;
let groupDraft = null;
let httpSeq = 0;
let activeFetchRequestId = '';
const pendingHttp = new Map();
const deleteArm = { providerId: '', until: 0, groupId: '' };

function normalizeIntent(raw) {
  const it = raw && typeof raw === 'object' && !Array.isArray(raw) ? raw : {};
  const labels = {};
  const rawLabels = it.labels && typeof it.labels === 'object' && !Array.isArray(it.labels) ? it.labels : {};
  for (const [k, v] of Object.entries(rawLabels)) {
    const key = String(k ?? '').trim();
    const value = typeof v === 'string' ? v.trim() : '';
    if (key && value) labels[key] = value;
  }
  return {
    enabled: it.enabled === true,
    classifier: typeof it.classifier === 'string' ? it.classifier.trim() : '',
    labels,
  };
}

function normalizePricing(raw) {
  const out = {};
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return out;
  for (const [k, v] of Object.entries(raw)) {
    const key = String(k ?? '').trim();
    if (!key || !v || typeof v !== 'object' || Array.isArray(v)) continue;
    const entry = {};
    for (const field of ['input', 'output', 'cached']) {
      const rawValue = v[field];
      if (rawValue === undefined || rawValue === null || rawValue === '') continue;
      const n = Number(rawValue);
      if (Number.isFinite(n) && n >= 0) entry[field] = n;
    }
    if (Object.keys(entry).length) out[key] = entry;
  }
  return out;
}

function normalizeTools(raw) {
  const t = raw && typeof raw === 'object' && !Array.isArray(raw) ? raw : {};
  const provider = typeof t.searchProvider === 'string' ? t.searchProvider.trim() : '';
  return {
    searchProvider: (provider === 'tavily' || provider === 'brave') ? provider : '',
    searchBaseUrl: typeof t.searchBaseUrl === 'string' ? t.searchBaseUrl.trim() : '',
  };
}

function normalizeOAuth(raw) {
  const o = raw && typeof raw === 'object' && !Array.isArray(raw) ? raw : {};
  const extra = o.extraAuthParams && typeof o.extraAuthParams === 'object' && !Array.isArray(o.extraAuthParams)
    ? { ...o.extraAuthParams } : {};
  const redirectUri = typeof o.redirectUri === 'string' ? o.redirectUri.trim() : '';
  return {
    authorizeUrl: typeof o.authorizeUrl === 'string' ? o.authorizeUrl.trim() : '',
    tokenUrl: typeof o.tokenUrl === 'string' ? o.tokenUrl.trim() : '',
    clientId: typeof o.clientId === 'string' ? o.clientId.trim() : '',
    clientSecret: typeof o.clientSecret === 'string' ? o.clientSecret : '',
    scope: typeof o.scope === 'string' ? o.scope.trim() : '',
    redirectUri: redirectUri || 'io.relayroute.mobile://oauth',
    extraAuthParams: extra,
    usePkce: o.usePkce !== false,
  };
}

function normalizeCfg(raw) {
  const c = raw && typeof raw === 'object' ? raw : {};
  const gh = c.github && typeof c.github === 'object' && !Array.isArray(c.github) ? c.github : {};
  const autoSettings = {};
  const rawAuto = c.autoSettings && typeof c.autoSettings === 'object' && !Array.isArray(c.autoSettings) ? c.autoSettings : {};
  for (const [key, value] of Object.entries(rawAuto)) {
    if (!value || typeof value !== 'object' || Array.isArray(value)) continue;
    autoSettings[key] = { ...value, intent: normalizeIntent(value.intent) };
  }
  return {
    version: 2,
    port: Number(c.port) || 3425,
    token: c.token || '',
    balanceRefreshSec: Number(c.balanceRefreshSec) || 60,
    providers: Array.isArray(c.providers) ? c.providers.map((p) => ({
      ...p,
      authMode: p.authMode === 'oauth' ? 'oauth' : 'apikey',
      oauth: normalizeOAuth(p.oauth),
      keys: Array.isArray(p.keys) ? p.keys.map((k) => ({ ...k })) : [],
      models: Array.isArray(p.models) ? p.models.map((m) => (typeof m === 'string' ? { id: m, label: m } : { ...m, label: m.label || m.id })).filter((m) => m.id) : [],
    })) : [],
    groups: Array.isArray(c.groups) ? c.groups.map((g) => ({
      ...g,
      members: Array.isArray(g.members) ? g.members.map((m) => ({ ...m })) : [],
      intent: normalizeIntent(g.intent),
    })) : [],
    autoSettings,
    pricing: normalizePricing(c.pricing),
    tools: normalizeTools(c.tools),
    networkMode: c.networkMode === 'lan' ? 'lan' : 'local',
    publicUrl: typeof c.publicUrl === 'string' ? c.publicUrl.trim() : '',
    gatewayKeys: Array.isArray(c.gatewayKeys) ? c.gatewayKeys.filter((g) => g && typeof g === 'object' && g.id).map((g) => ({
      id: String(g.id),
      name: String(g.name || ''),
      enabled: g.enabled !== false,
    })) : [],
    github: {
      gistId: typeof gh.gistId === 'string' ? gh.gistId.trim() : '',
      lastSyncAt: Number(gh.lastSyncAt) || 0,
      autoUpload: gh.autoUpload === true,
    },
    plugins: Array.isArray(c.plugins) ? c.plugins.filter((p) => p && typeof p === 'object' && p.package).map((p) => ({
      package: String(p.package),
      name: String(p.name || p.package),
      kind: String(p.kind || 'middleware'),
      enabled: p.enabled !== false,
      options: p.options && typeof p.options === 'object' && !Array.isArray(p.options) ? { ...p.options } : {},
    })) : [],
  };
}

function toast(message) {
  const el = byId('toast');
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 2600);
}

function copy(text, what) {
  try {
    if (N?.copyText) { N.copyText(text); toast('已复制' + (what ? ' · ' + what : '')); }
    else toast('当前环境不支持复制');
  } catch (_) { toast('复制失败'); }
}

const listHtmlCache = new WeakMap();
const listRowCache = new WeakMap();

function setListHtml(root, html, { animate = true } = {}) {
  if (!root) return;
  if (listHtmlCache.get(root) === html) return;
  const template = document.createElement('template');
  template.innerHTML = html;
  const previous = listRowCache.get(root) || new Map();
  const next = new Map();
  const retained = new Set();
  const items = [];
  let entranceIndex = 0;
  [...template.content.children].forEach((fresh, index) => {
    const key = fresh.dataset.rowKey ? 'key:' + fresh.dataset.rowKey : 'index:' + index;
    const source = fresh.outerHTML;
    const old = previous.get(key);
    const item = old?.source === source ? old.node : fresh;
    next.set(key, { source, node: item });
    retained.add(item);
    items.push(item);
    if (item === fresh && animate && !prefersReducedMotion()) {
      item.style.setProperty('--i', String(Math.min(entranceIndex++, 10)));
      item.classList.add('row-in');
      item.addEventListener('animationend', () => {
        item.classList.remove('row-in');
        item.style.removeProperty('--i');
      }, { once: true });
    }
  });
  for (const child of [...root.children]) {
    if (!retained.has(child)) child.remove();
  }
  // Remove replaced rows first so unchanged siblings keep both node and focus.
  items.forEach((item, index) => {
    const at = root.children[index];
    if (at !== item) root.insertBefore(item, at || null);
  });
  listHtmlCache.set(root, html);
  listRowCache.set(root, next);
}

function renderAll() {
  renderGateway();
  renderProviders();
  renderAutoGroups();
  renderManualGroups();
  renderPlugins();
  renderGithub();
  renderLogs();
}

function poll() {
  if (!N) return;
  renderBatteryState();
  const s = parseJson(N.getStatus(), null);
  if (!s) return;
  const raw = JSON.stringify(s);
  if (raw === lastStatusRaw) return;
  lastStatusRaw = raw;
  state.status = s;
  renderAll();
}

function applyNativeStatus(raw) {
  const s = parseJson(raw, null);
  if (s) {
    state.status = s;
    lastStatusRaw = JSON.stringify(s);
    renderGateway();
    renderGithub();
  }
}

// ---------------------------------------------------------------- gateway card

function pickModelId() {
  const groups = Array.isArray(state.status.groups) ? state.status.groups : [];
  const auto = groups.filter((g) => g.auto);
  const pick = auto.find((g) => /gpt-6/i.test(g.routeKey || '')) || auto.find((g) => /codex/i.test(g.routeKey || ''))
    || auto.find((g) => /gpt-/i.test(g.routeKey || '')) || auto[0]
    || groups.find((g) => !g.auto);
  return pick?.routeKey || 'gpt-6.1';
}

function snippetText() {
  const url = state.status.url || ('http://127.0.0.1:' + (state.cfg.port || 3425) + '/v1');
  const token = state.status.token || state.cfg.token || 'TOKEN';
  return [
    'export RELAYROUTE_API_KEY="' + token + '"',
    '',
    '# ~/.codex/config.toml',
    'model = "' + pickModelId() + '"',
    'model_provider = "relayroute"',
    '',
    '[model_providers.relayroute]',
    'name = "RelayRoute"',
    'base_url = "' + url + '"',
    'env_key = "RELAYROUTE_API_KEY"',
    'wire_api = "responses"',
    '# 上游只支持 /chat/completions 时，把上面 wire_api 改为 "chat"',
  ].join('\n');
}

function renderGateway() {
  const status = state.status || {};
  const running = !!status.running;
  const lastError = status.lastError || '';
  const dot = byId('statusDot');
  dot.className = 'status-dot' + (running ? ' on' : (lastError ? ' err' : ''));
  byId('gatewayState').textContent = running ? '网关运行中' : (lastError ? '网关启动失败' : '网关未启动');
  byId('gatewaySub').textContent = running ? 'Codex 可连接下面的地址' : '启动后把 Codex 的 Base URL 指向下面的地址';
  byId('gatewayUrl').textContent = status.url || ('http://127.0.0.1:' + (state.cfg.port || 3425) + '/v1');
  byId('gatewayToken').textContent = status.token || state.cfg.token || '（保存后生成）';
  const errorLine = byId('errorLine');
  errorLine.hidden = !lastError;
  errorLine.textContent = lastError;
  const btn = byId('toggleGateway');
  btn.textContent = running ? '停止网关' : '启动网关';
  btn.classList.toggle('primary-button', !running);
  btn.classList.toggle('secondary-button', running);
  byId('snippet').textContent = snippetText();
  const summary = status.summary || {};
  const sumEl = byId('usageSummary');
  if (summary.requests > 0) {
    sumEl.hidden = false;
    let line = '累计 ' + summary.requests + ' 次请求 · 成功 ' + (summary.successes || 0) +
      ' · tokens ↑' + (summary.inputTokens || 0) + ' ↓' + (summary.outputTokens || 0);
    if (summary.cachedTokens > 0) line += ' · 缓存 ' + summary.cachedTokens;
    if (summary.ttftMs > 0) line += ' · 平均首字 ' + (summary.ttftMs / 1000).toFixed(2) + 's';
    if (Number(summary.cost) > 0) line += ' · 约 $' + Number(summary.cost).toFixed(4);
    sumEl.textContent = line;
  } else {
    sumEl.hidden = true;
  }
  renderBatteryState();
  renderNetworkSummary();
}

function renderBatteryState() {
  const el = byId('batteryState');
  if (!el) return;
  const ignoring = N?.isIgnoringBatteryOptimizations?.() === true;
  if (ignoring) {
    el.textContent = '前台服务已启用 · 电池优化已允许（无限制）';
    el.className = 'keepalive-state ok';
  } else {
    el.textContent = '前台服务已启用 · 电池优化未允许，可能被杀后台';
    el.className = 'keepalive-state warn';
  }
}

// ---------------------------------------------------------------- reverse proxy / LAN sharing

let removedGatewayKeyIds = [];

function randomHex(bytes = 16) {
  const length = bytes * 2;
  try {
    if (globalThis.crypto?.getRandomValues) {
      const arr = new Uint8Array(bytes);
      globalThis.crypto.getRandomValues(arr);
      return [...arr].map((b) => b.toString(16).padStart(2, '0')).join('');
    }
    if (globalThis.crypto?.randomUUID) {
      return globalThis.crypto.randomUUID().replace(/-/g, '').slice(0, length);
    }
  } catch (_) { }
  let out = '';
  while (out.length < length) out += Math.random().toString(16).slice(2);
  return out.slice(0, length);
}

function gatewayKeyMasked(keyId) {
  const saved = !!N?.hasSecret?.('gateway.' + keyId);
  return saved ? '密钥已保存（••••••••）' : '未保存密钥';
}

function gatewayKeyRowHtml(k, isNew = false, secret = '') {
  const id = isNew ? '' : esc(k.id);
  const masked = isNew ? ('新生成 · ' + esc(secret.slice(0, 10)) + '…（保存后生效）') : esc(gatewayKeyMasked(k.id));
  return '<div class="key-row" data-kind="' + (isNew ? 'new' : 'existing') + '"' +
    (isNew ? ' data-secret="' + esc(secret) + '"' : ' data-id="' + id + '"') + '>' +
    '<div class="line"><input class="gw-name grow" type="text" maxlength="40" placeholder="设备 / 客户端名" value="' + esc(k.name || '') + '">' +
    '<label class="keep-check"><input class="gw-enabled" type="checkbox" ' + (k.enabled !== false ? 'checked' : '') + '> 启用</label>' +
    '<button type="button" class="sub-btn danger gw-remove">删除</button></div>' +
    '<div class="line"><code class="gw-status">' + masked + '</code>' +
    '<button type="button" class="sub-btn accent gw-copy">复制</button></div>' +
    '</div>';
}

function renderNetworkSummary() {
  const el = byId('networkSummary');
  if (!el) return;
  const status = state.status || {};
  const lan = state.cfg.networkMode === 'lan';
  const pillText = byId('devicePillText');
  const pill = byId('devicePill');
  if (lan) {
    const bind = status.bind || '0.0.0.0';
    const ext = status.externalUrl || (state.cfg.publicUrl ? state.cfg.publicUrl.replace(/\/+$/, '') + '/v1' : '');
    el.textContent = '局域网/反代开启 · 监听 ' + bind + (ext ? ' · 外部 ' + ext : '');
    el.className = 'keepalive-state warn';
    if (pillText) pillText.textContent = '局域网';
    if (pill) pill.classList.add('lan');
  } else {
    el.textContent = '仅本机 · 127.0.0.1';
    el.className = 'keepalive-state';
    if (pillText) pillText.textContent = '仅本机';
    if (pill) pill.classList.remove('lan');
  }
}

function openNetworkSettings() {
  const cfg = state.cfg;
  const mode = cfg.networkMode === 'lan' ? 'lan' : 'local';
  removedGatewayKeyIds = [];
  const rows = (cfg.gatewayKeys || []).map((k) => gatewayKeyRowHtml(k)).join('');
  const html = '<form id="networkForm">' +
    '<label class="form-field"><span>网络模式</span><select name="networkMode">' +
      '<option value="local"' + (mode === 'local' ? ' selected' : '') + '>仅本机 127.0.0.1</option>' +
      '<option value="lan"' + (mode === 'lan' ? ' selected' : '') + '>局域网 / 反代（监听 0.0.0.0）</option>' +
    '</select></label>' +
    '<label class="form-field"><span>公网 / 反代地址（可选）</span><input name="publicUrl" type="url" placeholder="https://gateway.example.com" value="' + esc(cfg.publicUrl || '') + '"></label>' +
    '<p class="form-hint">填写反代公网地址后会展示给其他设备；本机 Codex 仍然使用 127.0.0.1 的本地地址。切换网络模式会按新配置重启网关。</p>' +
    '<div class="key-section"><div class="section-line"><strong>网关 Key（远程客户端）</strong>' +
      '<button type="button" class="sub-btn accent" id="addGatewayKey">＋ 生成网关 Key</button></div>' +
      '<div id="gatewayKeyRows">' + rows + '</div>' +
      '<p class="form-hint">远程客户端，以及请求携带 X-Forwarded-For / X-Real-IP / Forwarded 头的请求，必须提供启用的网关 Key；本机回环地址仍可继续使用本地 Token。</p>' +
    '</div>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="cancelNetwork">取消</button>' +
    '<button type="submit" class="primary-button">保存网络设置</button></div>' +
    '</form>';
  showModal('反代 / 局域网共享', 'NETWORK', html);

  const form = byId('networkForm');
  const rowsEl = byId('gatewayKeyRows');
  byId('cancelNetwork').addEventListener('click', closeModal);
  byId('addGatewayKey').addEventListener('click', () => {
    const secret = 'gw_' + randomHex(16);
    rowsEl.insertAdjacentHTML('beforeend', gatewayKeyRowHtml({ name: '' }, true, secret));
  });
  rowsEl.addEventListener('click', (event) => {
    const removeBtn = event.target.closest('.gw-remove');
    if (removeBtn) {
      const row = removeBtn.closest('.key-row');
      if (row?.dataset.kind === 'existing' && row.dataset.id) removedGatewayKeyIds.push(row.dataset.id);
      row?.remove();
      return;
    }
    const copyBtn = event.target.closest('.gw-copy');
    if (copyBtn) {
      const row = copyBtn.closest('.key-row');
      if (!row) return;
      let secret = row.dataset.secret || '';
      if (!secret && row.dataset.kind === 'existing') {
        try { secret = N?.getSecret?.('gateway.' + row.dataset.id) || ''; } catch (_) { secret = ''; }
      }
      if (!secret) { toast('这个网关 Key 还没有保存密钥'); return; }
      copy(secret, '网关 Key');
    }
  });
  form.addEventListener('submit', (event) => {
    event.preventDefault();
    if (!N) { toast('请在 App 内操作'); return; }
    const publicUrl = (form.elements.publicUrl.value || '').trim().replace(/\/+$/, '');
    if (publicUrl && !/^https?:\/\//i.test(publicUrl)) {
      toast('公网地址需要以 http:// 或 https:// 开头');
      return;
    }
    const nextKeys = [];
    const pendingSecrets = [];
    for (const row of rowsEl.querySelectorAll('.key-row')) {
      const name = (row.querySelector('.gw-name')?.value || '').trim() || '客户端';
      const enabled = !!row.querySelector('.gw-enabled')?.checked;
      if (row.dataset.kind === 'existing') {
        nextKeys.push({ id: row.dataset.id, name, enabled });
      } else {
        const secret = row.dataset.secret || '';
        if (!secret) { toast('网关 Key 生成失败，请删除后重新生成'); return; }
        const id = uid('gw');
        nextKeys.push({ id, name, enabled });
        pendingSecrets.push({ id, secret });
      }
    }
    for (const item of pendingSecrets) {
      if (!N.putSecret?.('gateway.' + item.id, item.secret)) { toast('网关 Key 保存失败'); return; }
    }
    state.cfg.networkMode = form.elements.networkMode.value === 'lan' ? 'lan' : 'local';
    state.cfg.publicUrl = publicUrl;
    state.cfg.gatewayKeys = nextKeys;
    if (!saveConfigNative()) {
      for (const item of pendingSecrets) {
        try { N.removeSecret?.('gateway.' + item.id); } catch (_) { }
      }
      return;
    }
    for (const id of removedGatewayKeyIds) {
      try { N.removeSecret?.('gateway.' + id); } catch (_) { }
    }
    removedGatewayKeyIds = [];
    const savedMode = state.cfg.networkMode;
    closeModal();
    toast(savedMode === 'lan' ? '已保存 · 局域网/反代模式开启，网关按新配置重启' : '网络设置已保存 · 仅本机');
    poll();
  });
}

// ---------------------------------------------------------------- pricing / tools / MCP

function openPricingSettings() {
  const cfg = state.cfg;
  const pricingText = Object.keys(cfg.pricing || {}).length ? JSON.stringify(cfg.pricing, null, 2) : '';
  const html = '<form id="pricingForm">' +
    '<label class="form-field"><span>模型价格（JSON，USD / 1M tokens）</span><textarea name="pricing" spellcheck="false" rows="8" placeholder=\'{"gpt-6.1":{"input":1.25,"output":10,"cached":0.125}}\'>' + esc(pricingText) + '</textarea></label>' +
    '<p class="form-hint">键是模型 ID 或路由组（如 group/code），input / output / cached 分别是输入、输出、缓存命中的美元单价（每百万 tokens）。示例：<code>{"gpt-6.1":{"input":1.25,"output":10,"cached":0.125}}</code></p>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="cancelPricing">取消</button>' +
    '<button type="submit" class="primary-button">保存价格</button></div></form>';
  showModal('模型价格', 'PRICING', html);
  byId('cancelPricing').addEventListener('click', closeModal);
  byId('pricingForm').addEventListener('submit', (event) => {
    event.preventDefault();
    const raw = (event.currentTarget.elements.pricing.value || '').trim();
    let parsed = {};
    if (raw) {
      try { parsed = JSON.parse(raw); } catch (_) { toast('价格不是合法的 JSON'); return; }
    }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      toast('价格必须是一个 JSON 对象，例如 {"gpt-6.1":{"input":1.25,"output":10}}');
      return;
    }
    const clean = {};
    for (const [key, value] of Object.entries(parsed)) {
      const modelKey = String(key ?? '').trim();
      if (!modelKey) continue;
      if (!value || typeof value !== 'object' || Array.isArray(value)) {
        toast('价格项需要是对象：' + modelKey);
        return;
      }
      const entry = {};
      for (const field of ['input', 'output', 'cached']) {
        const rawValue = value[field];
        if (rawValue === undefined || rawValue === null || rawValue === '') continue;
        const n = Number(rawValue);
        if (!Number.isFinite(n) || n < 0) {
          toast('价格需要是 ≥ 0 的数字：' + modelKey + '.' + field);
          return;
        }
        entry[field] = n;
      }
      clean[modelKey] = entry;
    }
    state.cfg.pricing = clean;
    if (!saveConfigNative()) return;
    closeModal();
    toast('模型价格已保存');
  });
}

function openMcpSettings() {
  const tools = normalizeTools(state.cfg.tools);
  const hasKey = !!N?.hasSecret?.('tools.searchKey');
  const status = state.status || {};
  const mcpUrl = status.mcpUrl || ('http://127.0.0.1:' + (status.port || state.cfg.port || 3425) + '/mcp');
  const providerOptions = [
    ['', '不启用搜索'],
    ['tavily', 'Tavily'],
    ['brave', 'Brave Search'],
  ].map(([value, label]) => '<option value="' + value + '"' + (tools.searchProvider === value ? ' selected' : '') + '>' + esc(label) + '</option>').join('');
  const html = '<form id="mcpForm">' +
    '<label class="form-field"><span>联网搜索提供方</span><select name="searchProvider">' + providerOptions + '</select></label>' +
    '<label class="form-field"><span>搜索 API Key</span><input name="searchKey" type="password" autocomplete="new-password" placeholder="' + (hasKey ? '已保存，留空不改' : 'Tavily / Brave API Key') + '"></label>' +
    '<p class="form-hint">Tavily/Brave 的 API Key，保存在 Android Keystore。</p>' +
    '<label class="form-check"><input name="clearSearchKey" type="checkbox"> 清除已保存的搜索 Key</label>' +
    '<label class="form-field"><span>搜索接口地址（可选，高级 / 测试用）</span><input name="searchBaseUrl" type="url" spellcheck="false" placeholder="留空使用官方默认地址" value="' + esc(tools.searchBaseUrl) + '"></label>' +
    '<div class="endpoint-box"><span class="mini-label">MCP 地址（HTTP / Streamable）</span><code>' + esc(mcpUrl) + '</code></div>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="copyMcpUrl">复制 MCP 地址</button></div>' +
    '<p class="form-hint">Codex 的 MCP 配置里添加 HTTP/Streamable MCP 地址；工具提供 web_search 与 web_fetch，需要本地 Token 或网关 Key 鉴权。</p>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="cancelMcp">取消</button>' +
    '<button type="submit" class="primary-button">保存工具设置</button></div></form>';
  showModal('工具 / MCP', 'TOOLS & MCP', html);
  byId('cancelMcp').addEventListener('click', closeModal);
  byId('copyMcpUrl').addEventListener('click', () => copy(mcpUrl, 'MCP 地址'));
  byId('mcpForm').addEventListener('submit', (event) => {
    event.preventDefault();
    if (!N) { toast('请在 App 内操作'); return; }
    const form = event.currentTarget;
    const provider = form.elements.searchProvider.value;
    const searchKey = (form.elements.searchKey.value || '').trim();
    const clearKey = !!form.elements.clearSearchKey.checked;
    const searchBaseUrl = (form.elements.searchBaseUrl.value || '').trim();
    if (searchBaseUrl && !/^https?:\/\//i.test(searchBaseUrl)) {
      toast('搜索接口地址需要以 http:// 或 https:// 开头');
      return;
    }
    if (searchKey) {
      if (!N.putSecret?.('tools.searchKey', searchKey)) { toast('搜索 Key 保存失败'); return; }
    } else if (clearKey) {
      try { N.removeSecret?.('tools.searchKey'); } catch (_) { }
    }
    state.cfg.tools = {
      searchProvider: (provider === 'tavily' || provider === 'brave') ? provider : '',
      searchBaseUrl,
    };
    if (!saveConfigNative()) return;
    closeModal();
    toast('工具设置已保存');
  });
}

// ---------------------------------------------------------------- providers

function providerListData() {
  const fromStatus = Array.isArray(state.status.providers) ? state.status.providers : null;
  if (fromStatus) {
    return fromStatus.map((sp) => {
      if (!sp || typeof sp !== 'object') return sp;
      const cp = state.cfg.providers.find((p) => p.id === sp.id);
      if (!cp || sp.authMode) return sp;
      return { ...sp, authMode: cp.authMode || 'apikey' };
    });
  }
  return state.cfg.providers.map((p) => ({
    ...p,
    keys: (p.keys || []).map((k) => ({ ...k, hasKey: !!N?.hasSecret?.('key.' + k.id), balance: {}, state: {} })),
  }));
}

function renderProviders() {
  const root = byId('providerList');
  const providers = providerListData();
  if (!providers.length) {
    setListHtml(root, '<div class="empty-card"><strong>还没有中转站</strong>添加公益中转站的 API 地址和 Key。同一个模型出现在多个站里，会自动合并成路由组。</div>');
    return;
  }
  setListHtml(root, providers.map((p) => {
    const keys = Array.isArray(p.keys) ? p.keys : [];
    const keyRows = keys.map((k) => {
      const bal = k.balance || {};
      const known = bal.known === true && typeof bal.remaining === 'number';
      const error = bal.error ? short(bal.error, 46) : '';
      let balText = fmtBalance(bal);
      if (error) balText += ' · ' + error;
      const statsText = fmtStats(k.stats);
      const cool = Number(k.state?.cooldownUntil || 0);
      let stateText = '正常';
      let stateClass = 'key-state';
      if (!k.hasKey) { stateText = '缺 Key'; stateClass = 'key-state bad'; }
      else if (cool > Date.now()) { stateText = '冷却 ' + Math.ceil((cool - Date.now()) / 1000) + 's'; stateClass = 'key-state cool'; }
      else if (known && Number(bal.remaining) <= 0) { stateText = '余额不足'; stateClass = 'key-state bad'; }
      return '<div class="key-line"><div class="key-main"><strong>' + esc(k.name || '账号') + '</strong><small>' + esc(k.hasKey ? balText : '未保存 Key') + '</small>' +
        (statsText ? '<small>' + esc(statsText) + '</small>' : '') + '</div>' +
        '<div class="key-actions"><span class="' + stateClass + '">' + esc(stateText) + '</span><button class="tiny-button" type="button" data-action="reset-key" data-provider="' + esc(p.id) + '" data-key="' + esc(k.id) + '">重置</button></div></div>';
    }).join('');
    const models = Array.isArray(p.models) ? p.models : [];
    const chips = models.slice(0, 8).map((m) => '<span class="model-chip">' + esc(m.id) + '</span>').join('') +
      (models.length > 8 ? '<span class="model-chip">+' + (models.length - 8) + '</span>' : '');
    const armed = deleteArm.providerId === p.id && deleteArm.until > Date.now();
    const oauthMode = p.authMode === 'oauth';
    const oauthStatus = p.oauth && typeof p.oauth === 'object' ? p.oauth : {};
    const oauthConnected = oauthStatus.connected === true;
    let oauthBlock = '';
    if (oauthMode) {
      let oauthText = '未配置 OAuth 参数';
      let oauthClass = 'keepalive-state warn';
      if (oauthStatus.configured === true || oauthConnected) {
        if (oauthConnected) {
          const expiresAt = Number(oauthStatus.expiresAt || 0);
          oauthText = '已连接' + (expiresAt > 0 ? ' · 到期 ' + fmtDateTime(expiresAt) : '');
          oauthClass = 'keepalive-state ok';
        } else {
          oauthText = '未连接';
          oauthClass = 'keepalive-state';
        }
      }
      oauthBlock = '<div class="oauth-block"><span class="mini-label">OAuth 2.0</span><span class="' + oauthClass + '">' + esc(oauthText) + '</span></div>';
    }
    const keysBlock = keyRows
      ? '<div class="key-list">' + keyRows + '</div>'
      : (oauthMode ? '' : '<div class="empty-card" style="margin-top:10px;padding:10px">还没有 Key，点编辑添加账号。</div>');
    const oauthActions = oauthMode
      ? '<button class="small-button" type="button" data-action="oauth-start" data-id="' + esc(p.id) + '">OAuth 登录</button>' +
        (oauthConnected
          ? '<button class="small-button" type="button" data-action="oauth-refresh" data-id="' + esc(p.id) + '">刷新令牌</button>' +
            '<button class="small-button danger" type="button" data-action="oauth-logout" data-id="' + esc(p.id) + '">退出 OAuth</button>'
          : '')
      : '';
    return '<article class="provider-card" data-row-key="' + esc(p.id) + '">' +
      '<div class="provider-head"><div class="provider-avatar">' + esc((p.name || 'R').trim().slice(0, 1).toUpperCase()) + '</div>' +
      '<div class="provider-title"><strong>' + esc(p.name || '未命名中转站') + '</strong><small>' + esc(p.baseUrl || '未设置 Base URL') + '</small></div>' +
      (oauthMode ? '<span class="badge">OAuth</span>' : '') +
      '<span class="badge ' + (p.enabled !== false ? 'on' : 'off') + '">' + (p.enabled !== false ? '启用' : '停用') + '</span></div>' +
      keysBlock + oauthBlock +
      (chips ? '<div class="model-chips">' + chips + '</div>' : '') +
      '<div class="card-actions">' +
        oauthActions +
        '<button class="small-button" type="button" data-action="edit-provider" data-id="' + esc(p.id) + '">编辑</button>' +
        '<button class="small-button ' + (armed ? 'danger' : '') + '" type="button" data-action="delete-provider" data-id="' + esc(p.id) + '">' + (armed ? '再点一次删除' : '删除') + '</button>' +
      '</div></article>';
  }).join(''));
}

// ---------------------------------------------------------------- route groups

function memberBadge(m) {
  let cls = 'badge on';
  let text = '可用';
  if (!m.eligible) {
    const reason = String(m.reason || '不可用');
    if (reason.includes('限流')) { cls = 'badge warn'; text = '限流冷却'; }
    else if (reason.includes('余额')) { cls = 'badge bad'; text = '余额不足'; }
    else if (reason.includes('Key')) { cls = 'badge bad'; text = '缺 Key'; }
    else if (reason.includes('冷却')) { cls = 'badge warn'; text = '冷却中'; }
    else { cls = 'badge bad'; text = short(reason, 10); }
  }
  return '<span class="' + cls + ' member-badge">' + esc(text) + '</span>';
}

function groupMembersHtml(members) {
  if (!Array.isArray(members) || !members.length) {
    return '<div class="member-line"><span class="member-index">–</span><div class="member-main"><strong>没有可用线路</strong><small>检查中转站是否启用、是否有 Key</small></div></div>';
  }
  return members.map((m, index) => {
    const known = m.balanceKnown && typeof m.remaining === 'number';
    const balance = known ? (m.balanceUnit === 'percent' ? ' · 余量 ' + fmtNum(m.remaining) + '%' : ' · 余额 ' + fmtNum(m.remaining)) : '';
    let stats = '';
    if (m.requests > 0) stats += ' · ' + m.requests + '次';
    if (m.ttftMs > 0) stats += ' · 首字 ' + (m.ttftMs / 1000).toFixed(2) + 's';
    if (Number(m.cost) > 0) stats += ' · ' + fmtCost(m.cost);
    const modelLine = m.modelId + balance + stats;
    return '<div class="member-line"><span class="member-index">' + (index + 1) + '</span>' +
      '<div class="member-main"><strong>' + esc(m.providerName || m.providerId) + ' · ' + esc(m.keyName || m.keyId) + '</strong>' +
      '<small>' + esc(modelLine) + (m.reason && !m.eligible ? ' · ' + esc(short(m.reason, 30)) : '') + '</small></div>' +
      memberBadge(m) + '</div>';
  }).join('');
}

function groupCard(g, editable, cfgGroup) {
  const routeKey = editable ? ('group/' + cfgGroup.name) : (g.routeKey || g.name);
  const title = editable ? cfgGroup.name : (g.name || g.routeKey);
  const members = Array.isArray(g.members) ? g.members : [];
  const eligible = members.filter((m) => m.eligible).length;
  const routing = g.routing || 'smart';
  const stays = g.stays || 'off';
  const intentCandidates = [editable ? cfgGroup?.intent : state.cfg.autoSettings?.[routeKey]?.intent, g.intent].filter(Boolean);
  const intentOn = intentCandidates.some((it) => it.enabled === true);
  const intentLabels = intentCandidates.reduce((n, it) => Math.max(n, Object.keys(it.labels || {}).length), 0);
  const strategyText = routing + (stays !== 'off' ? ' · 保持 ' + stays : '') +
    (intentOn ? (intentLabels ? ' · 意图组' : ' · 意图') : '');
  const modelHint = editable ? ('Codex 里填 ' + routeKey) : ((g.auto && g.routeKey !== title) ? ('model = ' + g.routeKey) : ('model = ' + routeKey));
  const extras = editable
    ? '<button class="tiny-button" type="button" data-action="group-settings" data-key="' + esc(routeKey) + '" data-auto="0">策略</button>' +
      '<button class="tiny-button accent" type="button" data-action="edit-group" data-group="' + esc(cfgGroup.id) + '">编辑</button>' +
      '<button class="tiny-button danger" type="button" data-action="delete-group" data-group="' + esc(cfgGroup.id) + '">' + (deleteArm.groupId === cfgGroup.id && deleteArm.until > Date.now() ? '再点一次删除' : '删除') + '</button>'
    : '<button class="tiny-button accent" type="button" data-action="copy" data-text="' + esc(routeKey) + '">复制 model 值</button>' +
      '<button class="tiny-button" type="button" data-action="group-settings" data-key="' + esc(routeKey) + '" data-auto="1">策略</button>';
  return '<article class="group-card" data-row-key="' + esc(editable ? cfgGroup.id : routeKey) + '">' +
    '<div class="group-head"><div class="group-symbol">' + (editable ? '⇄' : 'A') + '</div>' +
    '<div class="group-title"><strong>' + esc(title) + '</strong><small>' + esc(modelHint) + ' · ' + esc(strategyText) + ' · ' + eligible + '/' + Math.max(members.length, 1) + ' 条可用</small></div>' +
    '<span class="badge ' + (eligible > 0 ? 'on' : 'off') + '">' + (editable ? 'ALIAS' : 'AUTO') + '</span></div>' +
    '<div class="group-members">' + groupMembersHtml(members) + '</div>' +
    '<div class="group-actions">' + extras + '</div></article>';
}

function renderAutoGroups() {
  const groups = (Array.isArray(state.status.groups) ? state.status.groups : []).filter((g) => g.auto && Array.isArray(g.members) && g.members.length > 0);
  byId('autoGroupCount').textContent = String(groups.length);
  setListHtml(byId('autoGroups'), groups.length
    ? groups.map((g) => groupCard(g, false, null)).join('')
    : '<div class="empty-card"><strong>还没有自动组</strong>给至少两个中转站配上相同模型 ID，就会自动出现在这里；也可以只在单个站里手动填模型。</div>');
}

function renderManualGroups() {
  const root = byId('manualGroups');
  const groups = state.cfg.groups || [];
  if (!groups.length) {
    setListHtml(root, '<div class="empty-card"><strong>还没有别名组</strong>不同站点的模型名不一致时，新建一个组把它们合在一起。</div>');
    return;
  }
  const statusGroups = Array.isArray(state.status.groups) ? state.status.groups : [];
  setListHtml(root, groups.map((cg) => {
    let sg = statusGroups.find((g) => !g.auto && g.name === cg.name);
    if (!sg) {
      sg = { routeKey: 'group/' + cg.name, name: cg.name, auto: false, members: [], routing: cg.routing || 'smart', stays: cg.stays || 'off', weights: cg.weights || {}, intent: cg.intent || {} };
    }
    return groupCard(sg, true, cg);
  }).join(''));
}

let lastLogKeys = null;

function renderLogs() {
  const logs = Array.isArray(state.status.logs) ? state.status.logs : [];
  const root = byId('logList');
  if (!root) return;
  if (!logs.length) {
    const emptyHtml = '<div class="empty-card">还没有线路动态。请求成功、切换和冷却都会记录在这里。</div>';
    if (listHtmlCache.get(root) === emptyHtml) return;
    listHtmlCache.set(root, emptyHtml);
    root.innerHTML = emptyHtml;
    lastLogKeys = [];
    return;
  }
  const list = logs.slice(-80).reverse();
  const keys = list.map((l) => String(l.t ?? '') + '\u0001' + String(l.message ?? ''));
  const signature = keys.join('\u0002');
  if (listHtmlCache.get(root) === signature) return;
  const prevKeys = lastLogKeys ? new Set(lastLogKeys) : null;
  listHtmlCache.set(root, signature);
  lastLogKeys = keys;
  root.innerHTML = list.map((l) => {
    const level = l.level === 'error' ? 'error' : (l.level === 'warn' ? 'warn' : '');
    return '<div class="log-line ' + level + '"><span class="log-time">' + esc(timeText(l.t)) + '</span><span class="log-message">' + esc(l.message || '') + '</span></div>';
  }).join('');
  if (prevKeys && !prefersReducedMotion()) {
    [...root.children].forEach((child, index) => {
      if (!prevKeys.has(keys[index])) child.classList.add('log-new');
    });
  }
}

// ---------------------------------------------------------------- config saving

function reloadLocalData() {
  state.cfg = normalizeCfg(parseJson(N?.getConfig?.(), state.cfg));
  state.status = parseJson(N?.getStatus?.(), state.status);
  lastStatusRaw = JSON.stringify(state.status);
}

function saveConfigNative() {
  if (!N) { toast('请在 App 内操作'); return false; }
  const res = parseJson(N.saveConfig(JSON.stringify(state.cfg)), { ok: false, error: '无响应' });
  if (!res.ok) { toast('保存失败：' + (res.error || '未知错误')); return false; }
  state.cfg = normalizeCfg(res.config || parseJson(N.getConfig(), state.cfg));
  state.status = parseJson(N.getStatus(), state.status);
  lastStatusRaw = JSON.stringify(state.status);
  renderAll();
  return true;
}

// ---------------------------------------------------------------- modal helpers

function showModal(title, eyebrow, html) {
  const backdrop = byId('modalBackdrop');
  byId('modalTitle').textContent = title;
  byId('modalEyebrow').textContent = eyebrow;
  byId('modalContent').innerHTML = html;
  backdrop.hidden = false;
  backdrop.classList.remove('open');
  if (!prefersReducedMotion()) void backdrop.offsetWidth;
  backdrop.classList.add('open');
  const sheet = byId('modalSheet');
  if (sheet) sheet.scrollTop = 0;
}

function closeModal() {
  const backdrop = byId('modalBackdrop');
  if (backdrop) {
    backdrop.classList.remove('open');
    backdrop.hidden = true;
  }
  byId('modalContent').innerHTML = '';
  providerDraft = null;
  groupDraft = null;
  if (activeFetchRequestId) {
    try { N?.cancel?.(activeFetchRequestId); } catch (_) { }
    activeFetchRequestId = '';
  }
}

// ---------------------------------------------------------------- provider form

function normalizeBaseUrl(raw) {
  let value = String(raw || '').trim();
  if (!value) throw new Error('请填写 API Base URL');
  value = value.replace(/\/+$/, '');
  value = value.replace(/\/(?:chat\/completions|responses\/compact|responses|models)$/i, '');
  let url;
  try { url = new URL(value); } catch (_) { throw new Error('地址格式不正确，需要 http:// 或 https://'); }
  if (!/^https?:$/.test(url.protocol)) throw new Error('地址必须以 http:// 或 https:// 开头');
  let path = url.pathname.replace(/\/+$/, '');
  if (!/\/v1$/i.test(path)) path += '/v1';
  return url.protocol + '//' + url.host + path;
}

function keyRowHtml(k) {
  return '<div class="key-row" data-kind="existing" data-id="' + esc(k.id) + '">' +
    '<div class="line"><input class="key-name grow" type="text" value="' + esc(k.name || '') + '" placeholder="账号名（可选）">' +
    '<label class="keep-check"><input class="key-enabled" type="checkbox" ' + (k.enabled !== false ? 'checked' : '') + '> 启用</label>' +
    '<button type="button" class="sub-btn danger key-remove">移除</button></div>' +
    '<div class="line"><input class="key-replace grow" type="password" placeholder="替换 Key（留空不改）" autocomplete="new-password"></div>' +
    '</div>';
}

function newKeyRowHtml() {
  return '<div class="key-row" data-kind="new">' +
    '<div class="line"><input class="key-name grow" type="text" placeholder="账号名（可选）"><button type="button" class="sub-btn danger key-remove">移除</button></div>' +
    '<div class="line"><input class="key-value" type="password" placeholder="API Key" autocomplete="new-password"></div>' +
    '</div>';
}

function openProviderForm(providerId = '') {
  const existing = state.cfg.providers.find((p) => p.id === providerId);
  providerDraft = {
    id: existing?.id || uid('p'),
    existing: !!existing,
    originalKeyIds: (existing?.keys || []).map((k) => k.id),
    originalModels: (existing?.models || []).map((m) => m.id),
  };
  const modelText = (existing?.models || []).map((m) => m.id).join('\n');
  const keysHtml = (existing?.keys || []).map(keyRowHtml).join('');
  const authMode = existing?.authMode === 'oauth' ? 'oauth' : 'apikey';
  const oauth = normalizeOAuth(existing?.oauth);
  const extraParamsText = Object.keys(oauth.extraAuthParams).length ? JSON.stringify(oauth.extraAuthParams, null, 2) : '';
  const html = '<form id="providerForm">' +
    '<label class="form-field"><span>中转站名称</span><input name="name" type="text" maxlength="40" required placeholder="例如：公益站 A" value="' + esc(existing?.name || '') + '"></label>' +
    '<label class="form-field"><span>API Base URL</span><input name="baseUrl" type="url" required placeholder="https://api.example.com/v1" value="' + esc(existing?.baseUrl || '') + '"></label>' +
    '<p class="form-hint">填 OpenAI 兼容地址，末尾 /v1 可省略；完整接口地址会自动裁剪。Codex 的请求会转发到该站。</p>' +
    '<label class="form-field"><span>认证方式</span><select name="authMode">' +
      '<option value="apikey"' + (authMode === 'apikey' ? ' selected' : '') + '>API Key（默认）</option>' +
      '<option value="oauth"' + (authMode === 'oauth' ? ' selected' : '') + '>OAuth 2.0 订阅/授权账号</option>' +
    '</select></label>' +
    '<label class="form-check"><input name="enabled" type="checkbox" ' + (existing?.enabled !== false ? 'checked' : '') + '> 启用这个中转站</label>' +
    '<label class="form-field"><span>模型 ID（每行一个，可手动填写）</span><textarea name="models" placeholder="例如：gpt-6.1&#10;codex-mini-latest">' + esc(modelText) + '</textarea></label>' +
    '<div class="section-line"><span class="form-hint">也可以从接口自动发现模型</span><button type="button" class="sub-btn accent" id="fetchModelsBtn">获取模型</button></div>' +
    '<div id="fetchHint" class="form-hint"></div>' +
    '<div id="fetchedModels" class="model-pick-list" hidden></div>' +
    '<div class="key-section"><div class="section-line"><strong>账号 / Keys</strong><button type="button" class="sub-btn accent" id="addKeyRow">＋ 添加 Key</button></div>' +
    '<div id="keyRows">' + keysHtml + '</div>' +
    '<p class="form-hint" id="oauthKeyHint" hidden>OAuth 模式使用授权账号，不需要 API Key；Keys 可以留空。</p>' +
    '<p class="form-hint">一个站有多个账号就加多个 Key；Key 只加密保存在这台手机。编辑已有 Key 时可留空不替换。</p></div>' +
    '<details class="form-details" id="oauthDetails">' +
    '<summary>OAuth 2.0 设置（authMode=oauth 时使用）</summary><div class="inner">' +
    '<label class="form-field"><span>Authorize URL</span><input name="authorizeUrl" type="text" spellcheck="false" placeholder="https://provider.example/oauth/authorize" value="' + esc(oauth.authorizeUrl) + '"></label>' +
    '<label class="form-field"><span>Token URL</span><input name="tokenUrl" type="text" spellcheck="false" placeholder="https://provider.example/oauth/token" value="' + esc(oauth.tokenUrl) + '"></label>' +
    '<label class="form-field"><span>Client ID</span><input name="clientId" type="text" spellcheck="false" placeholder="OAuth 应用 Client ID" value="' + esc(oauth.clientId) + '"></label>' +
    '<label class="form-field"><span>Client Secret</span><input name="clientSecret" type="password" autocomplete="new-password" placeholder="可选 / 公开客户端留空" value="' + esc(oauth.clientSecret) + '"></label>' +
    '<label class="form-field"><span>Scope（可选，空格分隔）</span><input name="scope" type="text" spellcheck="false" placeholder="例如 openid profile offline_access" value="' + esc(oauth.scope) + '"></label>' +
    '<label class="form-field"><span>Redirect URI</span><input name="redirectUri" type="text" spellcheck="false" placeholder="io.relayroute.mobile://oauth" value="' + esc(oauth.redirectUri) + '"></label>' +
    '<label class="form-field"><span>额外授权参数（可选 JSON 对象）</span><textarea name="extraAuthParams" spellcheck="false" rows="3" placeholder=\'{"prompt":"consent"}\'>' + esc(extraParamsText) + '</textarea></label>' +
    '<label class="form-check"><input name="usePkce" type="checkbox" ' + (oauth.usePkce ? 'checked' : '') + '> 使用 PKCE（推荐）</label>' +
    '</div></details>' +
    '<details class="form-details"><summary>余额查询（可选，留空则自动尝试标准接口）</summary><div class="inner">' +
    '<label class="form-field"><span>余额查询 URL</span><input name="balanceUrl" type="text" placeholder="https://站点/api/user/self 或含 {key} 的地址" value="' + esc(existing?.balanceUrl || '') + '"></label>' +
    '<label class="form-field"><span>余额字段路径</span><input name="balancePath" type="text" placeholder="例如 data.balance；留空自动识别" value="' + esc(existing?.balancePath || '') + '"></label>' +
    '<label class="form-field"><span>代理 URL（可选）</span><input name="proxyUrl" type="text" placeholder="http://127.0.0.1:7890 或 socks5://127.0.0.1:1080" value="' + esc(existing?.proxyUrl || '') + '"></label>' +
    '<p class="form-hint">自动模式会尝试 /v1/dashboard/billing/subscription 与 /usage；不支持的站点只按 429/402 等被动状态冷却，不会阻止请求。</p>' +
    '</div></details>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="cancelProvider">取消</button><button type="submit" class="primary-button">保存中转站</button></div>' +
    '</form>';
  showModal(existing ? '编辑中转站' : '添加中转站', 'RELAY STATION', html);

  const form = byId('providerForm');
  byId('cancelProvider').addEventListener('click', closeModal);
  const syncAuthModeUi = () => {
    const oauthOn = form.elements.authMode.value === 'oauth';
    const hint = byId('oauthKeyHint');
    if (hint) hint.hidden = !oauthOn;
    const details = byId('oauthDetails');
    if (details && oauthOn) details.open = true;
  };
  form.elements.authMode.addEventListener('change', syncAuthModeUi);
  syncAuthModeUi();
  byId('addKeyRow').addEventListener('click', () => {
    byId('keyRows').insertAdjacentHTML('beforeend', newKeyRowHtml());
  });
  byId('keyRows').addEventListener('click', (event) => {
    const btn = event.target.closest('.key-remove');
    if (btn) btn.closest('.key-row')?.remove();
  });
  byId('fetchedModels').addEventListener('click', (event) => {
    const btn = event.target.closest('[data-pick]');
    if (!btn) return;
    const boxes = byId('fetchedModels').querySelectorAll('input[type=checkbox]');
    boxes.forEach((box) => { box.checked = btn.dataset.pick === 'all'; });
  });
  byId('fetchModelsBtn').addEventListener('click', onFetchModelsForForm);
  form.addEventListener('submit', saveProviderForm);
  renderFetchedModelsForDraft(providerDraft);
}

function renderFetchedModelsForDraft(draft) {
  const box = byId('fetchedModels');
  const hint = byId('fetchHint');
  if (!box) return;
  if (!draft.discovered?.length) { box.hidden = true; box.innerHTML = ''; return; }
  const savedSet = new Set((byId('providerForm')?.elements?.models?.value || '').split(/[\r\n,，]+/).map((s) => s.trim()).filter(Boolean));
  const autoPick = savedSet.size ? savedSet : new Set(draft.discovered.filter((m) => /(gpt|codex)/i.test(m.id)).map((m) => m.id));
  box.hidden = false;
  box.innerHTML = '<div class="pick-actions"><button type="button" class="sub-btn accent" data-pick="all">全选</button><button type="button" class="sub-btn" data-pick="none">清空</button><span class="form-hint">' + (savedSet.size ? '已预选已保存模型' : '已按 GPT/Codex 关键词预选') + '</span></div>' +
    draft.discovered.map((m) => '<label class="model-pick"><input type="checkbox" data-model="' + esc(m.id) + '" ' + (autoPick.has(m.id) ? 'checked' : '') + '><span>' + esc(m.id) + (m.label && m.label !== m.id ? '<small>' + esc(m.label) + '</small>' : '') + '</span></label>').join('');
  if (hint) hint.textContent = '找到 ' + draft.discovered.length + ' 个模型；勾选后会加入模型列表（也可以手动输入）。';
}

async function onFetchModelsForForm() {
  const form = byId('providerForm');
  const button = byId('fetchModelsBtn');
  let baseUrl;
  try { baseUrl = normalizeBaseUrl(form.elements.baseUrl.value); } catch (e) { toast(e.message); return; }
  if (!N) { toast('请在 App 内操作'); return; }
  let apiKey = '';
  // 1) a key typed in this form (new or replacement) takes precedence.
  const rows = [...form.querySelectorAll('#keyRows .key-row')];
  for (const row of rows) {
    const input = row.querySelector('.key-value') || row.querySelector('.key-replace');
    if (input && input.value.trim()) { apiKey = input.value.trim(); break; }
  }
  // 2) otherwise use a saved key.
  if (!apiKey) {
    for (const row of rows) {
      if (row.dataset.kind !== 'existing') continue;
      if (row.querySelector('.key-enabled') && !row.querySelector('.key-enabled').checked) continue;
      const saved = N.getSecret('key.' + row.dataset.id);
      if (saved) { apiKey = saved; break; }
    }
  }
  if (!apiKey) { toast('请先填写或保存至少一个 API Key'); return; }
  button.disabled = true;
  button.textContent = '正在获取…';
  byId('fetchHint').textContent = '正在连接 ' + baseUrl + ' …';
  try {
    const resp = await nativeHttp(baseUrl + '/models', 'GET', { Authorization: 'Bearer ' + apiKey }, null);
    const items = parseModelItems(resp.body);
    if (!items.length) { byId('fetchHint').textContent = '接口返回了模型列表，但格式无法识别。'; toast('没有识别到模型'); return; }
    providerDraft.discovered = items;
    renderFetchedModelsForDraft(providerDraft);
  } catch (error) {
    byId('fetchHint').textContent = '获取失败：' + (error.message || '连接失败');
    toast('获取模型失败：' + (error.message || '连接失败'));
  } finally {
    if (button.isConnected) { button.disabled = false; button.textContent = '获取模型'; }
  }
}

function parseModelItems(text) {
  let parsed;
  try { parsed = JSON.parse(text); } catch (_) { throw new Error('返回的不是 JSON'); }
  const items = Array.isArray(parsed) ? parsed : (parsed && typeof parsed === 'object' ? (parsed.data || parsed.models || []) : []);
  if (!Array.isArray(items)) throw new Error('模型列表格式无法识别');
  const seen = new Set();
  const out = [];
  for (const item of items) {
    let id = '';
    let label = '';
    if (typeof item === 'string') id = item;
    else if (item && typeof item === 'object') { id = item.id || item.name || ''; label = item.name && item.name !== id ? item.name : ''; }
    id = String(id || '').trim();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    out.push({ id, label: label || id });
  }
  return out;
}

function saveProviderForm(event) {
  event.preventDefault();
  const form = byId('providerForm');
  const name = form.elements.name.value.trim();
  if (!name) { toast('请填写中转站名称'); return; }
  let baseUrl;
  try { baseUrl = normalizeBaseUrl(form.elements.baseUrl.value); } catch (e) { toast(e.message); return; }
  const rows = [...form.querySelectorAll('#keyRows .key-row')];
  const keys = [];
  const changes = [];
  const removals = [];
  for (const row of rows) {
    const kind = row.dataset.kind;
    const kname = (row.querySelector('.key-name')?.value || '').trim() || ('账号 ' + (keys.length + 1));
    if (kind === 'existing') {
      const kid = row.dataset.id;
      const enabled = !!row.querySelector('.key-enabled')?.checked;
      keys.push({ id: kid, name: kname, enabled });
      const replacement = (row.querySelector('.key-replace')?.value || '').trim();
      if (replacement) changes.push({ id: kid, value: replacement });
    } else {
      const secret = (row.querySelector('.key-value')?.value || '').trim();
      if (!secret) { toast('新添加的 Key 需要填写 API Key'); return; }
      const kid = uid('k');
      keys.push({ id: kid, name: kname, enabled: true });
      changes.push({ id: kid, value: secret });
    }
  }
  for (const kid of providerDraft.originalKeyIds) {
    if (!keys.some((k) => k.id === kid)) removals.push(kid);
  }
  for (const change of changes) {
    if (!N?.putSecret?.('key.' + change.id, change.value)) { toast('密钥保存失败'); return; }
  }
  const modelSet = new Set();
  for (const line of form.elements.models.value.split(/[\r\n,，]+/)) {
    const id = line.trim();
    if (id) modelSet.add(id);
  }
  for (const box of form.querySelectorAll('#fetchedModels input[type=checkbox]:checked')) {
    if (box.dataset.model) modelSet.add(box.dataset.model);
  }
  const authMode = form.elements.authMode.value === 'oauth' ? 'oauth' : 'apikey';
  const rawExtraParams = (form.elements.extraAuthParams.value || '').trim();
  let extraAuthParams = {};
  if (rawExtraParams) {
    try { extraAuthParams = JSON.parse(rawExtraParams); } catch (_) { toast('额外授权参数不是合法的 JSON'); return; }
    if (!extraAuthParams || typeof extraAuthParams !== 'object' || Array.isArray(extraAuthParams)) {
      toast('额外授权参数必须是一个 JSON 对象，例如 {"prompt":"consent"}');
      return;
    }
  }
  const oauth = {
    authorizeUrl: (form.elements.authorizeUrl.value || '').trim(),
    tokenUrl: (form.elements.tokenUrl.value || '').trim(),
    clientId: (form.elements.clientId.value || '').trim(),
    clientSecret: form.elements.clientSecret.value || '',
    scope: (form.elements.scope.value || '').trim(),
    redirectUri: (form.elements.redirectUri.value || '').trim() || 'io.relayroute.mobile://oauth',
    extraAuthParams,
    usePkce: !!form.elements.usePkce.checked,
  };
  const provider = {
    id: providerDraft.id,
    name,
    baseUrl,
    enabled: !!form.elements.enabled.checked,
    authMode,
    oauth,
    balanceUrl: form.elements.balanceUrl.value.trim(),
    balancePath: form.elements.balancePath.value.trim(),
    proxyUrl: form.elements.proxyUrl.value.trim(),
    keys,
    models: [...modelSet].map((id) => ({ id, label: id })),
  };
  const index = state.cfg.providers.findIndex((p) => p.id === provider.id);
  if (index >= 0) state.cfg.providers[index] = provider; else state.cfg.providers.push(provider);
  if (!saveConfigNative()) return;
  for (const kid of removals) {
    try { N?.removeSecret?.('key.' + kid); } catch (_) { }
  }
  closeModal();
  toast(state.cfg.providers.some((p) => p.id === provider.id) ? '中转站已保存' : '已保存');
  poll();
}

function armDelete(kind, id) {
  const now = Date.now();
  if (kind === 'provider') {
    if (deleteArm.providerId === id && deleteArm.until > now) {
      deleteArm.providerId = ''; deleteArm.until = 0;
      return true;
    }
    deleteArm.providerId = id; deleteArm.until = now + 3500;
    setTimeout(renderAll, 3600);
  } else {
    if (deleteArm.groupId === id && deleteArm.until > now) {
      deleteArm.groupId = ''; deleteArm.until = 0;
      return true;
    }
    deleteArm.groupId = id; deleteArm.until = now + 3500;
    setTimeout(renderAll, 3600);
  }
  renderAll();
  return false;
}

function deleteProvider(providerId) {
  const provider = state.cfg.providers.find((p) => p.id === providerId);
  if (!provider) return;
  for (const key of provider.keys || []) {
    try { N?.removeSecret?.('key.' + key.id); } catch (_) { }
  }
  state.cfg.providers = state.cfg.providers.filter((p) => p.id !== providerId);
  state.cfg.groups = state.cfg.groups.map((g) => ({
    ...g,
    members: (g.members || []).filter((m) => m.providerId !== providerId),
  })).filter((g) => g.members.length > 0);
  if (saveConfigNative()) toast('中转站已删除');
}

// ---------------------------------------------------------------- manual group form

function openGroupForm(groupId = '') {
  const existing = state.cfg.groups.find((g) => g.id === groupId);
  groupDraft = { id: existing?.id || uid('g'), editing: !!existing };
  const checked = new Set((existing?.members || []).map((m) => m.providerId + '\u0000' + m.modelId));
  const options = [];
  let rows = '';
  for (const p of state.cfg.providers) {
    for (const m of p.models || []) {
      const key = p.id + '\u0000' + m.id;
      const index = options.length;
      options.push({ key, providerId: p.id, modelId: m.id });
      rows += '<label class="member-pick"><input type="checkbox" name="member" value="' + index + '" ' + (checked.has(key) ? 'checked' : '') + '><span>' + esc(p.name || '中转站') + '</span><span class="pick-model">' + esc(m.id) + '</span></label>';
    }
  }
  if (!rows) rows = '<div class="form-hint">还没有模型：先在中转站里添加模型 ID。</div>';
  const html = '<form id="groupForm">' +
    '<label class="form-field"><span>组名</span><input name="groupName" type="text" maxlength="48" required placeholder="例如：GPT-6.1 池" value="' + esc(existing?.name || '') + '"></label>' +
    '<p class="form-hint">Codex 里填 <code>group/组名</code>。不同中转站的模型别名可以放进同一个组，请求时按余额和冷却状态择优。</p>' +
    '<div class="member-pick-list" id="groupMembers">' + rows + '</div>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="cancelGroup">取消</button><button type="submit" class="primary-button">' + (existing ? '保存修改' : '创建路由组') + '</button></div>' +
    '</form>';
  showModal(existing ? '编辑别名组' : '新建别名组', 'ALIAS GROUP', html);
  const form = byId('groupForm');
  byId('cancelGroup').addEventListener('click', closeModal);
  form.addEventListener('submit', (event) => {
    event.preventDefault();
    const name = form.elements.groupName.value.trim();
    if (!name) { toast('请填写组名'); return; }
    const dup = state.cfg.groups.find((g) => g.id !== groupDraft.id && g.name.toLowerCase() === name.toLowerCase());
    if (dup) { toast('组名已存在'); return; }
    const selected = [];
    for (const box of form.querySelectorAll('#groupMembers input[name=member]:checked')) {
      const opt = options[Number(box.value)];
      if (opt) selected.push({ providerId: opt.providerId, modelId: opt.modelId });
    }
    if (!selected.length) { toast('请至少选择一个模型'); return; }
    const existingGroup = state.cfg.groups.find((g) => g.id === groupDraft.id);
    const value = { ...(existingGroup || {}), id: groupDraft.id, name, enabled: true, members: selected };
    const index = state.cfg.groups.findIndex((g) => g.id === value.id);
    if (index >= 0) state.cfg.groups[index] = value; else state.cfg.groups.push(value);
    if (!saveConfigNative()) return;
    closeModal();
    toast(existing ? '路由组已更新' : '路由组已创建');
    poll();
  });
}

// ---------------------------------------------------------------- group routing strategy

function openGroupSettings(routeKey, isAuto) {
  const statusGroup = (state.status.groups || []).find((g) => g.routeKey === routeKey);
  let current = { routing: 'smart', stays: 'off', weights: {} };
  let currentIntent = {};
  let cfgGroup = null;
  if (isAuto) {
    const ov = state.cfg.autoSettings?.[routeKey] || {};
    current = {
      routing: statusGroup?.routing || ov.routing || 'smart',
      stays: statusGroup?.stays || ov.stays || 'off',
      weights: ov.weights || {},
    };
    currentIntent = ov.intent || statusGroup?.intent || {};
  } else {
    cfgGroup = (state.cfg.groups || []).find((g) => ('group/' + g.name) === routeKey);
    if (!cfgGroup) { toast('找不到这个路由组'); return; }
    current = { routing: cfgGroup.routing || 'smart', stays: cfgGroup.stays || 'off', weights: cfgGroup.weights || {} };
    currentIntent = cfgGroup.intent || statusGroup?.intent || {};
  }
  const intent = normalizeIntent(currentIntent);
  const intentLabelsText = Object.keys(intent.labels).length ? JSON.stringify(intent.labels, null, 2) : '';
  const members = Array.isArray(statusGroup?.members) ? statusGroup.members : [];
  const seen = new Set();
  let weightRows = '';
  for (const m of members) {
    const key = m.providerId + '|' + m.modelId;
    if (seen.has(key)) continue;
    seen.add(key);
    const w = Math.max(1, Math.min(1000, Number(current.weights?.[key]) || 1));
    weightRows += '<div class="key-row"><div class="line"><span class="grow">' + esc(m.providerName || m.providerId) +
      ' · <span class="row-note">' + esc(m.modelId) + '</span></span>' +
      '<input type="number" min="1" max="1000" step="1" class="weight-input" data-key="' + esc(key) + '" value="' + w + '" style="width:90px">' +
      '</div></div>';
  }
  if (!weightRows) weightRows = '<div class="form-hint">这个组还没有成员，先添加成员。</div>';
  const routingOptions = [
    ['smart', 'smart · 余额/余量优先（默认）'],
    ['order', 'order · 按成员顺序，首选一直用到失败'],
    ['rotate', 'rotate · 每次请求轮流切换'],
    ['usage', 'usage · 用得最少的线路优先'],
    ['fast', 'fast · 首字响应最快的线路优先'],
    ['weight', 'weight · 按权重平滑分配'],
  ].map(([v, label]) => '<option value="' + v + '"' + (current.routing === v ? ' selected' : '') + '>' + esc(label) + '</option>').join('');
  const staysOptions = [
    ['off', 'off · 不保持会话'],
    ['session', 'session · 同一会话保持 30 分钟'],
    ['auto', 'auto · 自动保持 5 分钟'],
    ['strict', 'strict · 严格固定线路（不切换）'],
  ].map(([v, label]) => '<option value="' + v + '"' + (current.stays === v ? ' selected' : '') + '>' + esc(label) + '</option>').join('');
  const html = '<form id="groupSettingsForm">' +
    '<label class="form-field"><span>路由策略</span><select name="routing">' + routingOptions + '</select></label>' +
    '<p class="form-hint">smart 会综合余额比例、冷却和可用状态；fast 会先各试一次测首字延迟，再选最快的线路；usage 按累计 tokens（没有 tokens 时按请求数）选最少的。</p>' +
    '<label class="form-field"><span>会话保持（Stays）</span><select name="stays">' + staysOptions + '</select></label>' +
    '<p class="form-hint">同一会话（Codex 的 session_id / conversation_id / prompt_cache_key）会优先留在上次成功的线路上，以复用提示词缓存；线路冷却或余额不足时会自动跳过（strict 除外）。</p>' +
    '<div class="form-field"><span>成员权重（仅 weight 策略生效，1–1000）</span>' + weightRows + '</div>' +
    '<div class="key-section intent-section">' +
      '<div class="section-line"><strong>意图路由</strong></div>' +
      '<label class="form-check"><input name="intentEnabled" type="checkbox" ' + (intent.enabled ? 'checked' : '') + '> 启用意图路由（先用分类模型判断任务类型）</label>' +
      '<label class="form-field"><span>分类模型</span><input name="intentClassifier" type="text" spellcheck="false" placeholder="分类模型，比如 gpt-6.1 或 group/cheap" value="' + esc(intent.classifier) + '"></label>' +
      '<label class="form-field"><span>标签 → 目标路由（JSON）</span><textarea name="intentLabels" spellcheck="false" rows="4" placeholder=\'{"bug":"group/code","chat":"group/fast"}\'>' + esc(intentLabelsText) + '</textarea></label>' +
      '<p class="form-hint">左边是分类模型要输出的标签，右边是目标模型/路由组；分类失败则走原组。</p>' +
    '</div>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="cancelGroupSettings">取消</button>' +
    '<button type="submit" class="primary-button">保存策略</button></div></form>';
  showModal('路由策略 · ' + routeKey, 'ROUTING STRATEGY', html);
  byId('cancelGroupSettings').addEventListener('click', closeModal);
  byId('groupSettingsForm').addEventListener('submit', (event) => {
    event.preventDefault();
    const form = event.currentTarget;
    const routing = form.elements.routing.value;
    const stays = form.elements.stays.value;
    const weights = {};
    for (const input of form.querySelectorAll('.weight-input')) {
      const n = Number(input.value);
      if (!Number.isFinite(n) || n < 1 || n > 1000) { toast('权重需要是 1–1000 的整数'); return; }
      weights[input.dataset.key] = Math.round(n);
    }
    const intentEnabled = !!form.elements.intentEnabled.checked;
    const intentClassifier = (form.elements.intentClassifier.value || '').trim();
    const rawLabels = (form.elements.intentLabels.value || '').trim();
    let intentLabels = {};
    if (rawLabels) {
      try { intentLabels = JSON.parse(rawLabels); } catch (_) { toast('意图标签不是合法的 JSON'); return; }
      if (!intentLabels || typeof intentLabels !== 'object' || Array.isArray(intentLabels)) {
        toast('意图标签必须是一个 JSON 对象，例如 {"bug":"group/code"}');
        return;
      }
      const clean = {};
      for (const [key, value] of Object.entries(intentLabels)) {
        const label = String(key ?? '').trim();
        if (!label) continue;
        if (typeof value !== 'string' || !value.trim()) {
          toast('意图标签的值需要是非空字符串：' + label);
          return;
        }
        clean[label] = value.trim();
      }
      intentLabels = clean;
    }
    const nextIntent = { enabled: intentEnabled, classifier: intentClassifier, labels: intentLabels };
    if (isAuto) {
      if (!state.cfg.autoSettings || typeof state.cfg.autoSettings !== 'object') state.cfg.autoSettings = {};
      state.cfg.autoSettings[routeKey] = { ...(state.cfg.autoSettings[routeKey] || {}), routing, stays, weights, intent: nextIntent };
    } else {
      cfgGroup.routing = routing;
      cfgGroup.stays = stays;
      cfgGroup.weights = weights;
      cfgGroup.intent = nextIntent;
    }
    if (!saveConfigNative()) return;
    closeModal();
    toast('路由策略已保存');
    poll();
  });
}

// ---------------------------------------------------------------- plugins / middleware

const SUPPORTED_PLUGINS = [
  '@magpie-community/middleware-model-map',
  '@magpie-community/middleware-param-override',
  '@magpie-community/middleware-system-prompt',
  '@magpie-community/middleware-required-array',
  '@magpie-community/middleware-word-guard',
];

const PLUGIN_HINTS = {
  '@magpie-community/middleware-model-map': {
    desc: '按映射表改写请求里的模型 ID；键可以是精确模型名或正则。',
    example: '{"mapping":{"fast":"gpt-6.1"}}',
  },
  '@magpie-community/middleware-param-override': {
    desc: '给请求参数设置固定值或删除字段，可按模型分别配置。',
    example: '{"set":{"temperature":0.2},"delete":["top_p"],"models":{"gpt-6.1":{"set":{"max_tokens":4096}}}}',
  },
  '@magpie-community/middleware-system-prompt': {
    desc: '在请求里注入或追加 system prompt。mode 可填 prepend 或 append。',
    example: '{"prompt":"你是...","mode":"prepend"}',
  },
  '@magpie-community/middleware-required-array': {
    desc: '确保请求里必需的数组字段存在（缺省时补空数组）。',
    example: '{}',
  },
  '@magpie-community/middleware-word-guard': {
    desc: '请求侧敏感词 / 正则过滤；mode 支持 reject 或 replace。',
    example: '{"words":["敏感词"],"mode":"reject"} 或 {"patterns":["regex"],"mode":"replace","replacement":"***"}',
  },
};

const PLUGIN_REGISTRY_URL = 'https://raw.githubusercontent.com/magpie-community/plugins/main/registry.json';
const pluginMarket = { loading: false, loaded: false, error: '', plugins: [], query: '' };

function pluginHint(pkg) {
  return PLUGIN_HINTS[pkg] || { desc: 'JSON 参数会原样传给插件。', example: '{}' };
}

function pluginKindLabel(kind) {
  const k = String(kind || 'middleware');
  if (k === 'middleware') return 'middleware';
  return k;
}

function renderPlugins() {
  const root = byId('pluginList');
  if (!root) return;
  const plugins = Array.isArray(state.cfg.plugins) ? state.cfg.plugins : [];
  if (!plugins.length) {
    setListHtml(root, '<div class="empty-card"><strong>还没有安装插件</strong>打开「插件市场」，安装 model-map、param-override、system-prompt、required-array、word-guard 等内置中间件，在请求发往中转站前改写或过滤请求。</div>');
    return;
  }
  setListHtml(root, plugins.map((p) => {
    const supported = SUPPORTED_PLUGINS.includes(p.package);
    const optionsText = p.options && Object.keys(p.options).length ? JSON.stringify(p.options) : '{}';
    return '<article class="provider-card plugin-card" data-row-key="' + esc(p.package) + '">' +
      '<div class="provider-head"><div class="provider-avatar">◈</div>' +
      '<div class="provider-title"><strong>' + esc(p.name || p.package) + '</strong><small>' + esc(p.package) + '</small></div>' +
      '<span class="badge">' + esc(pluginKindLabel(p.kind)) + '</span></div>' +
      '<p class="plugin-options">参数：<code>' + esc(short(optionsText, 120)) + '</code></p>' +
      (!supported ? '<p class="plugin-options warn">本机不能执行这个包（需 Bun/桌面端），仅保留配置。</p>' : '') +
      '<div class="card-actions plugin-actions">' +
        '<label class="keep-check"><input type="checkbox" data-plugin-toggle="' + esc(p.package) + '" ' + (p.enabled !== false ? 'checked' : '') + '> 启用</label>' +
        '<button class="tiny-button accent" type="button" data-action="plugin-config" data-package="' + esc(p.package) + '">配置参数</button>' +
        '<button class="tiny-button danger" type="button" data-action="plugin-remove" data-package="' + esc(p.package) + '">移除</button>' +
      '</div></article>';
  }).join(''));
}

function openPluginConfig(pkg) {
  const plugin = (state.cfg.plugins || []).find((p) => p.package === pkg);
  if (!plugin) { toast('插件不存在'); return; }
  const hint = pluginHint(pkg);
  const optionsText = JSON.stringify(plugin.options && typeof plugin.options === 'object' ? plugin.options : {}, null, 2);
  const html = '<form id="pluginConfigForm">' +
    '<p class="form-hint"><strong>' + esc(plugin.name || pkg) + '</strong><br>' + esc(hint.desc) + '</p>' +
    '<label class="form-field"><span>参数（JSON 对象）</span><textarea name="options" spellcheck="false" rows="7" placeholder="' + esc(hint.example) + '">' + esc(optionsText) + '</textarea></label>' +
    '<p class="form-hint">示例：<code>' + esc(hint.example) + '</code></p>' +
    '<div class="modal-actions"><button type="button" class="secondary-button" id="cancelPluginConfig">取消</button>' +
    '<button type="submit" class="primary-button">保存参数</button></div></form>';
  showModal('插件参数 · ' + (plugin.name || pkg), 'PLUGIN OPTIONS', html);
  byId('cancelPluginConfig').addEventListener('click', closeModal);
  byId('pluginConfigForm').addEventListener('submit', (event) => {
    event.preventDefault();
    const raw = event.currentTarget.elements.options.value.trim();
    let parsed;
    try { parsed = raw ? JSON.parse(raw) : {}; } catch (_) { toast('参数不是合法的 JSON'); return; }
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) { toast('参数必须是一个 JSON 对象，例如 {}'); return; }
    plugin.options = parsed;
    if (!saveConfigNative()) return;
    closeModal();
    toast('插件参数已保存');
  });
}

function removePlugin(pkg) {
  const plugin = (state.cfg.plugins || []).find((p) => p.package === pkg);
  if (!plugin) return;
  state.cfg.plugins = state.cfg.plugins.filter((p) => p.package !== pkg);
  if (saveConfigNative()) toast('已移除插件：' + (plugin.name || pkg));
}

function pluginSummaryText(item) {
  const summary = item?.summary;
  if (typeof summary === 'string') return summary;
  if (summary && typeof summary === 'object') return summary.zh || summary.en || '';
  return '';
}

function renderPluginMarketList() {
  const root = byId('pluginMarketList');
  const statusEl = byId('pluginMarketStatus');
  if (!root || !statusEl) return;
  if (pluginMarket.loading) {
    statusEl.textContent = '正在获取插件列表…';
    root.innerHTML = '<div class="skeleton-card" aria-hidden="true"><span class="skeleton"></span><span class="skeleton short"></span><span class="skeleton"></span></div>';
    return;
  }
  if (pluginMarket.error) {
    statusEl.textContent = '获取失败';
    root.innerHTML = '<div class="empty-card"><strong>获取插件市场失败</strong>' + esc(pluginMarket.error) +
      '<div class="market-retry"><button type="button" class="small-button accent" data-market-action="retry">重试</button></div></div>';
    return;
  }
  if (!pluginMarket.loaded) {
    statusEl.textContent = '';
    root.innerHTML = '';
    return;
  }
  const installed = new Set((state.cfg.plugins || []).map((p) => p.package));
  const supported = new Set(SUPPORTED_PLUGINS);
  const words = String(pluginMarket.query || '').toLowerCase().split(/\s+/).filter(Boolean);
  const items = pluginMarket.plugins.filter((item) => {
    if (!words.length) return true;
    const hay = [item.name || '', item.package || '', item.kind || '', pluginSummaryText(item)].join(' ').toLowerCase();
    return words.every((w) => hay.includes(w));
  });
  statusEl.textContent = '共 ' + pluginMarket.plugins.length + ' 个插件 · 已安装 ' + installed.size +
    ' 个 · 当前显示 ' + items.length + ' 个';
  if (!items.length) {
    root.innerHTML = '<div class="empty-card">没有匹配的插件。</div>';
    return;
  }
  const CAP = 300;
  const shown = items.slice(0, CAP);
  root.innerHTML = shown.map((item) => {
    const pkg = item.package;
    const isInstalled = installed.has(pkg);
    const canInstall = supported.has(pkg);
    let button;
    if (isInstalled) button = '<button type="button" class="tiny-button" disabled>已安装</button>';
    else if (canInstall) button = '<button type="button" class="tiny-button accent" data-plugin-action="install" data-package="' + esc(pkg) + '">安装</button>';
    else button = '<button type="button" class="tiny-button" disabled>暂不可用（需 Bun/桌面端）</button>';
    const desc = pluginSummaryText(item);
    return '<article class="market-item">' +
      '<div class="market-main"><strong>' + esc(item.name || pkg) + '</strong>' +
      '<small>' + esc(pkg) + '</small>' +
      (desc ? '<p>' + esc(desc) + '</p>' : '') +
      '</div><div class="market-side"><span class="badge">' + esc(pluginKindLabel(item.kind)) + '</span>' + button + '</div>' +
      '</article>';
  }).join('') + (items.length > CAP ? '<div class="form-hint">仅显示前 ' + CAP + ' 个，输入关键词缩小范围。</div>' : '');
}

async function fetchPluginRegistry() {
  pluginMarket.loading = true;
  pluginMarket.error = '';
  renderPluginMarketList();
  try {
    const resp = await nativeHttp(PLUGIN_REGISTRY_URL, 'GET', {}, null);
    const data = parseJson(resp.body, {});
    const list = Array.isArray(data.plugins) ? data.plugins : [];
    if (!list.length) throw new Error('插件列表为空');
    pluginMarket.plugins = list.filter((it) => it && typeof it === 'object' && it.package);
    pluginMarket.loaded = true;
  } catch (error) {
    pluginMarket.error = error?.message || '获取插件列表失败';
  } finally {
    pluginMarket.loading = false;
    renderPluginMarketList();
  }
}

function installPluginFromMarket(pkg) {
  if (!SUPPORTED_PLUGINS.includes(pkg)) return;
  if ((state.cfg.plugins || []).some((p) => p.package === pkg)) { toast('插件已安装'); return; }
  const item = pluginMarket.plugins.find((it) => it.package === pkg) || { package: pkg, name: pkg.split('/').pop(), kind: 'middleware' };
  const plugin = { package: pkg, name: item.name || pkg.split('/').pop(), kind: 'middleware', enabled: true, options: {} };
  state.cfg.plugins = Array.isArray(state.cfg.plugins) ? state.cfg.plugins : [];
  state.cfg.plugins.push(plugin);
  if (!saveConfigNative()) {
    state.cfg.plugins = state.cfg.plugins.filter((p) => p.package !== pkg);
    return;
  }
  renderPluginMarketList();
  toast('已安装插件：' + (plugin.name || pkg));
}

function openPluginMarket() {
  const html = '<div class="market-toolbar"><input id="pluginSearch" type="search" placeholder="搜索插件名称 / 包名 / 说明" autocomplete="off" spellcheck="false"></div>' +
    '<div id="pluginMarketStatus" class="form-hint"></div>' +
    '<div id="pluginMarketList" class="market-list"></div>';
  showModal('插件市场', 'MAGPIE PLUGINS', html);
  const search = byId('pluginSearch');
  search.value = pluginMarket.query || '';
  search.addEventListener('input', () => {
    pluginMarket.query = search.value.trim();
    renderPluginMarketList();
  });
  byId('pluginMarketList').addEventListener('click', (event) => {
    if (event.target.closest('[data-market-action="retry"]')) {
      if (!pluginMarket.loading) fetchPluginRegistry();
      return;
    }
    const btn = event.target.closest('[data-plugin-action="install"]');
    if (btn) installPluginFromMarket(btn.dataset.package);
  });
  if (!pluginMarket.loaded && !pluginMarket.loading) fetchPluginRegistry();
  renderPluginMarketList();
}

// ---------------------------------------------------------------- github sync

function githubConfig() {
  if (!state.cfg.github || typeof state.cfg.github !== 'object') {
    state.cfg.github = { gistId: '', lastSyncAt: 0, autoUpload: false };
  }
  return state.cfg.github;
}

function fmtDateTime(ms) {
  const value = Number(ms) || 0;
  if (!value) return '尚未同步';
  try {
    return new Date(value).toLocaleString('zh-CN', { hour12: false, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' });
  } catch (_) { return new Date(value).toISOString(); }
}

function renderGithub() {
  const gistEl = byId('githubGist');
  if (!gistEl) return;
  const gh = githubConfig();
  const hasToken = !!N?.hasSecret?.('github.token');
  const hasPass = !!N?.hasSecret?.('github.passphrase');
  gistEl.textContent = gh.gistId || '未设置';
  gistEl.title = gh.gistId || '';
  byId('githubLastSync').textContent = fmtDateTime(gh.lastSyncAt);
  byId('githubSecrets').textContent = 'Token ' + (hasToken ? '已保存' : '未设置') + ' · 口令 ' + (hasPass ? '已保存' : '未设置');
  byId('githubAuto').textContent = '自动上传：' + (gh.autoUpload ? '开（保存配置后自动上传）' : '关');
}

function readGithubForm() {
  const form = byId('githubForm');
  if (!form) return null;
  return {
    token: (form.elements.token.value || '').trim(),
    passphrase: form.elements.passphrase.value || '',
    gistId: (form.elements.gistId.value || '').trim(),
    autoUpload: !!form.elements.autoUpload.checked,
  };
}

function clearGithubSecretInputs() {
  const form = byId('githubForm');
  if (!form) return;
  const tokenInput = form.elements.token;
  const passInput = form.elements.passphrase;
  const hasToken = !!N?.hasSecret?.('github.token');
  const hasPass = !!N?.hasSecret?.('github.passphrase');
  if (tokenInput) {
    tokenInput.value = '';
    tokenInput.placeholder = hasToken ? '已保存，留空不改' : 'ghp_...（需要 gist 权限）';
  }
  if (passInput) {
    passInput.value = '';
    passInput.placeholder = hasPass ? '已保存，留空不改' : '至少 4 位同步口令';
  }
}

function saveGithubSettings(values, { suppressAutoUpload = false } = {}) {
  if (!N) { toast('请在 App 内操作'); return false; }
  if (values.token && !N.putSecret?.('github.token', values.token)) { toast('Token 保存失败'); return false; }
  if (values.passphrase && !N.putSecret?.('github.passphrase', values.passphrase)) { toast('同步口令保存失败'); return false; }
  const gh = githubConfig();
  gh.gistId = values.gistId;
  gh.autoUpload = suppressAutoUpload ? false : values.autoUpload;
  const res = parseJson(N.saveConfig(JSON.stringify(state.cfg)), { ok: false, error: '无响应' });
  gh.autoUpload = values.autoUpload;
  if (!res.ok) { toast('保存失败：' + (res.error || '未知错误')); return false; }
  state.cfg = normalizeCfg(res.config || parseJson(N.getConfig(), state.cfg));
  state.status = parseJson(N.getStatus(), state.status);
  lastStatusRaw = JSON.stringify(state.status);
  return true;
}

function finalizeGithubAfterAction(desiredAutoUpload) {
  reloadLocalData();
  const gh = githubConfig();
  if (!!gh.autoUpload !== !!desiredAutoUpload) {
    gh.autoUpload = !!desiredAutoUpload;
    const res = parseJson(N.saveConfig(JSON.stringify(state.cfg)), { ok: false, error: '' });
    if (res.ok) {
      state.cfg = normalizeCfg(res.config || state.cfg);
      state.status = parseJson(N.getStatus(), state.status);
      lastStatusRaw = JSON.stringify(state.status);
    }
  }
  renderAll();
  poll();
}

function runGithubUpload(values) {
  if (!saveGithubSettings(values, { suppressAutoUpload: true })) return;
  if (!values.token && !values.gistId) {
    // token may already be saved in vault; proceed anyway, engine reports missing credentials.
  }
  clearGithubSecretInputs();
  let res;
  try {
    res = parseJson(N.githubUpload(), { ok: false, error: '无响应' });
  } catch (error) {
    res = { ok: false, error: error?.message || '上传失败' };
  }
  if (!res.ok) {
    finalizeGithubAfterAction(values.autoUpload);
    toast('上传失败：' + (res.error || '未知错误'));
    return;
  }
  finalizeGithubAfterAction(values.autoUpload);
  const form = byId('githubForm');
  if (form?.elements?.gistId) form.elements.gistId.value = res.gistId || githubConfig().gistId || '';
  toast('已上传 · Gist ' + short(res.gistId || githubConfig().gistId || '', 14));
}

function runGithubDownload(values) {
  if (!saveGithubSettings(values, { suppressAutoUpload: true })) return;
  clearGithubSecretInputs();
  let res;
  try {
    res = parseJson(N.githubDownload(), { ok: false, error: '无响应' });
  } catch (error) {
    res = { ok: false, error: error?.message || '恢复失败' };
  }
  if (!res.ok) {
    finalizeGithubAfterAction(values.autoUpload);
    toast('恢复失败：' + (res.error || '未知错误'));
    return;
  }
  finalizeGithubAfterAction(values.autoUpload);
  closeModal();
  toast('已从 GitHub 恢复配置' + (res.providers != null ? ' · ' + res.providers + ' 个中转站' : ''));
}

function openGithubSettings() {
  const gh = githubConfig();
  const hasToken = !!N?.hasSecret?.('github.token');
  const hasPass = !!N?.hasSecret?.('github.passphrase');
  const html = '<form id="githubForm">' +
    '<label class="form-field"><span>GitHub Token（需要 gist 权限）</span><input name="token" type="password" autocomplete="new-password" placeholder="' + (hasToken ? '已保存，留空不改' : 'ghp_...（需要 gist 权限）') + '"></label>' +
    '<label class="form-field"><span>同步口令（用于加密配置与 Key，至少 4 位）</span><input name="passphrase" type="password" autocomplete="new-password" placeholder="' + (hasPass ? '已保存，留空不改' : '至少 4 位同步口令') + '"></label>' +
    '<label class="form-field"><span>Gist ID（可选，留空上传时自动创建私有 Gist）</span><input name="gistId" type="text" autocomplete="off" placeholder="留空自动创建" value="' + esc(gh.gistId || '') + '"></label>' +
    '<label class="form-check"><input name="autoUpload" type="checkbox" ' + (gh.autoUpload ? 'checked' : '') + '> 保存后自动上传</label>' +
    '<p class="form-hint">Token 和口令只加密保存在本机；配置备份会上传到你的私有 Gist 并加密 Key。恢复会覆盖本机配置和 Key。</p>' +
    '<div class="modal-actions">' +
      '<button type="button" class="secondary-button" id="githubUpload">上传到 GitHub</button>' +
      '<button type="button" class="secondary-button danger-outline" id="githubDownload">从 GitHub 恢复（覆盖本机）</button>' +
    '</div>' +
    '<div class="modal-actions">' +
      '<button type="button" class="secondary-button" id="cancelGithub">取消</button>' +
      '<button type="submit" class="primary-button">保存设置</button>' +
    '</div></form>';
  showModal('GitHub 云同步', 'GITHUB SYNC', html);
  byId('cancelGithub').addEventListener('click', closeModal);
  const form = byId('githubForm');
  form.addEventListener('submit', (event) => {
    event.preventDefault();
    const values = readGithubForm();
    if (!values) return;
    if (!saveGithubSettings(values)) return;
    clearGithubSecretInputs();
    renderAll();
    closeModal();
    toast('GitHub 同步设置已保存');
  });
  const uploadBtn = byId('githubUpload');
  uploadBtn.addEventListener('click', () => {
    const values = readGithubForm();
    if (!values) return;
    uploadBtn.disabled = true;
    uploadBtn.textContent = '上传中…';
    setTimeout(() => {
      try { runGithubUpload(values); }
      finally {
        if (uploadBtn.isConnected) { uploadBtn.disabled = false; uploadBtn.textContent = '上传到 GitHub'; }
      }
    }, 30);
  });
  const downloadBtn = byId('githubDownload');
  let downloadArmUntil = 0;
  let downloadTimer = 0;
  const resetDownloadArm = () => {
    downloadArmUntil = 0;
    clearTimeout(downloadTimer);
    if (downloadBtn.isConnected) {
      downloadBtn.textContent = '从 GitHub 恢复（覆盖本机）';
      downloadBtn.classList.remove('armed');
    }
  };
  downloadBtn.addEventListener('click', () => {
    const now = Date.now();
    if (downloadArmUntil > now) {
      const values = readGithubForm();
      resetDownloadArm();
      if (!values) return;
      downloadBtn.disabled = true;
      downloadBtn.textContent = '恢复中…';
      setTimeout(() => {
        try { runGithubDownload(values); }
        finally {
          if (downloadBtn.isConnected) { downloadBtn.disabled = false; downloadBtn.textContent = '从 GitHub 恢复（覆盖本机）'; }
        }
      }, 30);
      return;
    }
    downloadArmUntil = now + 3500;
    downloadBtn.textContent = '再点一次覆盖本机';
    downloadBtn.classList.add('armed');
    clearTimeout(downloadTimer);
    downloadTimer = setTimeout(() => { if (downloadArmUntil && downloadArmUntil <= Date.now()) resetDownloadArm(); }, 3600);
  });
}

// ---------------------------------------------------------------- native HTTP bridge

window.RelayRouteNativeEvent = (requestId, event) => {
  const pending = pendingHttp.get(requestId);
  if (!pending) return;
  const payload = event?.payload || {};
  if (event.type === 'line') { pending.lines.push(String(payload.line ?? '')); return; }
  if (event.type === 'httpError') {
    pendingHttp.delete(requestId);
    pending.reject(new Error('HTTP ' + (payload.status || '') + (payload.body ? ' · ' + short(payload.body, 80) : '')));
    return;
  }
  if (event.type === 'networkError') {
    pendingHttp.delete(requestId);
    pending.reject(new Error(payload.message || '连接失败'));
    return;
  }
  if (event.type === 'done') {
    pendingHttp.delete(requestId);
    pending.resolve({ status: pending.status, body: pending.lines.join('\n') });
  }
};

function nativeHttp(url, method, headers, body) {
  if (!N?.request) return Promise.reject(new Error('请在 Android App 内使用'));
  return new Promise((resolve, reject) => {
    const id = 'ui-' + (++httpSeq) + '-' + Date.now();
    pendingHttp.set(id, { lines: [], status: 0, resolve, reject });
    try {
      N.request(id, url, method || 'GET', JSON.stringify(headers || {}), body == null ? '' : JSON.stringify(body));
    } catch (error) {
      pendingHttp.delete(id);
      reject(error);
    }
  });
}

// ---------------------------------------------------------------- event wiring

function oauthBridgeResult(raw) {
  if (raw === true) return { ok: true };
  if (raw === false) return { ok: false, error: '操作失败' };
  return parseJson(raw, { ok: false, error: '无响应' });
}

function onActionClick(event) {
  const btn = event.target.closest('[data-action]');
  if (!btn) return;
  const action = btn.dataset.action;
  if (action === 'edit-provider') { openProviderForm(btn.dataset.id); return; }
  if (action === 'delete-provider') {
    if (armDelete('provider', btn.dataset.id)) deleteProvider(btn.dataset.id);
    return;
  }
  if (action === 'reset-key') {
    const out = N?.resetKey?.(btn.dataset.provider, btn.dataset.key);
    applyNativeStatus(out);
    renderProviders();
    poll();
    toast('线路状态已重置');
    return;
  }
  if (action === 'oauth-start') {
    if (!N?.oauthStart) { toast('当前版本不支持 OAuth'); return; }
    let res;
    try { res = oauthBridgeResult(N.oauthStart(btn.dataset.id)); } catch (error) { res = { ok: false, error: error?.message || '操作失败' }; }
    if (res.ok) toast('已打开浏览器，完成授权后回到 App');
    else toast('OAuth 登录失败：' + (res.error || '未知错误'));
    poll();
    renderAll();
    return;
  }
  if (action === 'oauth-refresh') {
    if (!N?.oauthRefresh) { toast('当前版本不支持 OAuth'); return; }
    let res;
    try { res = oauthBridgeResult(N.oauthRefresh(btn.dataset.id)); } catch (error) { res = { ok: false, error: error?.message || '操作失败' }; }
    if (res.ok) toast('OAuth 令牌已刷新');
    else toast('刷新令牌失败：' + (res.error || '未知错误'));
    poll();
    renderAll();
    return;
  }
  if (action === 'oauth-logout') {
    if (!N?.oauthLogout) { toast('当前版本不支持 OAuth'); return; }
    let res;
    try { res = oauthBridgeResult(N.oauthLogout(btn.dataset.id)); } catch (error) { res = { ok: false, error: error?.message || '操作失败' }; }
    if (res.ok) toast('已退出 OAuth');
    else toast('退出 OAuth 失败：' + (res.error || '未知错误'));
    poll();
    renderAll();
    return;
  }
  if (action === 'edit-group') { openGroupForm(btn.dataset.group); return; }
  if (action === 'delete-group') {
    const id = btn.dataset.group;
    if (armDelete('group', id)) {
      state.cfg.groups = state.cfg.groups.filter((g) => g.id !== id);
      if (saveConfigNative()) toast('路由组已删除');
    }
    return;
  }
  if (action === 'group-settings') { openGroupSettings(btn.dataset.key, btn.dataset.auto === '1'); return; }
  if (action === 'copy') { copy(btn.dataset.text || '', 'model 值'); }
}

byId('providerList').addEventListener('click', onActionClick);
byId('autoGroups').addEventListener('click', onActionClick);
byId('manualGroups').addEventListener('click', onActionClick);

byId('pluginList').addEventListener('click', (event) => {
  const btn = event.target.closest('[data-action]');
  if (!btn) return;
  if (btn.dataset.action === 'plugin-config') { openPluginConfig(btn.dataset.package); return; }
  if (btn.dataset.action === 'plugin-remove') { removePlugin(btn.dataset.package); return; }
});
byId('pluginList').addEventListener('change', (event) => {
  const box = event.target.closest('[data-plugin-toggle]');
  if (!box) return;
  const plugin = (state.cfg.plugins || []).find((p) => p.package === box.dataset.pluginToggle);
  if (!plugin) return;
  plugin.enabled = box.checked;
  if (saveConfigNative()) toast(box.checked ? '插件已启用' : '插件已停用');
});

byId('addProvider').addEventListener('click', () => openProviderForm());
byId('addGroup').addEventListener('click', () => openGroupForm());
byId('networkSettings').addEventListener('click', openNetworkSettings);
byId('openPluginMarket').addEventListener('click', openPluginMarket);
byId('githubSettings').addEventListener('click', openGithubSettings);
byId('pricingSettings').addEventListener('click', openPricingSettings);
byId('mcpSettings').addEventListener('click', openMcpSettings);
byId('closeModal').addEventListener('click', closeModal);
byId('modalBackdrop').addEventListener('click', (event) => {
  if (event.target === byId('modalBackdrop')) closeModal();
});

byId('copyToken').addEventListener('click', () => {
  copy(state.status.token || state.cfg.token || '', '本地 API Key');
});
byId('copySnippet').addEventListener('click', () => copy(snippetText(), 'Codex 配置'));
byId('refreshBalances').addEventListener('click', () => {
  if (!N) return;
  const out = N.refreshBalances?.();
  applyNativeStatus(out);
  toast('正在刷新余额…');
});
byId('refreshStatus').addEventListener('click', () => {
  poll();
  toast('已刷新状态');
});
byId('batterySettings').addEventListener('click', () => {
  if (!N) return;
  if (N.isIgnoringBatteryOptimizations?.() === true) {
    N.openAppDetailsSettings?.();
    toast('已打开应用信息，可设置自启动/后台运行');
  } else {
    N.openBatterySettings?.();
    toast('请在系统弹窗里允许忽略电池优化');
  }
  setTimeout(renderBatteryState, 1200);
});

byId('toggleGateway').addEventListener('click', () => {
  if (!N) { toast('请在 App 内操作'); return; }
  const btn = byId('toggleGateway');
  const wasRunning = !!state.status.running;
  btn.disabled = true;
  try {
    const out = wasRunning ? N.stopGateway?.() : N.startGateway?.();
    applyNativeStatus(out);
    renderAll();
    const nowRunning = !!state.status.running;
    if (nowRunning) toast('网关已启动');
    else toast(state.status.lastError ? ('启动失败：' + short(state.status.lastError, 60)) : '网关已停止');
  } catch (error) {
    toast('操作失败：' + (error.message || '未知错误'));
  } finally {
    btn.disabled = false;
    renderGateway();
    setTimeout(poll, 600);
  }
});

// ---------------------------------------------------------------- theme / nav / logo motion

const THEME_KEY = 'relayroute.theme';
const TAB_KEY = 'relayroute.tab';
const VIEWS = ['overview', 'providers', 'routes', 'plugins', 'sync'];
let logoWagTimer = 0;

function storageGet(key) {
  try { return localStorage.getItem(key) || ''; } catch (_) { return ''; }
}

function storageSet(key, value) {
  try { localStorage.setItem(key, value); } catch (_) { }
}

function normalizeTheme(value) {
  return window.RelayRouteTheme.normalize(value);
}

function applyTheme(mode) {
  const value = window.RelayRouteTheme.apply(mode);
  storageSet(THEME_KEY, value);
  try { N?.setThemeMode?.(value); } catch (_) { }
  const btn = byId('themeToggle');
  if (btn) {
    const label = value === 'auto' ? '自动' : (value === 'light' ? '浅色' : '深色');
    btn.setAttribute('title', '主题：' + label + '（点击切换）');
    btn.setAttribute('aria-label', '切换主题，当前：' + label);
  }
}

function cycleTheme() {
  const current = normalizeTheme(document.documentElement.dataset.themeMode);
  const next = current === 'auto' ? 'light' : (current === 'light' ? 'dark' : 'auto');
  storageSet(THEME_KEY, next);
  applyTheme(next);
}

function initTheme() {
  applyTheme(window.RelayRouteTheme.readMode());
  try {
    if (window.matchMedia) {
      const media = window.matchMedia('(prefers-color-scheme: dark)');
      const onChange = () => {
        if (document.documentElement.dataset.themeMode === 'auto') applyTheme('auto');
      };
      if (media.addEventListener) media.addEventListener('change', onChange);
      else if (media.addListener) media.addListener(onChange);
    }
  } catch (_) { }
  window.addEventListener('relayroute:themechange', () => applyTheme(window.RelayRouteTheme.readMode()));
  byId('themeToggle')?.addEventListener('click', cycleTheme);
}

function prefersReducedMotion() {
  if (document.documentElement.dataset.motion === 'reduce') return true;
  try { return !!window.matchMedia?.('(prefers-reduced-motion: reduce)').matches; }
  catch (_) { return false; }
}

function layoutNavThumb() {
  const nav = byId('viewNav');
  if (!nav) return;
  const thumb = nav.querySelector('.thumb');
  const active = nav.querySelector('.nav-tab.on');
  if (!thumb || !active) return;
  const navRect = nav.getBoundingClientRect();
  const btnRect = active.getBoundingClientRect();
  if (!btnRect.width) return;
  const x = btnRect.left - navRect.left + (nav.scrollLeft || 0);
  thumb.style.width = btnRect.width + 'px';
  thumb.style.transform = 'translateX(' + x + 'px)';
}

function switchView(view, { persist = true, scroll = true } = {}) {
  const target = VIEWS.includes(view) ? view : 'overview';
  document.querySelectorAll('.view-page').forEach((page) => {
    const on = page.dataset.view === target;
    page.hidden = !on;
    page.classList.toggle('active', on);
    page.classList.toggle('view-in', on && !prefersReducedMotion());
  });
  const nav = byId('viewNav');
  if (nav) {
    nav.querySelectorAll('.nav-tab').forEach((btn) => {
      const on = btn.dataset.view === target;
      btn.classList.toggle('on', on);
      btn.setAttribute('aria-selected', on ? 'true' : 'false');
      btn.setAttribute('tabindex', on ? '0' : '-1');
    });
  }
  if (persist) storageSet(TAB_KEY, target);
  requestAnimationFrame(() => layoutNavThumb());
  if (scroll) {
    try { window.scrollTo({ top: 0, behavior: 'auto' }); }
    catch (_) { try { window.scrollTo(0, 0); } catch (_) { } }
  }
}

function initNav() {
  const nav = byId('viewNav');
  if (!nav) return;
  nav.addEventListener('click', (event) => {
    const btn = event.target.closest ? event.target.closest('.nav-tab') : null;
    if (!btn || !btn.dataset.view) return;
    switchView(btn.dataset.view);
  });
  nav.addEventListener('keydown', (event) => {
    if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
    const tabs = [...nav.querySelectorAll('.nav-tab')];
    const index = tabs.indexOf(document.activeElement);
    if (index < 0) return;
    event.preventDefault();
    const nextIndex = event.key === 'Home' ? 0 : event.key === 'End' ? tabs.length - 1
      : (index + (event.key === 'ArrowRight' ? 1 : tabs.length - 1)) % tabs.length;
    const next = tabs[nextIndex];
    if (next) { next.focus(); switchView(next.dataset.view); }
  });
  const saved = storageGet(TAB_KEY);
  switchView(VIEWS.includes(saved) ? saved : 'overview', { persist: false, scroll: false });
  window.addEventListener('resize', () => requestAnimationFrame(() => layoutNavThumb()));
  requestAnimationFrame(() => layoutNavThumb());
  setTimeout(() => layoutNavThumb(), 120);
}

function playLogoWag() {
  const logo = byId('brandLogo');
  if (!logo) return;
  clearTimeout(logoWagTimer);
  logo.classList.remove('wag');
  if (prefersReducedMotion()) return;
  void logo.offsetWidth;
  logo.classList.add('wag');
  logoWagTimer = setTimeout(() => logo.classList.remove('wag'), 950);
}

function initLogo() {
  const brand = byId('brand') || document.querySelector('.brand');
  if (brand) {
    brand.addEventListener('click', playLogoWag);
    brand.addEventListener('keydown', (event) => {
      if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); playLogoWag(); }
    });
    brand.addEventListener('pointerenter', (event) => { if (event.pointerType === 'mouse') playLogoWag(); });
  }
  try {
    const media = window.matchMedia?.('(prefers-reduced-motion: reduce)');
    const onChange = () => {
      if (prefersReducedMotion()) {
        clearTimeout(logoWagTimer);
        byId('brandLogo')?.classList.remove('wag');
      }
    };
    if (media?.addEventListener) media.addEventListener('change', onChange);
    else if (media?.addListener) media.addListener(onChange);
  } catch (_) { }
  if (!prefersReducedMotion()) setTimeout(playLogoWag, 300);
}

// ---------------------------------------------------------------- boot

function boot() {
  initTheme();
  initNav();
  initLogo();
  reloadLocalData();
  renderAll();
  if (N) {
    setInterval(poll, 2000);
    window.addEventListener('focus', poll);
    document.addEventListener('visibilitychange', () => { if (!document.hidden) poll(); });
  }
}

boot();
