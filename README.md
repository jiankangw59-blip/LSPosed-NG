# LSPosed-NG

基于**分层混合架构**重写的下一代 LSPosed 框架（对标 LSPosed v2.2.2-7962 / Modern Xposed **API 102**，支持 Android 9 ~ 17）。

## 分层架构

| 模块层 | 运行位置 | 实现语言 | 核心特性 |
| --- | --- | --- | --- |
| **守护进程 (`lspd`) & CLI (`lspctl`)** | 独立常驻进程 | **Rust** (`crates/lspd`, `crates/lspctl`) | 彻底脱离 `app_process` / ART，原生 `epoll` + Unix Domain Socket + `SCM_RIGHTS` FD 传递，常驻内存压至数 MB；兼容 `/data/adb/lspd/config/modules_config.db` Schema；原生毫秒级 `lspctl --json` CLI。 |
| **Zygisk 注入加载层** | `zygote` / App 进程 | **精简 C++20** (`native/zygisk`) | `-fno-exceptions -fno-rtti -DANDROID_STL=none`，零 STL 运行时依赖、体积极小。非作用域进程直接设置 `DLCLOSE_MODULE_LIBRARY` 卸载自身，**零 DEX 加载、零 LSPlant 初始化、零内存残留**。 |
| **ART Hook 引擎与桥接** | 仅作用域 App 进程内 | **C++** (`native/bridge`) | 复用上游最新 **LSPlant** + 静态 **Dobby** + 自研 `libart.so` ELF 符号解析器，通过 `memfd` + `android_dlopen_ext(ANDROID_DLEXT_USE_LIBRARY_FD)` 纯匿名内存加载，隐藏导出符号并剥离调试信息。 |
| **精简 Java 框架层** | 仅作用域 App ART 内 | **精简 Java** (`java/core`, `java/api82`, `java/api100`, `java/api102`) | 拆分为 4 个独立 DEX：`framework-core.dex`、`framework-api82.dex`（旧版 API 82）、`framework-api100.dex`（Modern API 100 独立子 ClassLoader 隔离）、`framework-api102.dex`（完整对标 v2.2.2 **API 101 / 102**），通过 `memfd` + `InMemoryDexClassLoader` 按需加载，四代 API 可在同一进程内无冲突共存。 |
| **管理界面 (WebUI)** | KernelSU / APatch WebUI | **原生 HTML/CSS/JS** (`webui/`) | 标准 `webroot/` 零寄生管理器，通过 `ksu.exec` 调用原生 Rust `lspctl --json` 实现状态监控、模块开关、作用域配置、日志与 Hook Debug 追踪。 |
| **dex2oat 包装与 ZN Companion** | `artd` / `installd` | **精简 C++** (`native/dex2oat`, `module/zn_modules.*.txt`) | 防止 Android 9 ~ 17 AOT 内联破坏 Hook，兼容 ZygiskNext companion 配置。 |

## GitHub Actions 云端编译

本项目默认通过 `.github/workflows/build.yml` 在 GitHub Actions (`ubuntu-latest`) 上完成全量交叉编译与模块打包，无需在性能受限的本地机器编译 NDK / LSPlant / Rust Android 目标：

1. 自动运行 Rust 单元测试 (`cargo test --workspace`)。
2. 交叉编译 Rust `lspd` & `lspctl` (`aarch64-linux-android`，`opt-level = "z"` + LTO + strip)。
3. 拉取并编译上游最新 `LSPosed/LSPlant`（standalone 静态库，适配 Android 9~17）与 `jmpews/Dobby`（静态库）。
4. 使用 NDK 编译 `libzygisk_loader.so`、`dex2oat_wrapper`、`libpreload.so`（`-DANDROID_STL=none`）以及 `liblspd_bridge.so`（`-DANDROID_STL=c++_static`），并自动用 `readelf` 校验零 `libc++_shared.so` 依赖。
5. 使用 `javac` + Android `d8` 编译 `framework-core.dex`、`framework-api102.dex`、`framework-api82.dex`。
6. 打包为可直接刷入 Magisk / KernelSU / APatch 的 `LSPosed-NG-v3.0.0-arm64-v8a-release.zip` 并上传至 Actions Artifacts。

## 目录结构

```
├── crates/
│   ├── protocol/      # Rust/C++ 共用二进制 IPC 协议与控制 JSON 模型
│   ├── lspd/          # 纯原生 Rust 守护进程 (epoll + UDS + SCM_RIGHTS + SQLite + memfd)
│   └── lspctl/        # 纯原生 Rust CLI (对标 v2.2.2 lspctl --json)
├── native/
│   ├── common/        # 零 STL C++ IPC 协议与 UDS 客户端
│   ├── zygisk/        # 极简 C++ Zygisk v5 加载器与 Companion 转发
│   ├── bridge/        # LSPlant + Dobby + ELF 符号解析器 + JNI HookBridge
│   ├── dex2oat/       # 精简 C++ dex2oat 包装器
│   └── preload/       # 极简 libpreload.so
├── java/
│   ├── core/          # framework-core.dex (HookBridge / Bootstrap / IpcBridge)
│   ├── api102/        # framework-api102.dex (Modern Xposed API 100-102 完整实现)
│   └── api82/         # framework-api82.dex (Legacy Xposed API 82 按需兼容层)
├── webui/             # KernelSU / APatch 标准 WebUI
├── module/            # Magisk / KernelSU / APatch 模块模板与 sepolicy/zn_modules
└── scripts/           # DEX 编译与模块 ZIP 打包脚本
```
