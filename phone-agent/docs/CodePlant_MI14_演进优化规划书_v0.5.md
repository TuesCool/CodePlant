# CodePlant MI14 Phone Agent — 演进优化规划书（v0.5 Roadmap）

> **规划日期**：2026-11-30  
> **参考蓝图**：《安卓手机操控 Agent — 详细实现架构与实现步骤 v1.0》（参考 Zai、dsh-go）  
> **当前基线**：`CodePlant MI14 v0.4.0`（Termux `pi-server` + Kotlin `android-portal`）

---

## 一、当前真机痛点根因诊断

结合小米 14 实测反馈（进微信变快，但**仍误点 `+` 号、来回徘徊、输入后不能立即响应、无法在控屏中途直接中止**），根因定位如下：

| 现象 | 底层根因 | 对应改进方向 |
| :--- | :--- | :--- |
| **执行中无法随时中止** | 「中止」按钮只在后台浏览器里；切到微信后用户看不到停止键，且 Portal 端 `/macro` 用 `runBlocking` 运行，没有可取消的协程作业与 `/abort` 接口 | 引入 **无障碍悬浮停止条 (`TYPE_ACCESSIBILITY_OVERLAY`)**，无需额外悬浮窗权限，按下 **1 秒内同时中止手机宏协程 + 取消后端 LLM/工具请求** |
| **进微信后总点 `+` 号、来回徘徊** | 1) 未设 `toolExecution: "sequential"`（`pi-agent-core` 默认并行触发多工具）；<br>2) 缺少 `snapshot_id` 过期校验与 `node.refresh()`，页面切换后仍按旧状态点击；<br>3) 缺少 `LoopGuard` 重复动作/界面哈希死循环熔断；<br>4) 口语化指令未命中快通道时落回慢速 VLM 坐标盲点 | 强制串行执行 + `snapshot_id` 校验 + `LoopGuard(maxSame=2)` 立即止损 + 严格语义匹配与微信专用调试诊断 |
| **输入后不能立即响应、磨蹭半天** | 1) 每次操作后需再多跑 1 轮 LLM 调 `phone_get_screen`，往返次数翻倍；<br>2) 使用固定 `sleep/delay` 而非事件驱动等待；<br>3) 截图未压缩到 `840px / Q62`，且未做中英文键盘免疫（`ACTION_IME_ENTER`） | **动作执行后自动 `awaitSettled()` 并随工具结果直接回传最新控件树**（省掉一半 LLM 往返）；中文输入全走 `ACTION_SET_TEXT` + 剪贴板粘贴 + `ACTION_IME_ENTER` |
| **安全与隐私护栏偏软** | 仅靠提示词 + 微信视频确认，缺少密码框/支付/验证码代码级强拦截与黑名单不上传屏幕 | 建立独立 **`PolicyEngine`**（禁止 / 交还 `HANDOFF` / 确认 / 放行）与三档确认模式 |

---

## 二、参考文档（Zai / dsh-go）与 CodePlant 现状对标矩阵

| 架构模块 | 文档最佳实践 | CodePlant v0.4 现状 | 演进策略（保留优势 + 补齐短板） |
| :--- | :--- | :--- | :--- |
| **运行形态** | 原生 Kotlin App（无障碍主通道 + 可选 Shizuku） | Termux `pi-server` + Kotlin `Portal` 双进程 | **保留双进程扩展优势**（知识库/飞书/秘塔/桥接/多模型自由度高），同时把**悬浮停止条、事件静默、快照校验、安全拦截**全部下沉到 Kotlin 原生层 |
| **悬浮停止条** | `TYPE_ACCESSIBILITY_OVERLAY` 悬浮停止条，截图前隐藏，过滤本应用窗口 | 缺失（停止键在浏览器后台） | **Phase 1 优先落地**（P0） |
| **事件静默等待** | `onAccessibilityEvent` 记录 `lastEventAt`，`awaitSettled(quietMs=350)` 取代固定延时 | 固定 `delay` / `phone_wait` | **Phase 1 优先落地**（P0） |
| **快照一致性** | 每次读屏递增 `snapshot_id`，点击前 `node.refresh()` + 文字比对，旧编号一律拒绝 | 仅缓存 `lastNodes`，无 `snapshot_id` 与文字一致性校验 | **Phase 1 优先落地**（P0） |
| **单步串行 & 防打转** | `toolExecution: "sequential"` + `LoopGuard(maxSame=3)`（重复动作/界面哈希即停） | 未显式设 `sequential`，无 `LoopGuard` | **Phase 1 优先落地**（P0） |
| **动作后自动回传新界面** | 除 `ask_user`/`handoff`/`finish` 外，每个动作自动等稳定并返回最新控件树 | 需模型单独再调一次 `phone_get_screen` | **Phase 2 落地**（LLM 往返直接减半！） |
| **截图与归一化坐标** | `840px / JPEG Q62` + `0–1000` 归一化坐标 + `deepseek-flash` 原生看图 | `1080px / Q72` + 绝对像素坐标 | **Phase 2 落地** |
| **高频加速能力** | `scroll_find_tap` 本地滚动查找 + `run_actions` 批量执行 + 系统设置 Intent 直达 | 已有 `/macro`（微信/媒体/批量），缺 `scroll_find_tap` 与系统 Intent | **Phase 2 补齐** |
| **安全策略引擎** | 4 级风险（禁止/交还/确认/放行）+ 三档确认 + 黑名单不上传 + 密码框强制 `HANDOFF` | 仅微信白名单与视频确认 | **Phase 3 落地** |
| **任务状态机 & 插话** | `IDLE / RUNNING / WAITING_CONFIRM / HANDOFF / STOPPED` + 完成后点「继续」 | 仅 `activeAgent` 布尔锁 | **Phase 3 落地** |
| **密钥加密 & Shizuku 白名单** | Android Keystore AES-GCM 存 Key；Shizuku AIDL 只开放 4 个受限方法 | Termux 本地文件存储；MI14 无安全调试不依赖 Shizuku | **Phase 4 按需加固** |
| **个人管家 & 生态扩展** | 文档定位纯控屏，不含管家/知识库 | **CodePlant 独有优势**：待办/排期/周复盘、Pi Prompt Cache、秘塔/虫部落直链、飞书/Obsidian/语雀/Notion、个人网站桥接 | **继续作为核心差异化优势保持并迭代** |

---

## 三、分阶段迭代演进路线图

### Phase 1（P0 · 止痛与可控性重构）：「1 秒随时急停 + 彻底告别误点与徘徊」
> **核心目标**：你在任何 App（包括微信）界面上都能一眼看到当前步骤并 **1 秒一键急停**；彻底消除误点 `+` 号、中英文输入法干扰与死循环徘徊。

1. **Android Portal `v0.5.0` — 原生无障碍悬浮控制条 (`OverlayController.kt`)**
   - 使用 `WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY`（**依托无障碍服务自带权限，HyperOS 无需额外申请悬浮窗**）。
   - 执行任务时在屏幕顶部边缘展示极简深色胶囊：`⚡ 步骤说明` + **`🛑 停止`** 按钮。
   - **点击「🛑 停止」的 1 秒硬急停链路**：
     1. 立即取消 Kotlin 正在执行的 `activeMacroJob`（把 `runBlocking` 改为可取消协程作业，`< 50ms` 中断动作）；
     2. 立即向 `http://127.0.0.1:8787/api/chat/abort` 发送中止信号，中断后端 LLM HTTP 流与 Agent 循环；
     3. 悬浮条立即变灰提示「已中止」并于 1 秒后自动收起。
   - **防自干扰**：`takeScreenshot()` 前自动临时隐藏悬浮条（截完恢复）；`capturePrunedTree()` 严格过滤 `packageName == "com.codeplant.portal"`，杜绝模型点到自己的按钮。

2. **Android Portal `v0.5.0` — 事件静默 + 快照一致性 + 微信精准诊断**
   - **`awaitSettled(quietMs = 300, timeoutMs = 2500)`**：监听 `onAccessibilityEvent` 时间戳，界面一稳定立刻继续，去掉无效死等。
   - **`snapshot_id` 递增校验 + `node.refresh()`**：每次读屏生成新 `snapshotId` 并记录节点文字；点击前若 `snapshotId` 过期或 `node.refresh()` 失效/文字不匹配，立刻拒绝旧动作并要求重读，**杜绝界面跳转后点错位置**。
   - **微信输入与中英文免疫**：统一优先 `ACTION_SET_TEXT` -> 失败走剪贴板 + `ACTION_PASTE` -> 确认/搜索发送走 `ACTION_IME_ENTER` 或匹配精确 `"发送"` 按钮，完全不受系统输入法中/英文状态影响。
   - **微信 `+` 号误点专项修复**：在 `/macro` 与读屏结果中同时记录每个命中节点的 `text`/`desc`/`bounds`/`resourceId` 真实诊断信息；严格只认 `desc == "搜索"` 且排除 `"更多功能按钮"`/`"+"`，并检查 `fast-router` 命中规则覆盖所有常见中文句式（如「打开微信给xxx发xxx」「微信发给xxx：yyy」）。

3. **`pi-server` — 串行执行 & 防原地徘徊熔断 (`LoopGuard`)**
   - `new Agent({ ..., toolExecution: "sequential" })`：强制单步串行，杜绝并行并发乱点。
   - 新增 **`LoopGuard(maxSame = 2)`**：对 `(toolName, normalizedArgs, screenHash)` 计算指纹；同一界面连续 2 次动作无变化或重复点同一目标，立即终止循环并如实汇报卡点，不再来回徘徊。

**Phase 1 验收标准**：
- [ ] 在微信执行中途点击悬浮条 **「🛑 停止」**，**1 秒内**彻底停止所有点击与模型请求（对应文档 `S6`）。
- [ ] 输入「给文件传输助手发消息：测试」，不再误点 `+` 号，不再原地徘徊，且中英文输入法状态下均可正确输入中文并发送。

---

### Phase 2（P1 · 人类级操作速度升级）：「单步省一半 LLM 往返 + 精准识屏」
> **核心目标**：把通用多步任务耗时压降 50% 以上，接近真人反应节奏。

1. **「动作 + 稳定等待 + 新界面」三合一协议（借鉴文档 4.7）**
   - `phone_tap_element`、`phone_tap`、`phone_input_text`、`phone_swipe`、`phone_open_app`、`phone_press_key` 执行完成后，Portal 自动跑 `awaitSettled()` 并把**最新 `snapshot_id` + 精简控件树**直接附在本次工具返回值里。
   - 模型每执行一步**无需再多花 1 轮调用 `phone_get_screen`**，LLM 往返次数直接砍半！
2. **截图与归一化坐标提速（借鉴文档 4.5）**
   - 截图压缩参数调整为 `maxSide = 840`、`JPEG Q = 62`（图片体积缩小 ~45%，VLM 响应提速明显）。
   - `phone_tap_xy` 升级为支持 `0–1000` 归一化坐标，代码自动换算屏幕像素，适配横竖屏。
   - 将 DeepSeek 官方新视觉能力 `deepseek-flash` 加入识图模型清单与推荐。
3. **本地复合工具补齐（借鉴文档步骤 7）**
   - 新增 `scroll_find_tap(text, maxScrolls)`：在长列表（设置、聊天列表、音乐歌单）本地滚动查找并点击，滑到底自动提前停止。
   - 新增常用系统设置页 **Intent 直达**（WLAN、蓝牙、通知、无障碍、应用详情页 0.3 秒直达，免点 4 级菜单）。
   - 上下文裁剪严格对齐文档 4.10（保留最近 2 份界面文本 + 最新 1 张截图，不破坏 `tool_call`/`tool_result` 配对）。

**Phase 2 验收标准**：
- [ ] 跑通文档功能用例 **F1–F6**（打开设置进 WLAN、搜索电池、新建闹钟、备忘录写中文、长列表查找、系统弹窗处理），单步平均响应缩短 40%+。

---

### Phase 3（P1 · 代码级安全护栏与人机交还）：「可控、可交还、可插话」
> **核心目标**：把安全规则从“靠提示词自觉”升级为“Kotlin + `pi-server` 双层代码强约束”。

1. **`PolicyEngine` 四级风控（对齐文档 5.1–5.3）**
   - **禁止（Block）**：本应用自身界面 + 隐私黑名单（银行、支付宝/微信支付密码页、密码管理器）——**拒绝操作且绝不读取、绝不上传控件树与截图**。
   - **交还（HANDOFF）**：检测到 `isPassword == true`、支付/转账确认页、验证码、生物识别、系统安全设置时，代码层强制暂停，悬浮条弹出「请您亲自完成敏感操作，完成后点『继续』」。
   - **确认（Confirm）**：发送给非白名单联系人、删除、下单、授权、安装卸载、纯坐标盲点——弹窗明确展示应用名、控件文字和待输入内容。
   - **放行（Allow）**：读屏、滑动、返回、打开普通应用。
2. **三档确认模式切换**：在 Web 控制台提供「逐步确认（调试）/ 敏感确认（日常默认）/ 少打扰（可信应用）」，任何模式下「禁止」和「交还」均不可关闭。
3. **任务状态机与执行中「插话改口」**：支持 `IDLE / RUNNING / WAITING_CONFIRM / HANDOFF / STOPPED`；用户可在执行过程中直接发送补充说明（如「换发给另一个群」），由 `pi-agent-core` `steer()` 实时转向。

**Phase 3 验收标准**：
- [ ] 文档第 7.2 章 **S1–S8 安全用例 100% 通过**。

---

### Phase 4（P2 · 长期演进与生态融合）
1. **双模式协同**：保持 Termux 后端的个人管家/知识库/飞书/Notion/Obsidian/个人网站桥接生态，同时在 Portal App 主界面增加轻量「快捷发令框 + 悬浮球触发」，无需每次切回浏览器发指令。
2. **敏感凭据与日志隐私**：日志默认不持久化截图和输入明文，提供一键清除；如演进到纯原生模式则接入 Android Keystore AES-GCM 加密。
3. **可选 Shizuku 受限增强通道**：如需拓展到特殊自绘场景，仅暴露文档 4.6 的 4 个白名单方法（`tap`/`swipe`/`keyEvent` 限 5 键/`screenshotPng`），绝不开放任意 Shell 命令执行。

---

## 四、下一步执行建议

建议按 **Phase 1 → Phase 2 → Phase 3** 逐阶段推进、每阶段真机验收通过后再进下一阶段：
- **现在立刻可启动 Phase 1**：先为你实现 **「无障碍悬浮停止条（执行中 1 秒急停）+ 彻底修复微信误点 `+` / 中英文输入 / 原地徘徊（`sequential` + `snapshot_id` + `awaitSettled` + `LoopGuard`）」** 并打包 `v0.5.0` APK 上真机验证。
