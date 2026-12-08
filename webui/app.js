// LSPosed-NG Material 3 WebUI (KernelSU / APatch WebView -> Pure-Native Rust lspctl)

const LSPCTL_BIN = "/data/adb/modules/zygisk_lsposed/lspctl";

let currentTab = "home";
let currentLogTab = "logcat";
let modFilter = "all";
let modulesCache = [];
let repoCache = [];
let appsCache = [];
let editingModule = null;
let selectedScope = new Set();
let autoLogTimer = null;
let lastRenderedLogs = "";

function ksuExec(cmd) {
  return new Promise((resolve, reject) => {
    if (typeof window.ksu !== "undefined" && typeof window.ksu.exec === "function") {
      const cb = "__lspng_cb_" + Date.now() + "_" + Math.floor(Math.random() * 1e6);
      window[cb] = (errno, stdout, stderr) => {
        delete window[cb];
        if (errno === 0) resolve(stdout || "");
        else reject(new Error((stderr || stdout || `exit ${errno}`).trim()));
      };
      window.ksu.exec(cmd, "{}", cb);
      return;
    }
    reject(new Error("PREVIEW_MODE"));
  });
}

function shQuote(s) {
  return "'" + String(s).replace(/'/g, "'\\''") + "'";
}

async function ctl(req) {
  try {
    const out = await ksuExec(`${LSPCTL_BIN} --json raw ${shQuote(JSON.stringify(req))}`);
    const res = JSON.parse(out);
    if (!res.ok) throw new Error(res.error || "daemon error");
    return res.data;
  } catch (err) {
    if (err.message === "PREVIEW_MODE") return mockCtl(req);
    throw err;
  }
}

function toast(msg) {
  const el = document.getElementById("toast");
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(window.__toastT);
  window.__toastT = setTimeout(() => el.classList.add("hidden"), 2500);
}

function showView(viewId, title, subtitle, showBack = false) {
  document.querySelectorAll(".view").forEach((v) => v.classList.remove("active"));
  document.getElementById(viewId).classList.add("active");
  document.getElementById("page-title").textContent = title;
  document.getElementById("page-subtitle").textContent = subtitle;
  document.getElementById("btn-back").classList.toggle("hidden", !showBack);
  document.getElementById("bottom-nav").classList.toggle("hidden", showBack);
}

function switchTab(tab) {
  currentTab = tab;
  document.querySelectorAll(".nav-item").forEach((b) => b.classList.toggle("active", b.dataset.tab === tab));
  if (tab === "home") {
    showView("view-home", "LSPosed-NG", "Rust Native · API 82 / 100 / 101 / 102");
    refreshHome();
  } else if (tab === "modules") {
    showView("view-modules", "模块", "按需加载 · 独立 ClassLoader 隔离");
    refreshModules();
  } else if (tab === "repo") {
    showView("view-repo", "模块仓库", "Xposed-Modules-Repo 在线索引");
    refreshRepo();
  } else if (tab === "logs") {
    showView("view-logs", "日志", "实时 Logcat、守护日志与 Hook Debug");
    refreshLogs();
  } else if (tab === "settings") {
    showView("view-settings", "设置", "反检测、dex2oat 与备份维护");
    refreshSettings();
  }
}

// ---------- HOME ----------
async function refreshHome() {
  const card = document.getElementById("home-status-card");
  try {
    const s = await ctl({ cmd: "status" });
    card.className = "m3-status-card ok";
    document.getElementById("home-status-title").textContent = "已激活 · Zygisk 模式";
    document.getElementById("home-status-sub").textContent = `${s.framework_name} ${s.framework_version} (${s.framework_version_code}) · PID ${s.pid}`;
    document.getElementById("home-api-ver").textContent = s.api_version;

    document.getElementById("m-rss").textContent = `${(s.rss_kb / 1024).toFixed(2)} MB`;
    document.getElementById("m-mods").textContent = `${s.enabled_modules} / ${s.total_modules}`;
    document.getElementById("m-inj").textContent = s.active_injections;
    document.getElementById("m-skip").textContent = s.skipped_non_scoped;

    const info = [
      ["Android 版本", `${s.android_version || "-"} (API ${s.android_sdk || "-"})`],
      ["系统架构 (ABI)", s.abi || "arm64-v8a"],
      ["内核版本", s.kernel || "-"],
      ["守护运行时长", `${s.uptime_secs} 秒`],
      ["API 兼容矩阵", "82 / 100 / 101 / 102"],
      ["dex2oat 包装", s.dex2oat_wrapper_enabled ? "已开启" : "已关闭"],
      ["Hook Debug", s.hook_debug_enabled ? "已开启" : "已关闭"],
      ["UDS Socket", s.socket_path],
      ["配置数据库", s.db_path]
    ];
    document.getElementById("home-sys-info").innerHTML = info
      .map(([k, v]) => `<div class="info-row"><span class="info-k">${k}</span><span class="info-v">${v}</span></div>`)
      .join("");

    const assets = s.memfd_cached_assets || [];
    document.getElementById("memfd-count").textContent = assets.length;
    document.getElementById("home-memfd-list").innerHTML = assets.length
      ? assets.map((a) => `<span class="chip">${a}</span>`).join("")
      : `<span class="muted small">暂无缓存资产</span>`;
  } catch (e) {
    card.className = "m3-status-card err";
    document.getElementById("home-status-title").textContent = "未激活 / 守护进程离线";
    document.getElementById("home-status-sub").textContent = e.message;
  }
}

// ---------- MODULES ----------
async function refreshModules() {
  try {
    modulesCache = (await ctl({ cmd: "module_list" })) || [];
    renderModules();
  } catch (e) {
    toast(`模块加载失败: ${e.message}`);
  }
}

function apiBadgeClass(ver) {
  if (ver >= 101) return "api102";
  if (ver === 100) return "api100";
  return "api82";
}

function renderModules() {
  const q = (document.getElementById("mod-search").value || "").toLowerCase();
  const filtered = modulesCache.filter((m) => {
    if (modFilter === "enabled" && !m.enabled) return false;
    if (modFilter === "disabled" && m.enabled) return false;
    if (modFilter === "api102" && m.api_version < 101) return false;
    if (modFilter === "api100" && m.api_version !== 100) return false;
    if (modFilter === "api82" && m.api_version >= 100) return false;
    return m.package_name.toLowerCase().includes(q) || (m.description || "").toLowerCase().includes(q);
  });

  const el = document.getElementById("module-list");
  if (!filtered.length) {
    el.innerHTML = `<div class="m3-card"><span class="muted small">没有匹配的模块</span></div>`;
    return;
  }

  el.innerHTML = filtered.map((m) => `
    <div class="mod-item" data-pkg="${m.package_name}">
      <div class="row-between">
        <div class="min-w0 mod-open-trigger" data-pkg="${m.package_name}" style="cursor:pointer;flex:1;">
          <div class="mod-title">${m.package_name}</div>
          <div class="mod-desc">${m.description || m.apk_path}</div>
        </div>
        <label class="m3-switch">
          <input type="checkbox" class="mod-sw" data-pkg="${m.package_name}" ${m.enabled ? "checked" : ""} />
          <span class="slider"></span>
        </label>
      </div>
      <div class="row-between" style="margin-top:6px;">
        <div class="row-gap">
          <span class="badge ${apiBadgeClass(m.api_version)}">API ${m.api_version}</span>
          ${m.static_scope ? `<span class="badge api100">静态作用域</span>` : ""}
          <span class="muted small">${m.scope_count} 个作用域</span>
        </div>
        <button class="m3-btn small tonal btn-open-scope" data-pkg="${m.package_name}">作用域</button>
      </div>
    </div>
  `).join("");

  el.querySelectorAll(".mod-sw").forEach((sw) => {
    sw.addEventListener("change", async (e) => {
      const pkg = e.target.dataset.pkg;
      const enable = e.target.checked;
      try {
        await ctl({ cmd: enable ? "module_enable" : "module_disable", package_name: pkg });
        const item = modulesCache.find((x) => x.package_name === pkg);
        if (item) item.enabled = enable;
        toast(`${pkg} ${enable ? "已启用" : "已禁用"}`);
      } catch (err) {
        e.target.checked = !enable;
        toast(`失败: ${err.message}`);
      }
    });
  });

  el.querySelectorAll(".btn-open-scope, .mod-open-trigger").forEach((btn) => {
    btn.addEventListener("click", () => openModuleScope(btn.dataset.pkg));
  });
}

// ---------- MODULE SCOPE & DETAIL ----------
async function openModuleScope(pkg) {
  try {
    const show = await ctl({ cmd: "module_show", package_name: pkg });
    editingModule = show.module;
    selectedScope = new Set((show.scope || []).map((s) => s.app_pkg_name));

    showView("view-scope", "作用域配置", pkg, true);
    document.getElementById("scope-mod-pkg").textContent = editingModule.package_name;
    document.getElementById("scope-mod-meta").textContent =
      `API ${editingModule.api_version} (min ${editingModule.min_api_version}) · 推荐作用域 ${(editingModule.default_scope || []).length} 个`;
    document.getElementById("scope-mod-enabled").checked = !!editingModule.enabled;

    const details = [
      ["APK 路径", editingModule.apk_path || "-"],
      ["入口类", (editingModule.init_classes || []).join(", ") || "-"],
      ["推荐作用域", (editingModule.default_scope || []).join(", ") || "无"]
    ];
    document.getElementById("scope-mod-details").innerHTML = details
      .map(([k, v]) => `<div class="info-row"><span class="info-k">${k}</span><span class="info-v">${v}</span></div>`)
      .join("");

    await loadScopeTargets();
  } catch (e) {
    toast(`读取模块详情失败: ${e.message}`);
  }
}

async function loadScopeTargets() {
  const includeSystem = document.getElementById("chk-scope-system").checked;
  appsCache = (await ctl({ cmd: "scope_targets", include_system: includeSystem, user_id: 0 })) || [];
  // Ensure "system" pseudo-target is always selectable alongside "android"
  if (!appsCache.some((a) => a.package_name === "system")) {
    appsCache.unshift({ package_name: "system", uid: 1000, user_id: 0, is_system: true, apk_path: "系统框架 (system_server)" });
  }
  renderScopeApps();
}

function renderScopeApps() {
  const q = (document.getElementById("scope-search").value || "").toLowerCase();
  const onlySelected = document.getElementById("chk-scope-selected").checked;
  const recSet = new Set((editingModule && editingModule.default_scope) || []);

  document.getElementById("scope-selected-count").textContent = `已选 ${selectedScope.size}`;

  const list = appsCache
    .filter((a) => {
      if (onlySelected && !selectedScope.has(a.package_name)) return false;
      return a.package_name.toLowerCase().includes(q);
    })
    .sort((a, b) => {
      const sa = selectedScope.has(a.package_name) ? 0 : 1;
      const sb = selectedScope.has(b.package_name) ? 0 : 1;
      if (sa !== sb) return sa - sb;
      const ra = recSet.has(a.package_name) ? 0 : 1;
      const rb = recSet.has(b.package_name) ? 0 : 1;
      if (ra !== rb) return ra - rb;
      return a.package_name.localeCompare(b.package_name);
    });

  const el = document.getElementById("scope-app-list");
  el.innerHTML = list.map((a) => {
    const isRec = recSet.has(a.package_name);
    const checked = selectedScope.has(a.package_name) ? "checked" : "";
    return `
      <label class="scope-app-row ${isRec ? "recommended" : ""}">
        <div class="min-w0">
          <div class="mod-title">${a.package_name}</div>
          <div class="muted small">UID ${a.uid}${a.is_system ? " · 系统" : ""}${isRec ? " · 推荐" : ""}</div>
        </div>
        <input type="checkbox" class="scope-chk" data-app="${a.package_name}" ${checked} />
      </label>`;
  }).join("");

  el.querySelectorAll(".scope-chk").forEach((chk) => {
    chk.addEventListener("change", (e) => {
      if (e.target.checked) selectedScope.add(e.target.dataset.app);
      else selectedScope.delete(e.target.dataset.app);
      document.getElementById("scope-selected-count").textContent = `已选 ${selectedScope.size}`;
    });
  });
}

// ---------- REPO (Xposed Modules Repository) ----------
async function refreshRepo(force = false) {
  const el = document.getElementById("repo-list");
  if (repoCache.length && !force) {
    renderRepo();
    return;
  }
  el.innerHTML = `<div class="m3-card"><span class="muted small">正在从 modules.lsposed.org 拉取模块仓库...</span></div>`;
  try {
    let raw = "";
    try {
      const resp = await fetch("https://modules.lsposed.org/modules.json");
      if (resp.ok) raw = await resp.text();
    } catch (_) {
      raw = await ksuExec("curl -fsSL --max-time 10 https://modules.lsposed.org/modules.json");
    }
    repoCache = JSON.parse(raw || "[]");
    if (!modulesCache.length) {
      try { modulesCache = (await ctl({ cmd: "module_list" })) || []; } catch (_) {}
    }
    renderRepo();
  } catch (e) {
    el.innerHTML = `<div class="m3-card"><span class="muted small">仓库拉取失败（需网络连接）: ${e.message}</span></div>`;
  }
}

function renderRepo() {
  const q = (document.getElementById("repo-search").value || "").toLowerCase();
  const installed = new Set(modulesCache.map((m) => m.package_name));
  const list = repoCache
    .filter((r) => !q || (r.name || "").toLowerCase().includes(q) || (r.description || "").toLowerCase().includes(q) || (r.summary || "").toLowerCase().includes(q))
    .slice(0, 80);

  const el = document.getElementById("repo-list");
  if (!list.length) {
    el.innerHTML = `<div class="m3-card"><span class="muted small">无匹配仓库模块</span></div>`;
    return;
  }
  el.innerHTML = list.map((r) => {
    const isInst = installed.has(r.name);
    const rel = (r.releases && r.releases[0]) || {};
    const url = r.url || `https://github.com/Xposed-Modules-Repo/${r.name}/releases`;
    return `
      <div class="mod-item">
        <div class="row-between">
          <div class="min-w0">
            <div class="mod-title">${r.description || r.name}</div>
            <div class="muted small">${r.name}</div>
          </div>
          ${isInst ? `<span class="badge api100">已安装</span>` : `<span class="badge api102">${rel.name || "Release"}</span>`}
        </div>
        <div class="mod-desc">${r.summary || ""}</div>
        <div class="row-between">
          <span class="muted small">${r.updatedAt ? r.updatedAt.slice(0, 10) : ""}</span>
          <button class="m3-btn small tonal btn-repo-open" data-url="${url}">打开下载页</button>
        </div>
      </div>`;
  }).join("");

  el.querySelectorAll(".btn-repo-open").forEach((b) => {
    b.addEventListener("click", async () => {
      const url = b.dataset.url;
      try { await ksuExec(`am start -a android.intent.action.VIEW -d ${shQuote(url)}`); }
      catch (_) { window.open(url, "_blank"); }
    });
  });
}

// ---------- LOGS ----------
async function refreshLogs() {
  try {
    const settings = await ctl({ cmd: "settings_get" });
    document.getElementById("chk-hook-debug").checked = !!settings.hook_debug_enabled;

    const q = (document.getElementById("log-search").value || "").toLowerCase();
    const minLevel = parseInt(document.getElementById("log-level").value || "0", 10);

    if (currentLogTab === "logcat") {
      try {
        const raw = await ksuExec(
          "if [ -s /data/adb/lspd/log/modules_ng.log ]; then tail -n 500 /data/adb/lspd/log/modules_ng.log; else logcat -d -t 300 -s LSPosed-NG:* LSPosed-Bridge:* Xposed:*; fi"
        );
        const lines = raw.split("\n").filter((l) => !q || l.toLowerCase().includes(q));
        lastRenderedLogs = lines.join("\n").trim() || "暂无模块运行日志";
      } catch (_) {
        lastRenderedLogs = "仅在真机 KernelSU/APatch 环境中可读取模块日志";
      }
    } else if (currentLogTab === "daemon") {
      const logs = (await ctl({ cmd: "logs_tail", limit: 400 })) || [];
      const lvlName = { 2: "V", 3: "D", 4: "I", 5: "W", 6: "E" };
      const lines = logs
        .filter((l) => l.level >= minLevel)
        .map((l) => {
          const ts = new Date(l.timestamp_ms).toISOString().slice(11, 23);
          return `[${ts}] ${lvlName[l.level] || l.level}/${l.tag}(${l.pid}): ${l.message}`;
        })
        .filter((line) => !q || line.toLowerCase().includes(q));
      lastRenderedLogs = lines.join("\n") || "暂无匹配日志";
    } else {
      const hooks = (await ctl({ cmd: "hook_debug_dump" })) || [];
      const filtered = hooks.filter((h) => !q || JSON.stringify(h).toLowerCase().includes(q));
      lastRenderedLogs = filtered.length
        ? JSON.stringify(filtered, null, 2)
        : "暂无 Hook Debug 记录（请先打开上方 Hook Debug 开关并重启目标应用）";
    }
    document.getElementById("log-console").textContent = lastRenderedLogs;
  } catch (e) {
    document.getElementById("log-console").textContent = `读取失败: ${e.message}`;
  }
}

// ---------- SETTINGS ----------
async function refreshSettings() {
  try {
    const s = await ctl({ cmd: "settings_get" });
    document.getElementById("set-hide-non-scoped").checked = !!s.hide_from_non_scoped;
    document.getElementById("set-dex2oat").checked = !!s.dex2oat_wrapper;
    document.getElementById("set-verbose").checked = !!s.verbose_log;
    document.getElementById("set-res-hook").checked = !!s.enable_resources_hook;
    try {
      const out = await ksuExec("[ -f /data/adb/lspd/disable_status_notification ] && echo 0 || echo 1");
      document.getElementById("set-status-notif").checked = out.trim() !== "0";
    } catch (_) {}
  } catch (e) {
    toast(`加载设置失败: ${e.message}`);
  }
}

async function backupDb() {
  try {
    const ts = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19);
    const dst = `/sdcard/Download/LSPosed-NG-modules_config-${ts}.db`;
    await ksuExec(`cp /data/adb/lspd/config/modules_config.db ${shQuote(dst)}`);
    toast(`已备份到 ${dst}`);
  } catch (e) {
    toast(`备份失败: ${e.message}`);
  }
}

function bindEvents() {
  document.querySelectorAll(".nav-item").forEach((b) =>
    b.addEventListener("click", () => switchTab(b.dataset.tab))
  );
  document.getElementById("btn-back").addEventListener("click", () => switchTab("modules"));
  document.getElementById("btn-refresh").addEventListener("click", () => {
    if (currentTab === "home") refreshHome();
    else if (currentTab === "modules") refreshModules();
    else if (currentTab === "repo") refreshRepo(true);
    else if (currentTab === "logs") refreshLogs();
    else if (currentTab === "settings") refreshSettings();
  });
  document.getElementById("repo-search").addEventListener("input", renderRepo);
  document.getElementById("btn-repo-reload").addEventListener("click", () => refreshRepo(true));
  document.getElementById("btn-log-export").addEventListener("click", async () => {
    try {
      const ts = new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19);
      const dst = `/sdcard/Download/LSPosed-NG-${ts}.log`;
      await ksuExec(`logcat -d -s LSPosed-NG:* LSPosed-Bridge:* > ${shQuote(dst)}`);
      toast(`日志已导出至 ${dst}`);
    } catch (e) {
      toast(`导出失败: ${e.message}`);
    }
  });
  document.getElementById("set-status-notif").addEventListener("change", async (e) => {
    try {
      if (e.target.checked) {
        await ksuExec("rm -f /data/adb/lspd/disable_status_notification");
        toast("已开启状态栏常驻通知");
      } else {
        await ksuExec("touch /data/adb/lspd/disable_status_notification");
        toast("已关闭状态栏常驻通知（重启后生效）");
      }
    } catch (err) {
      toast(`设置失败: ${err.message}`);
    }
  });

  document.getElementById("btn-home-rescan").addEventListener("click", async () => {
    await ctl({ cmd: "module_rescan" });
    toast("模块重新扫描完成");
    refreshHome();
  });
  document.getElementById("btn-home-backup").addEventListener("click", backupDb);
  document.getElementById("btn-set-backup").addEventListener("click", backupDb);

  document.getElementById("mod-search").addEventListener("input", renderModules);
  document.getElementById("btn-mod-rescan").addEventListener("click", async () => {
    await ctl({ cmd: "module_rescan" });
    toast("重新扫描完成");
    refreshModules();
  });
  document.querySelectorAll("#mod-filters .fchip").forEach((c) => {
    c.addEventListener("click", () => {
      document.querySelectorAll("#mod-filters .fchip").forEach((x) => x.classList.remove("active"));
      c.classList.add("active");
      modFilter = c.dataset.filter;
      renderModules();
    });
  });

  // Scope page controls
  document.getElementById("scope-mod-enabled").addEventListener("change", async (e) => {
    if (!editingModule) return;
    await ctl({ cmd: e.target.checked ? "module_enable" : "module_disable", package_name: editingModule.package_name });
    toast(`已${e.target.checked ? "启用" : "禁用"}模块`);
  });
  document.getElementById("scope-search").addEventListener("input", renderScopeApps);
  document.getElementById("chk-scope-system").addEventListener("change", loadScopeTargets);
  document.getElementById("chk-scope-selected").addEventListener("change", renderScopeApps);
  document.getElementById("btn-scope-rec").addEventListener("click", () => {
    const rec = (editingModule && editingModule.default_scope) || [];
    if (!rec.length) { toast("该模块未声明推荐作用域"); return; }
    rec.forEach((p) => selectedScope.add(p));
    renderScopeApps();
    toast(`已勾选 ${rec.length} 个推荐作用域`);
  });
  document.getElementById("btn-scope-clear").addEventListener("click", () => {
    selectedScope.clear();
    renderScopeApps();
  });
  document.getElementById("btn-scope-save").addEventListener("click", async () => {
    if (!editingModule) return;
    const targets = Array.from(selectedScope).map((app_pkg_name) => ({ app_pkg_name, user_id: 0 }));
    await ctl({ cmd: "scope_set", module_pkg: editingModule.package_name, targets });
    toast(`已保存 ${targets.length} 个作用域目标`);
  });
  document.getElementById("btn-scope-force-stop").addEventListener("click", async () => {
    const pkgs = Array.from(selectedScope).filter((p) => p !== "system" && p !== "android");
    if (!pkgs.length) { toast("没有可强停的普通应用"); return; }
    try {
      const cmd = pkgs.map((p) => `am force-stop ${shQuote(p)}`).join(" ; ");
      await ksuExec(cmd);
      toast(`已强行停止 ${pkgs.length} 个作用域应用`);
    } catch (e) {
      toast(`强停失败: ${e.message}`);
    }
  });

  // Logs controls
  document.querySelectorAll(".seg").forEach((s) => {
    s.addEventListener("click", () => {
      document.querySelectorAll(".seg").forEach((x) => x.classList.remove("active"));
      s.classList.add("active");
      currentLogTab = s.dataset.logtab;
      refreshLogs();
    });
  });
  document.getElementById("log-search").addEventListener("input", refreshLogs);
  document.getElementById("log-level").addEventListener("change", refreshLogs);
  document.getElementById("chk-hook-debug").addEventListener("change", async (e) => {
    await ctl({ cmd: e.target.checked ? "hook_debug_enable" : "hook_debug_disable" });
    toast(`Hook Debug 已${e.target.checked ? "开启" : "关闭"}`);
  });
  document.getElementById("chk-log-auto").addEventListener("change", (e) => {
    clearInterval(autoLogTimer);
    if (e.target.checked) autoLogTimer = setInterval(refreshLogs, 2000);
  });
  document.getElementById("btn-log-copy").addEventListener("click", async () => {
    try { await navigator.clipboard.writeText(lastRenderedLogs); toast("日志已复制"); }
    catch (_) { toast("当前 WebView 不支持剪贴板 API"); }
  });
  document.getElementById("btn-log-clear").addEventListener("click", async () => {
    await ctl({ cmd: "logs_clear" });
    refreshLogs();
  });

  // Settings controls
  [
    ["set-hide-non-scoped", "hide_from_non_scoped"],
    ["set-dex2oat", "dex2oat_wrapper"],
    ["set-verbose", "verbose_log"],
    ["set-res-hook", "enable_resources_hook"]
  ].forEach(([id, key]) => {
    document.getElementById(id).addEventListener("change", async (e) => {
      await ctl({ cmd: "settings_update", [key]: e.target.checked });
      toast("设置已生效");
    });
  });
  document.getElementById("btn-set-disable-all").addEventListener("click", async () => {
    await ctl({ cmd: "module_disable_all" });
    toast("已禁用全部模块");
  });
  document.getElementById("btn-set-soft-reboot").addEventListener("click", async () => {
    await ctl({ cmd: "stop", emulated_soft_reboot: true });
    toast("已通知 lspd 停止");
  });
}

function mockCtl(req) {
  if (req.cmd === "status") {
    return {
      framework_name: "LSPosed-NG", framework_version: "3.0.0-ng", framework_version_code: 8000,
      api_version: 102, pid: 1655, uptime_secs: 120, rss_kb: 5836, total_modules: 68, enabled_modules: 43,
      active_injections: 31, skipped_non_scoped: 111, hook_debug_enabled: false, dex2oat_wrapper_enabled: true,
      socket_path: "/data/adb/lspd/run/lspd.sock", db_path: "/data/adb/lspd/config/modules_config.db",
      android_version: "16", android_sdk: "36", abi: "arm64-v8a", kernel: "6.6.66-android15",
      memfd_cached_assets: ["bridge:arm64-v8a", "framework-core.dex", "framework-api82.dex", "framework-api100.dex", "framework-api102.dex"]
    };
  }
  if (req.cmd === "module_list") return [];
  if (req.cmd === "settings_get") return { verbose_log: false, dex2oat_wrapper: true, enable_resources_hook: false, hide_from_non_scoped: true, hook_debug_enabled: false };
  return [];
}

bindEvents();
switchTab("home");
