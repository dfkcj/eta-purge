# Changelog

## 1.8.1（Eta Flat 适配 + 上游规则同步 + 低版本兼容）

### 低系统 / 低框架兼容（两个安装包）

- 提供两个安装包：`etapurge-1.8.1.apk`（Android 14+ / API 102）与 `etapurge-1.8.1-low.apk`
  （Android 13 或 libxposed API 100）。
- `minApiVersion`/`targetApiVersion` 降到 100，`minSdk` 降到 33，Android 13 可直接安装。
- 新增 `hook/HookBuilderCompat.java`：API ≥101 走原 `hook(...).setPriority/setExceptionMode/setId/intercept`
  流式链，API 100 及以下反射调用旧式 `hook(Executable, Hooker)`，hook 返回 void 时用占位句柄。
- 10 处 Hook 安装点（Prompt×2、Retry、Compaction、Permission、Subagent×2、Context×3）统一改为
  `HookBuilderCompat.Spec`。
- `RetryHook` 的 `Invoker` 泛型改为裸类型，兼容 API 100 定义。
- `ModuleMain` 对 `getFrameworkName()`/`getApiVersion()` 加 try/catch 兜底。
- 构建脚本 `scripts/build-local.sh` 增加 `VARIANT=std|low` 与 `MIN_SDK`/`MIN_API_VERSION`/`TARGET_API_VERSION`，
  同一份代码按变体产出不同 `module.prop` 与文件名。
- 构建脚本默认版本同步为 1.8.1 / 36，`check-apk.py` 版本校验同步为 API 100。

### Eta Flat 适配 + 上游规则同步

> 适配二改项目 [eta-flat](https://github.com/ZhengNan-dev/eta-flat)（应用名 Eta Flat，共存包名 `io.github.mangi.eta.coexist`）。

### 多目标包

- 作用域新增 `io.github.mangi.eta.coexist`：`scope.list`、`AndroidManifest` 的 `queries`、模块入口判断同步放开。
- `PurgeConfig` 增加 `TARGET_PACKAGES`、`isTargetPackage()`、`isTargetMainProcess()`、`basePackage()`；子进程（`:voice` 等）仍只读配置不装 Hook。
- 状态/日志/配置目录、规则目录、广播回传、启动目标、版本显示全部改为跟随实际注入的包，不再写死原版包名。
- UI 侧同时探测两个包，优先展示最近上报状态的那个；`targets` 字段列出各包是否安装与版本。

### 锚点适配（eta-flat 4.7.2）

- 提示词正文在二改版中拆进私有方法：新增 `prompt.string` 文本层注入（Hook 返回 String 的构建器，做清洗 + 追加注入），`prompt.messages` 定位失败时自动回退。
- 提示词锚点补充 `memory_get`/`skills_read`、`roleplay_boundary`、`memory_core` 等二改版仍存在的字面量组。
- 重试锚点补充 `已重试` + `次仍未恢复`（二改版已移除 `MODEL_RETRY`）。
- 子代理信封：二改版已移除 `SubagentContextEnvelope`，未解析到时标记为「不支持」而不是「缺失」，不再误导生成修复脚本。
- 新增 `detectFlavor()`：DexKit 探测 `ZhengNan-dev/eta-flat` 字面量，状态页显示当前目标是原版还是二改版。

### 清洗规则

- 56 项规则中 5 项按二改版提示词文本改写为双分支正则（14 外部内容、15 计划播报、41 Root 未确认、45 子代理派发、48 记忆不当指令），原版文本仍命中；仅「GUI 最后手段」一项在二改版无对应文本，状态显示「本段未出现」。

### 上游规则同步（可点了更新）

- 基线更新到 dsh-purge **1.8.24**（new-tools.mjs 变更，68 条补丁），指纹与 blob 同步刷新。
- 新增「更新上游规则」按钮：检测到上游变化后可一键同步——下载 6 个补丁源 → 抽取文本级
  find/replace 对 → 与内置 56 条合并去重（新增项 id 从 57 起）→ 先自动备份当前规则 →
  写入共享 `rules.json` → 注入进程按指纹自动重载 → 清掉“待跟进”提醒。
- 规则容量从固定 56 扩到 256（`PatchEngine.CAP`），规则包条目数改为动态统计。
- 状态页显示「已同步上游 x.y.z · 新增 N 条 · 共 M 条 · 时间」。

### 状态显示与 UI 优化

- 清洗命中改为**累计持久化**：按目标包写入 `patch-stats-<pkg>.json`（命中、上次扫描状态、
  扫描消息/字符、更新时间），重启 Eta 或重开模块不再清零；新增「清零累计」按钮。
- 清洗页新增统计条：当前目标/版本、规则数、启用数、累计命中、命中规则数、扫描量、统计时间。
- 命中徽标同时显示「累计 N」与「本次 M」；无注入上报时用上次落盘统计兜底。
- 目标切换条改为 chip 样式，显示各自版本与最近上报时间（读取状态 JSON 的 reportedAt，
  修掉“两个目标都显示无上报”的问题）。
- 回滚提示不再显示“（LSPosed 未连接）”：按实际结果分别提示已推送 / 已写入共享配置 / 写入失败。
- WebUI 整体排版与配色重做：渐变标题栏、胶囊标签页、卡片阴影、按钮渐变、统一徽标与列表样式。

### 构建

- `check-apk.py` 作用域断言改为接受两个目标包；其余检查（arsc 未压缩、dex 无重复 libxposed API）不变。

## 1.8.0（最终版）

> 集中修复此前积累的各类问题，作为功能定型版本；后续不再频繁迭代，仅在必要时不定期更新。
> 反馈：[酷安](https://www.coolapk.com/u/20048075) · [GitHub](https://github.com/dfkcj)

### 安装失败修复（-124）

- 修复全新安装报 `-124`：`resources.arsc` 强制未压缩存储并 4 字节对齐，`check-apk.py` 加断言防止回归。

### 卡死与黑屏修复

- 修复滑动后点顶部分组卡死：状态查询阻塞 JS 线程最长 3.6 秒，已压到 450ms 内。
- 修复打开软件全黑无反应：状态调用无异常保护导致渲染中断，现在出错也会渲染界面并提示。
- 轮询改为让路机制，用户操作时不抢 JS 线程；分组切换不再触发桥调用。

### 开关与注入

- 修复总开关关掉后子功能仍生效：三处钩子漏检总开关，已统一加门禁。
- 修复拒绝重试静默失效：`cause` 为 null 时抛 NPE 吞掉真实异常。
- 修复规则读不到 Eta 侧最新数据：候选目录漏了 `io.github.mangi.eta/files`。

### 性能与资源

- 规则探测加 500ms 缓存、状态落盘加 2 秒节流，消除高频 IO。
- 修复安装会话失败后泄漏、`PurgeApp` 流未关闭，以及状态接口单点失败导致整页空白。

### 更新说明

- 恢复为交接包行为：纯文本渲染、1200 字截断，不再做 Markdown 转换。

## 1.7.8

### 安装失败修复

- 修复部分设备全新安装报 `-124`：`resources.arsc` 必须未压缩存储并 4 字节对齐。
- 打包脚本改为强制 STORED，`check-apk.py` 增加对应断言。

### LSPosed 作用域

- 新增 `scope.list`（`io.github.mangi.eta`）：LSPosed 显示为推荐作用域，不锁定。
- 补全 `module.prop` 的 `name`/`description`/`author`/`version`/`versionCode`。

### 更新页

- 显示当前已安装版本的更新内容，不必等有新版本。
- 本版与新版说明分开缓存，互不覆盖。

### 其他

- 状态页版本号改为实测读取，不再显示上一版本残留值。
- 状态文件写入失败不再静默，失败原因可见。
- 1.7.7 Release 保留，不做改动。

## 1.7.7

- 修复状态页版本号显示为旧版本（例如已装 1.7.6 却显示 1.4.0）的问题：
  `hook-status.json` 的 `moduleVersionName` / `moduleVersionCode` 现在优先从
  `PackageManager` 实测读取，读不到才回退编译期常量。
- 新增 `moduleVersionSource` 字段（`verified` / `fallback`），状态页会标出
  “版本号来自编译期常量，非实测”，避免把版本号误当成真实运行版本。
- 修复状态文件写入失败被静默吞掉的问题：`writeStatusFile()` 不再
  `catch (Throwable ignored)`，失败原因写入 `statusWriteError` 字段与 `hook.log`，
  状态页直接可见。
- 状态文件改为“先写 `.tmp` 再 rename”，进程被杀不会留下半个 JSON。
- 新增启动后延迟落盘兜底（`scheduleStatusWrite`）：`adoptContext` 早期写失败时，
  1.5 秒后自动重试一次，不再出现整轮运行都没有状态文件的情况。
- 修复 `:voice` / `:recognition` 等辅助进程抢先写状态文件的问题：状态与日志
  现在只由目标主进程写入，避免辅助进程用空 `targets` 覆盖主进程的权威状态。
- 修复状态文件落盘目录：注入进程运行在 Eta 的 uid 下，受 Android scoped storage
  限制无法写入 `io.github.etapurge` 的外部目录；候选目录改为优先使用目标应用
  自己的 `getExternalFilesDir()`，模块 UI 侧按同一路径读取。
- `Bridge.statusFiles()` 同步补上目标应用外部目录候选，状态页能读到最新状态。
- 修复 `scripts/check-apk.py` 对无静态作用域版本的误报：不再要求
  `META-INF/xposed/scope.list`，改为断言 `staticScope=false` 且 `scope.list`
  不得存在。
- 修复 `tools/reanchor.py` 的默认输出路径，改为
  `/sdcard/Android/data/io.github.etapurge/files/targets.json`。
- 1.7.6 Release 保留，不做改动。

## 1.7.6

- 本机备份加入当前规则快照、规则哈希和基线信息。
- 回滚时同时恢复配置和规则，规则写入共享配置文件后由 Eta 进程重新加载。
- 新增“自动备份当前规则”，默认开启，按规则哈希去重。
- 检查更新并安装前自动备份当前规则。
- 自动备份与手动备份统一使用“备份 年-月-日 时:分”名称。
- 备份列表在“回滚”旁新增“删除”，只删除本地备份文件。
- 修复 WebView 未处理确认弹窗导致删除按钮无效果的问题。
- 1.7.5 Release 保留，不做改动。
