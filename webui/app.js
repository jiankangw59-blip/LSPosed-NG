// KernelSU / APatch WebUI bridge -> Pure-Native Rust `lspctl --json raw '<json>'`

const LSPCTL_BIN = "/data/adb/modules/zygisk_lsposed/lspctl";
let cachedModules = [];
let cachedApps = [];
let editingModulePkg = null;
let selectedScopeSet = new Set();

function ksuExec(cmd) {
  return new Promise((resolve, reject) => {
    if (typeof window.ksu !== "undefined" && typeof window.ksu.exec === "function") {
      const cbName = "__lspn_cb_" + Date.now() + "_" + Math.floor(Math.random() * 100000);
      window[cbName] = (errno, stdout, stderr) => {
        delete window[cbName];
        if (errno === 0) resolve(stdout || "");
        else reject(new Error(stderr || stdout || `exit ${errno}`));
      };
      window.ksu.exec(cmd, "{}", cbName);
      return;
    }
    reject(new Error("PREVIEW_MODE"));
  });
}

function shellQuote(str) {
  return "'" + String(str).replace(/'/g, "'\\''") + "'";
}

async function ctl(reqObj) {
  const payload = JSON.stringify(reqObj);
  try {
    const out = await ksuExec(`${LSPCTL_BIN} --json raw ${shellQuote(payload)}`);
    const parsed = JSON.parse(out);
    if (!parsed.ok) throw new Error(parsed.error || "daemon error");
    return parsed.data;
  } catch (err) {
    if (err.message === "PREVIEW_MODE") {
      return mockCtl(reqObj);
    }
    throw err;
  }
}

function mockCtl(req) {
  switch (req.cmd) {
    case "status":
      return {
        framework_name: "LSPosed-NG (Preview)",
        framework_version: "3.0.0-ng",
        framework_version_code: 8000,
        api_version: 102,
        pid: 1337,
        uptime_secs: 420,
        rss_kb: 3120,
        total_modules: 2,
        enabled_modules: 1,
        active_injections: 4,
        skipped_non_scoped: 86,
        hook_debug_enabled: false,
        dex2oat_wrapper_enabled: true,
        socket_path: "/data/adb/lspd/run/lspd.sock",
        db_path: "/data/adb/lspd/config/modules_config.db",
        memfd_cached_assets: [
          "bridge:arm64-v8a",
          "framework-core.dex",
          "framework-api82.dex",
          "framework-api102.dex"
        ]
      };
    case "module_list":
      return [
        {
          mid: 1,
          package_name: "io.github.example.modern102",
          apk_path: "/data/app/io.github.example.modern102/base.apk",
          enabled: true,
          api_version: 102,
          min_api_version: 101,
          description: "Modern API 102 module with HookBuilder & HotReload",
          init_classes: ["io.github.example.modern102.Entry"],
          scope_count: 2,
          static_scope: false
        },
        {
          mid: 2,
          package_name: "com.legacy.xposed82.mod",
          apk_path: "/data/app/com.legacy.xposed82.mod/base.apk",
          enabled: false,
          api_version: 82,
          min_api_version: 82,
          description: "Legacy Xposed API 82 module (loaded on demand)",
          init_classes: ["com.legacy.xposed82.mod.Main"],
          scope_count: 0,
          static_scope: false
        }
      ];
    case "scope_list":
      return [{ app_pkg_name: "android", user_id: 0 }, { app_pkg_name: "com.android.systemui", user_id: 0 }];
    case "scope_targets":
      return [
        { package_name: "android", uid: 1000, user_id: 0, is_system: true, apk_path: "" },
        { package_name: "com.android.systemui", uid: 10050, user_id: 0, is_system: true, apk_path: "" },
        { package_name: "com.example.demo", uid: 10234, user_id: 0, is_system: false, apk_path: "" }
      ];
    case "logs_tail":
      return [{ timestamp_ms: Date.now(), level: 4, pid: 1337, uid: 0, tag: "lspd", message: "LSPosed-NG 3.0.0-ng (API 102) preview mode" }];
    case "settings_get":
      return { verbose_log: false, dex2oat_wrapper: true, enable_resources_hook: false, hide_from_non_scoped: true, hook_debug_enabled: false };
    default:
      return {};
  }
}

function toast(msg) {
  const el = document.getElementById("toast");
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(window.__toastTimer);
  window.__toastTimer = setTimeout(() => el.classList.add("hidden"), 2400);
}

async function refreshOverview() {
  try {
    const s = await ctl({ cmd: "status" });
    document.getElementById("daemon-state-badge").textContent = `运行中 · PID ${s.pid}`;
    document.getElementById("daemon-state-badge").className = "badge ok";
    document.getElementById("fw-title").textContent = `${s.framework_name} ${s.framework_version}`;
    document.getElementById("fw-api").textContent = s.api_version;
    document.getElementById("stat-rss").textContent = `${(s.rss_kb / 1024).toFixed(2)} MB`;
    document.getElementById("stat-mods").textContent = `${s.enabled_modules} / ${s.total_modules}`;
    document.getElementById("stat-inj").textContent = s.active_injections;
    document.getElementById("stat-skip").textContent = s.skipped_non_scoped;

    const kv = [
      ["运行时长", `${s.uptime_secs}s`],
      ["版本代码", `${s.framework_version_code}`],
      ["UDS 路径", s.socket_path],
      ["数据库路径", s.db_path],
      ["dex2oat 包装", s.dex2oat_wrapper_enabled ? "已开启" : "已关闭"],
      ["Hook Debug", s.hook_debug_enabled ? "已开启" : "已关闭"]
    ];
    document.getElementById("runtime-kv").innerHTML = kv
      .map(([k, v]) => `<div class="kv-item"><dt>${k}</dt><dd>${v}</dd></div>`)
      .join("");

    document.getElementById("memfd-chips").innerHTML = (s.memfd_cached_assets || [])
      .map((a) => `<span class="chip">${a}</span>`)
      .join("") || `<span class="subtitle">无缓存资产</span>`;
  } catch (e) {
    document.getElementById("daemon-state-badge").textContent = "守护进程未连接";
    document.getElementById("daemon-state-badge").className = "badge err";
    toast(`状态获取失败: ${e.message}`);
  }
}

async function refreshModules() {
  try {
    cachedModules = (await ctl({ cmd: "module_list" })) || [];
    renderModules();
  } catch (e) {
    toast(`模块加载失败: ${e.message}`);
  }
}

function renderModules() {
  const q = (document.getElementById("mod-search").value || "").toLowerCase();
  const list = cachedModules.filter(
    (m) => m.package_name.toLowerCase().includes(q) || (m.description || "").toLowerCase().includes(q)
  );
  const container = document.getElementById("module-list");
  if (!list.length) {
    container.innerHTML = `<div class="card"><span class="subtitle">未发现 Xposed 模块</span></div>`;
    return;
  }
  container.innerHTML = list
    .map((m) => {
      const badgeCls = m.api_version >= 100 ? "api102" : "api82";
      return `
      <div class="mod-card">
        <div class="mod-top">
          <div class="mod-pkg">${m.package_name}</div>
          <input type="checkbox" class="switch mod-toggle" data-pkg="${m.package_name}" ${m.enabled ? "checked" : ""} />
        </div>
        <div class="mod-desc">${m.description || m.apk_path}</div>
        <div class="mod-meta">
          <span class="badge ${badgeCls}">API ${m.api_version}</span>
          <span class="subtitle">作用域: ${m.scope_count} 个应用</span>
          <button class="btn secondary btn-scope" data-pkg="${m.package_name}">配置作用域</button>
        </div>
      </div>`;
    })
    .join("");

  container.querySelectorAll(".mod-toggle").forEach((sw) => {
    sw.addEventListener("change", async (e) => {
      const pkg = e.target.dataset.pkg;
      const enable = e.target.checked;
      try {
        await ctl({ cmd: enable ? "module_enable" : "module_disable", package_name: pkg });
        toast(`${pkg} ${enable ? "已启用" : "已禁用"}`);
        refreshOverview();
      } catch (err) {
        e.target.checked = !enable;
        toast(`操作失败: ${err.message}`);
      }
    });
  });

  container.querySelectorAll(".btn-scope").forEach((btn) => {
    btn.addEventListener("click", () => openScopeModal(btn.dataset.pkg));
  });
}

async function openScopeModal(modulePkg) {
  editingModulePkg = modulePkg;
  document.getElementById("scope-mod-pkg").textContent = modulePkg;
  document.getElementById("scope-modal").classList.remove("hidden");
  try {
    const includeSystem = document.getElementById("chk-system-apps").checked;
    const [scopeList, targets] = await Promise.all([
      ctl({ cmd: "scope_list", module_pkg: modulePkg }),
      ctl({ cmd: "scope_targets", include_system: includeSystem, user_id: 0 })
    ]);
    selectedScopeSet = new Set((scopeList || []).map((s) => s.app_pkg_name));
    cachedApps = targets || [];
    renderScopeApps();
  } catch (e) {
    toast(`加载作用域失败: ${e.message}`);
  }
}

function renderScopeApps() {
  const q = (document.getElementById("scope-search").value || "").toLowerCase();
  const filtered = cachedApps.filter((a) => a.package_name.toLowerCase().includes(q));
  const listEl = document.getElementById("scope-app-list");
  listEl.innerHTML = filtered
    .map((a) => {
      const checked = selectedScopeSet.has(a.package_name) ? "checked" : "";
      return `
      <label class="scope-item">
        <div>
          <div><strong>${a.package_name}</strong></div>
          <small class="subtitle">UID ${a.uid}${a.is_system ? " · 系统" : ""}</small>
        </div>
        <input type="checkbox" class="scope-chk" data-app="${a.package_name}" ${checked} />
      </label>`;
    })
    .join("");

  listEl.querySelectorAll(".scope-chk").forEach((chk) => {
    chk.addEventListener("change", (e) => {
      const app = e.target.dataset.app;
      if (e.target.checked) selectedScopeSet.add(app);
      else selectedScopeSet.delete(app);
    });
  });
}

async function refreshLogs() {
  try {
    const [logs, settings] = await Promise.all([
      ctl({ cmd: "logs_tail", limit: 250 }),
      ctl({ cmd: "settings_get" })
    ]);
    document.getElementById("chk-hook-debug").checked = !!settings.hook_debug_enabled;
    const lines = (logs || []).map((l) => {
      const dt = new Date(l.timestamp_ms).toISOString().slice(11, 23);
      return `[${dt}] [P:${l.pid} U:${l.uid}] ${l.tag}: ${l.message}`;
    });
    document.getElementById("log-output").textContent = lines.length ? lines.join("\n") : "暂无日志";
  } catch (e) {
    document.getElementById("log-output").textContent = `日志读取失败: ${e.message}`;
  }
}

async function refreshSettings() {
  try {
    const s = await ctl({ cmd: "settings_get" });
    document.getElementById("set-hide-non-scoped").checked = !!s.hide_from_non_scoped;
    document.getElementById("set-dex2oat").checked = !!s.dex2oat_wrapper;
    document.getElementById("set-verbose").checked = !!s.verbose_log;
    document.getElementById("set-res-hook").checked = !!s.enable_resources_hook;
  } catch (e) {
    toast(`设置加载失败: ${e.message}`);
  }
}

function bindEvents() {
  document.querySelectorAll(".tab").forEach((t) => {
    t.addEventListener("click", () => {
      document.querySelectorAll(".tab").forEach((x) => x.classList.remove("active"));
      document.querySelectorAll(".panel").forEach((x) => x.classList.remove("active"));
      t.classList.add("active");
      document.getElementById("tab-" + t.dataset.tab).classList.add("active");
      if (t.dataset.tab === "overview") refreshOverview();
      if (t.dataset.tab === "modules") refreshModules();
      if (t.dataset.tab === "logs") refreshLogs();
      if (t.dataset.tab === "settings") refreshSettings();
    });
  });

  document.getElementById("btn-refresh").addEventListener("click", () => {
    refreshOverview();
    refreshModules();
  });
  document.getElementById("mod-search").addEventListener("input", renderModules);
  document.getElementById("btn-rescan").addEventListener("click", async () => {
    await ctl({ cmd: "module_rescan" });
    toast("已重新扫描模块");
    refreshModules();
    refreshOverview();
  });

  document.getElementById("btn-close-scope").addEventListener("click", () => {
    document.getElementById("scope-modal").classList.add("hidden");
  });
  document.getElementById("scope-search").addEventListener("input", renderScopeApps);
  document.getElementById("chk-system-apps").addEventListener("change", () => {
    if (editingModulePkg) openScopeModal(editingModulePkg);
  });
  document.getElementById("btn-scope-clear").addEventListener("click", () => {
    selectedScopeSet.clear();
    renderScopeApps();
  });
  document.getElementById("btn-scope-save").addEventListener("click", async () => {
    if (!editingModulePkg) return;
    const targets = Array.from(selectedScopeSet).map((pkg) => ({ app_pkg_name: pkg, user_id: 0 }));
    await ctl({ cmd: "scope_set", module_pkg: editingModulePkg, targets });
    toast(`已保存 ${targets.length} 个作用域目标`);
    document.getElementById("scope-modal").classList.add("hidden");
    refreshModules();
  });

  document.getElementById("chk-hook-debug").addEventListener("change", async (e) => {
    await ctl({ cmd: e.target.checked ? "hook_debug_enable" : "hook_debug_disable" });
    toast(`Hook Debug 已${e.target.checked ? "开启" : "关闭"}`);
  });
  document.getElementById("btn-dump-hooks").addEventListener("click", async () => {
    const items = await ctl({ cmd: "hook_debug_dump" });
    document.getElementById("log-output").textContent = JSON.stringify(items, null, 2);
  });
  document.getElementById("btn-clear-logs").addEventListener("click", async () => {
    await ctl({ cmd: "logs_clear" });
    refreshLogs();
  });

  const settingMap = [
    ["set-hide-non-scoped", "hide_from_non_scoped"],
    ["set-dex2oat", "dex2oat_wrapper"],
    ["set-verbose", "verbose_log"],
    ["set-res-hook", "enable_resources_hook"]
  ];
  for (const [id, key] of settingMap) {
    document.getElementById(id).addEventListener("change", async (e) => {
      await ctl({ cmd: "settings_update", [key]: e.target.checked });
      toast("设置已保存");
    });
  }

  document.getElementById("btn-disable-all").addEventListener("click", async () => {
    await ctl({ cmd: "module_disable_all" });
    toast("已禁用全部模块");
    refreshOverview();
    refreshModules();
  });
  document.getElementById("btn-soft-reboot").addEventListener("click", async () => {
    await ctl({ cmd: "stop", emulated_soft_reboot: true });
    toast("已通知 lspd 停止");
  });
}

bindEvents();
refreshOverview();
