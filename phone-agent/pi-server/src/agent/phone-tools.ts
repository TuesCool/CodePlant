import type { AgentTool } from "@earendil-works/pi-agent-core";
import { Type } from "@sinclair/typebox";
import { fetchChongbuluoBackground } from "../butler/chongbuluo-fetcher.ts";
import type { ButlerStore } from "../butler/butler-store.ts";
import type { ModelManager } from "../config/model-discovery.ts";
import type { ConnectorHub } from "../integrations/connectors.ts";
import type { MetasoClient, MetasoScope } from "../integrations/metaso-client.ts";
import type { KbStore } from "../knowledge/kb-store.ts";
import type { PortalClient } from "./portal-client.ts";
import type { SafetyGuard } from "./safety-guard.ts";
import { analyzeScreenshotWithVisionModel } from "./vision-grounder.ts";

export interface ToolDeps {
  portal: PortalClient;
  safety: SafetyGuard;
  butler: ButlerStore;
  kb: KbStore;
  metaso: MetasoClient;
  connectors?: ConnectorHub;
  modelManager?: ModelManager;
  chongbuluoDir: string;
  onStepLog?: (label: string) => void;
}

const COMMON_CN_APPS_HINT = [
  "常见中文应用包名参考（若 Portal 尚未升级到 v0.2 支持 /apps，可直接传 packageName）：",
  "- 微信: com.tencent.mm",
  "- QQ: com.tencent.mobileqq",
  "- 网易云音乐: com.netease.cloudmusic",
  "- QQ音乐: com.tencent.qqmusic",
  "- 汽水音乐: com.luna.music",
  "- 酷狗音乐: com.kugou.android",
  "- 哔哩哔哩: tv.danmaku.bili",
  "- 抖音: com.ss.android.ugc.aweme",
  "- 小红书: com.xingin.xhs",
  "- 飞书: com.ss.android.lark",
  "- 语雀: com.yuque.mobile.android.app",
  "- Obsidian: md.obsidian",
  "- 小米笔记: com.miui.notes",
].join("\n");

function formatPortalError(action: string, err: any): string {
  const msg = err?.message ?? String(err);
  if (/404/.test(msg) && action.includes("apps")) {
    return `Portal 返回 404（当前手机安装的可能是旧版 v0.1 APK，尚未包含 /apps 接口；请安装最新 v0.2 app-debug.apk）。\n${COMMON_CN_APPS_HINT}`;
  }
  if (/ECONNREFUSED|fetch failed|Timeout/i.test(msg)) {
    return `无法连接到手机 Portal 服务 (${msg})。请打开手机上的「CodePlant Portal」App 启动服务，并确认已开启「无障碍服务」与「后台弹出界面」。`;
  }
  return `${action} 失败: ${msg}`;
}

export function createAllAgentTools(deps: ToolDeps): AgentTool<any>[] {
  const log = (s: string) => deps.onStepLog?.(s);

  return [
    {
      name: "phone_wechat_send",
      label: "极速原生发微信消息（推荐，1.5~3秒直达）",
      description:
        "发微信消息时绝对优先调用此工具！在手机 Android Portal 本地以人类速度自动完成：打开微信 -> 识别当前页/直点或搜索联系人 -> 切键盘填中文 -> 点发送（全程约 2 秒，严禁再一步步截屏盲点坐标）。",
      parameters: Type.Object({
        contact: Type.String({ description: "联系人或群名，例如 文件传输助手" }),
        message: Type.String({ description: "要发送的完整消息内容" }),
        autoSend: Type.Optional(Type.Boolean({ description: "是否自动点击发送，默认 true" })),
      }),
      execute: async (_id, args: { contact: string; message: string; autoSend?: boolean }) => {
        log(`极速原生宏：向微信「${args.contact}」发送消息...`);
        try {
          const res = await deps.portal.runMacro({
            type: "wechat_send",
            contact: args.contact,
            message: args.message,
            autoSend: args.autoSend !== false,
          });
          return {
            content: [{ type: "text", text: JSON.stringify(res, null, 2) }],
            details: {},
            isError: !res.ok,
          };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("微信极速宏 /macro", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_find_and_tap",
      label: "按文字/描述精准查找并点击（毫秒级原生定位）",
      description:
        "在当前屏幕上用 Android 原生无障碍精准查找包含指定 text 或 contentDescription 的控件并直接点击（支持 excludeText 排除干扰如排除「更多」以免误点微信+号），比读屏再盲点坐标快 10 倍且更准。",
      parameters: Type.Object({
        text: Type.String({ description: "目标按钮或条目的文字或描述，如 搜索 / 发送 / 播放" }),
        excludeText: Type.Optional(Type.String({ description: "可选：排除包含此关键词的干扰按钮，如 更多" })),
        timeoutMs: Type.Optional(Type.Number({ description: "轮询等待出现的最大毫秒数，默认 2500" })),
      }),
      execute: async (_id, args: { text: string; excludeText?: string; timeoutMs?: number }) => {
        log(`原生精准查找并点击「${args.text}」...`);
        try {
          const res = await deps.portal.runMacro({
            type: "find_and_tap",
            text: args.text,
            excludeText: args.excludeText || "",
            timeoutMs: args.timeoutMs ?? 2500,
          });
          return {
            content: [{ type: "text", text: res.message }],
            details: {},
            isError: !res.ok,
          };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError(`按文字点击「${args.text}」`, err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_media_control",
      label: "极速音乐/媒体播放控制",
      description: "控制手机音乐播放（play / pause / next / prev），可选同时拉起指定音乐 App（如网易云音乐、QQ音乐），1 秒完成无需视觉模型。",
      parameters: Type.Object({
        action: Type.Unsafe<"play" | "pause" | "next" | "prev" | "toggle">({
          type: "string",
          enum: ["play", "pause", "next", "prev", "toggle"],
          description: "媒体控制动作",
        }),
        appName: Type.Optional(Type.String({ description: "可选音乐应用名，如 网易云音乐 / QQ音乐" })),
      }),
      execute: async (_id, args: { action: string; appName?: string }) => {
        log(`极速媒体控制 (${args.action} ${args.appName || ""})`);
        try {
          const res = await deps.portal.runMacro({
            type: "media_control",
            action: args.action,
            appName: args.appName || "",
          });
          return { content: [{ type: "text", text: res.message }], details: {}, isError: !res.ok };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("媒体控制 /macro", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_run_macro",
      label: "一次性本地批量控屏宏（省去多轮 LLM 等待）",
      description:
        "把打开 App + 多次点击文字/输入文本/按键打包成一次本地极速宏，在手机本地毫秒级连续执行，避免每点一步都等待云端大模型。",
      parameters: Type.Object({
        appName: Type.Optional(Type.String({ description: "可选：先拉起的应用中文名" })),
        packageName: Type.Optional(Type.String({ description: "可选：先拉起的精确包名" })),
        steps: Type.Array(
          Type.Object({
            op: Type.Unsafe<"tap_text" | "input" | "tap" | "key" | "sleep">({
              type: "string",
              enum: ["tap_text", "input", "tap", "key", "sleep"],
            }),
            text: Type.Optional(Type.String()),
            exclude: Type.Optional(Type.String()),
            x: Type.Optional(Type.Number()),
            y: Type.Optional(Type.Number()),
            key: Type.Optional(Type.String()),
            ms: Type.Optional(Type.Number()),
            optional: Type.Optional(Type.Boolean()),
          }),
        ),
      }),
      execute: async (_id, args: any) => {
        log(`执行本地批量控屏宏 (${args.steps?.length ?? 0} 步)...`);
        try {
          const res = await deps.portal.runMacro({ type: "batch", ...args });
          return {
            content: [{ type: "text", text: JSON.stringify(res, null, 2) }],
            details: {},
            isError: !res.ok,
          };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("批量宏 /macro", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_list_apps",
      label: "查询已安装应用与包名",
      description:
        "列出手机上可启动的应用名称和包名（支持关键词过滤，如 音乐/网易云/QQ音乐/微信/备忘录）。打开陌生 App 前先调用它获取准确包名！",
      parameters: Type.Object({
        keyword: Type.Optional(Type.String({ description: "按应用名或包名模糊过滤" })),
      }),
      execute: async (_id, args: { keyword?: string }) => {
        log(`查询手机应用列表 (${args.keyword || "全部"})`);
        try {
          const apps = await deps.portal.listApps();
          const kw = (args.keyword || "").trim().toLowerCase();
          const filtered = kw
            ? apps.filter(
                (a) => a.label.toLowerCase().includes(kw) || a.packageName.toLowerCase().includes(kw),
              )
            : apps.slice(0, 60);
          return {
            content: [
              {
                type: "text",
                text:
                  filtered.length > 0
                    ? filtered.map((a) => `- ${a.label} => ${a.packageName}`).join("\n")
                    : `未找到包含 "${args.keyword}" 的应用（共扫描到 ${apps.length} 个应用）。\n${COMMON_CN_APPS_HINT}`,
              },
            ],
            details: {},
          };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("查询应用列表 /apps", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_get_screen",
      label: "读取屏幕感知（控件树 + 自动视觉识屏）",
      description:
        "获取当前小米手机屏幕的编号控件树。当控件树稀疏/为空（如微信自绘页）或指定 includeImage=true 时，自动截屏并由多模态视觉辅助模型识别当前页面状态和像素坐标 (x,y)，无需询问用户停在哪个页面。",
      parameters: Type.Object({
        includeImage: Type.Optional(Type.Boolean({ description: "是否强制附带截屏视觉分析（默认 false，空树自动触发）" })),
        focusHint: Type.Optional(Type.String({ description: "可选：需要视觉定位的目标，如 文件传输助手 / 搜索图标 / 发送按钮" })),
      }),
      execute: async (_id, args: { includeImage?: boolean; focusHint?: string }) => {
        log("读取当前屏幕控件树...");
        try {
          let screen = await deps.portal.getScreen(Boolean(args.includeImage), true);
          const sparseTree = !screen.elements || screen.elements.length < 5;

          // Layer-2 auto-escalation: if tree is empty/sparse (e.g. WeChat canvas), fetch annotated screenshot automatically!
          if (sparseTree && !screen.imageBase64) {
            log("无障碍控件树稀疏，自动触发零 Shizuku 截屏 + 坐标网格...");
            screen = await deps.portal.getScreen(true, true);
          }

          let textOutput = `前台应用: ${screen.foregroundPackage || "未知"} (${screen.width}x${screen.height})\n控件数: ${screen.elements?.length ?? 0}\n\nScreen now:\n${screen.formattedTree}`;
          const content: any[] = [];

          if (screen.imageBase64) {
            let primarySupportsImages = false;
            try {
              primarySupportsImages = Boolean(deps.modelManager?.resolveModel("primary").input.includes("image"));
            } catch {
              primarySupportsImages = false;
            }

            if (primarySupportsImages) {
              content.push({ type: "text", text: textOutput });
              content.push({
                type: "image",
                data: screen.imageBase64,
                mimeType: screen.imageMimeType || "image/jpeg",
              });
              return { content, details: {} };
            }

            // Primary model is text-only (e.g. DeepSeek): automatically invoke Vision Grounding Sidecar!
            const visionModel = deps.modelManager ? await deps.modelManager.resolveVisionModel() : null;
            if (visionModel && deps.modelManager) {
              log(`主模型为纯文本，已自动调用视觉辅助模型 (${visionModel.id}) 识屏定位...`);
              const visionReport = await analyzeScreenshotWithVisionModel(
                deps.modelManager.models,
                visionModel,
                screen,
                args.focusHint || "",
              );
              textOutput += `\n\n## 👁️ 视觉识屏定位结果 (${visionModel.provider}/${visionModel.id})\n${visionReport}`;
            } else {
              textOutput +=
                "\n\n[视觉辅助未就绪] 已成功截获手机屏幕，但当前主模型不支持看图且未配置视觉辅助模型。请在「04 配置」启用免费视觉模型（如智谱 glm-4.6v-flash 或魔搭 Qwen2.5-VL）即可让 DeepSeek 自动看懂微信等自绘页面并精准点击。";
            }
          }

          content.push({ type: "text", text: textOutput });
          return { content, details: {} };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("读取屏幕控件树", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_tap_element",
      label: "按控件编号点击",
      description:
        "优先使用！直接点击 phone_get_screen 返回的 [index] 编号控件，比盲猜坐标更稳定。涉及微信拨打视频会经 SafetyGuard 确认。",
      parameters: Type.Object({
        index: Type.Number({ description: "控件树里的中括号编号，例如 [12] 传 12" }),
        purpose: Type.Optional(Type.String({ description: "本次点击意图描述" })),
      }),
      execute: async (_id, args: { index: number; purpose?: string }) => {
        const purpose = args.purpose ?? "";
        if (/视频通话|打视频|video\s*call/i.test(purpose)) {
          const allowed = await deps.safety.requestConfirmation(
            "wechat_video_call",
            "确认发起微信视频通话？",
            `Agent 请求点击节点 [${args.index}] 发起视频 (${purpose})`,
          );
          if (!allowed) {
            return {
              content: [{ type: "text", text: "用户已拒绝或超时未确认发起视频通话，操作已中止。" }],
              details: {},
              isError: true,
            };
          }
        }
        log(`点击控件 [${args.index}] ${purpose}`);
        try {
          const res = await deps.portal.performAction({ type: "tap_element", index: args.index });
          return { content: [{ type: "text", text: res.message }], details: {}, isError: !res.ok };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError(`点击控件 [${args.index}]`, err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_tap",
      label: "点击屏幕坐标",
      description: "通过无障碍手势点击屏幕绝对像素坐标 (x, y)。若已有编号建议优先用 phone_tap_element。",
      parameters: Type.Object({
        x: Type.Number(),
        y: Type.Number(),
        purpose: Type.Optional(Type.String({ description: "本次点击意图描述，用于安全审计" })),
      }),
      execute: async (_id, args: { x: number; y: number; purpose?: string }) => {
        const purpose = args.purpose ?? "";
        if (/视频通话|打视频|video\s*call/i.test(purpose)) {
          const allowed = await deps.safety.requestConfirmation(
            "wechat_video_call",
            "确认发起微信视频通话？",
            `Agent 请求点击发起视频 (${purpose})，坐标 (${args.x}, ${args.y})`,
          );
          if (!allowed) {
            return {
              content: [{ type: "text", text: "用户已拒绝或超时未确认发起视频通话，操作已中止。" }],
              details: {},
              isError: true,
            };
          }
        }
        log(`点击坐标 (${args.x}, ${args.y}) ${purpose}`);
        try {
          const res = await deps.portal.performAction({ type: "tap", x: args.x, y: args.y });
          return { content: [{ type: "text", text: res.message }], details: {}, isError: !res.ok };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError(`点击坐标 (${args.x},${args.y})`, err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_swipe",
      label: "滑动屏幕",
      description: "在手机屏幕上执行滑动（用于翻页、滚动列表）。",
      parameters: Type.Object({
        x1: Type.Number(),
        y1: Type.Number(),
        x2: Type.Number(),
        y2: Type.Number(),
        durationMs: Type.Optional(Type.Number()),
      }),
      execute: async (_id, args: { x1: number; y1: number; x2: number; y2: number; durationMs?: number }) => {
        log(`滑动 (${args.x1},${args.y1}) -> (${args.x2},${args.y2})`);
        try {
          const res = await deps.portal.performAction({
            type: "swipe",
            x: args.x1,
            y: args.y1,
            x2: args.x2,
            y2: args.y2,
            durationMs: args.durationMs ?? 320,
          });
          return { content: [{ type: "text", text: res.message }], details: {}, isError: !res.ok };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("滑动屏幕", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_input_text",
      label: "定位并输入文本（支持中文）",
      description:
        "向输入框写入中文或英文。强烈建议传入控件树的 index（或 x, y 坐标），无障碍会先点击聚焦该输入框再写入并自动剪贴板粘贴兜底。",
      parameters: Type.Object({
        text: Type.String(),
        index: Type.Optional(Type.Number({ description: "目标输入框在控件树中的编号" })),
        x: Type.Optional(Type.Number({ description: "可选：输入框中心点 X 坐标" })),
        y: Type.Optional(Type.Number({ description: "可选：输入框中心点 Y 坐标" })),
      }),
      execute: async (_id, args: { text: string; index?: number; x?: number; y?: number }) => {
        log(`输入文本 (${args.text.slice(0, 20)})`);
        try {
          const res = await deps.portal.performAction({
            type: "input",
            text: args.text,
            index: args.index,
            x: args.x,
            y: args.y,
          });
          return { content: [{ type: "text", text: res.message }], details: {}, isError: !res.ok };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("输入文本", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_wait",
      label: "等待界面加载",
      description: "在打开应用、切换页面或点击发送后短暂等待（300~5000ms），再读取屏幕。",
      parameters: Type.Object({
        ms: Type.Optional(Type.Number({ description: "等待毫秒数，默认 1000" })),
      }),
      execute: async (_id, args: { ms?: number }) => {
        const ms = Math.max(300, Math.min(5000, Number(args.ms ?? 1000)));
        await new Promise((r) => setTimeout(r, ms));
        return { content: [{ type: "text", text: `已等待 ${ms}ms` }], details: {} };
      },
    },
    {
      name: "phone_press_key",
      label: "系统按键",
      description: "触发系统全局按键：back / home / recents / notifications。",
      parameters: Type.Object({
        key: Type.Unsafe<"back" | "home" | "recents" | "notifications">({
          type: "string",
          enum: ["back", "home", "recents", "notifications"],
          description: "按键名: back / home / recents / notifications",
        }),
      }),
      execute: async (_id, args: { key: string }) => {
        log(`按键 ${args.key}`);
        try {
          const res = await deps.portal.performAction({ type: "key", key: args.key });
          return { content: [{ type: "text", text: res.message }], details: {}, isError: !res.ok };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError(`按键 ${args.key}`, err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_open_app",
      label: "打开手机应用",
      description: "按应用名（如 微信、网易云音乐、QQ音乐）或包名（com.tencent.mm）打开手机应用。",
      parameters: Type.Object({
        appName: Type.Optional(Type.String({ description: "应用中文名或英文名，如 微信 / 网易云音乐" })),
        packageName: Type.Optional(Type.String({ description: "精确包名，如 com.tencent.mm" })),
      }),
      execute: async (_id, args: { appName?: string; packageName?: string }) => {
        const label = args.appName || args.packageName || "";
        log(`打开应用 ${label}`);
        try {
          const res = await deps.portal.performAction({
            type: "open_app",
            appName: args.appName,
            packageName: args.packageName,
          });
          return { content: [{ type: "text", text: res.message }], details: {}, isError: !res.ok };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError(`打开应用 ${label}`, err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "phone_get_notifications",
      label: "读取近期通知栏",
      description: "读取 Android 通知监听缓存的近期通知（例如微信未读消息）。",
      parameters: Type.Object({
        packageName: Type.Optional(Type.String({ description: "过滤包名，例如 com.tencent.mm" })),
      }),
      execute: async (_id, args: { packageName?: string }) => {
        try {
          const list = await deps.portal.getNotifications(args.packageName ?? "");
          return {
            content: [{ type: "text", text: JSON.stringify(list, null, 2) }],
            details: {},
          };
        } catch (err: any) {
          return {
            content: [{ type: "text", text: formatPortalError("读取通知栏", err) }],
            details: {},
            isError: true,
          };
        }
      },
    },
    {
      name: "chongbuluo_search_background",
      label: "虫部落优先后台抓取",
      description:
        "优先在 Termux 后台直接抓取虫部落检索与相关信息并保存为 Markdown。仅当返回 mode=needs_phone_control 时再切换手机控屏。",
      parameters: Type.Object({
        query: Type.String(),
      }),
      execute: async (_id, args: { query: string }) => {
        log(`后台抓取虫部落: ${args.query}`);
        const result = await fetchChongbuluoBackground(args.query, deps.chongbuluoDir);
        return {
          content: [{ type: "text", text: JSON.stringify(result, null, 2) }],
          details: {},
        };
      },
    },
    {
      name: "metaso_search_export",
      label: "秘塔 AI 检索并导出文件",
      description: "调用秘塔 AI 搜索并将 AI 综合摘要与原始来源整理为可下载的 Markdown/JSON 文件。",
      parameters: Type.Object({
        query: Type.String(),
        scope: Type.Optional(
          Type.Unsafe<MetasoScope>({
            type: "string",
            enum: ["webpage", "document", "scholar"],
            description: "检索范围: webpage / document / scholar",
          }),
        ),
      }),
      execute: async (_id, args: { query: string; scope?: MetasoScope }) => {
        log(`秘塔 AI 检索并导出: ${args.query}`);
        const res = await deps.metaso.searchAndExport(args.query, args.scope);
        return {
          content: [{ type: "text", text: JSON.stringify(res, null, 2) }],
          details: {},
          isError: !res.ok,
        };
      },
    },
    {
      name: "kb_search",
      label: "检索个人知识库",
      description: "检索本地个人 Markdown 知识库（含从 Obsidian/语雀/Notion 同步的笔记）。",
      parameters: Type.Object({
        query: Type.String(),
      }),
      execute: async (_id, args: { query: string }) => {
        log(`检索个人知识库: ${args.query}`);
        const hits = deps.kb.searchNotes(args.query, 6);
        return {
          content: [{ type: "text", text: JSON.stringify(hits, null, 2) }],
          details: {},
        };
      },
    },
    {
      name: "kb_save_note",
      label: "写入个人知识库",
      description: "将重要笔记、会议总结、秘塔检索摘要保存到本地个人知识库 Markdown 中。",
      parameters: Type.Object({
        title: Type.String(),
        content: Type.String(),
        tags: Type.Optional(Type.Array(Type.String())),
      }),
      execute: async (_id, args: { title: string; content: string; tags?: string[] }) => {
        log(`保存到个人知识库: ${args.title}`);
        const note = deps.kb.saveNote({
          title: args.title,
          content: args.content,
          tags: args.tags,
          source: "agent",
        });
        return {
          content: [{ type: "text", text: `已保存知识库笔记《${note.title}》(id: ${note.id})` }],
          details: {},
        };
      },
    },
    {
      name: "push_to_platform",
      label: "推送整理结果到飞书/Obsidian/知识库",
      description:
        "将虫部落检索链接、秘塔研究摘要或整理好的 Markdown 推送到飞书（支持可点击直达链接卡片）、Obsidian Vault 或个人知识库。",
      parameters: Type.Object({
        platform: Type.Unsafe<"feishu" | "obsidian" | "kb">({
          type: "string",
          enum: ["feishu", "obsidian", "kb"],
          description: "目标平台: feishu / obsidian / kb",
        }),
        title: Type.String(),
        markdown: Type.String(),
        links: Type.Optional(
          Type.Array(
            Type.Object({
              title: Type.String(),
              url: Type.String(),
              snippet: Type.Optional(Type.String()),
            }),
          ),
        ),
      }),
      execute: async (_id, args: any) => {
        if (!deps.connectors) {
          return { content: [{ type: "text", text: "连接器中心未初始化" }], details: {}, isError: true };
        }
        log(`推送《${args.title}》到 ${args.platform}...`);
        const res = await deps.connectors.pushContent(args.platform, args);
        return {
          content: [{ type: "text", text: res.message }],
          details: {},
          isError: !res.ok,
        };
      },
    },
    {
      name: "butler_add_todo",
      label: "添加个人待办",
      description: "根据用户对话需求创建结构化待办事项。",
      parameters: Type.Object({
        title: Type.String(),
        priority: Type.Optional(
          Type.Unsafe<"P0" | "P1" | "P2">({
            type: "string",
            enum: ["P0", "P1", "P2"],
            description: "优先级: P0 / P1 / P2",
          }),
        ),
        estMinutes: Type.Optional(Type.Number()),
        notes: Type.Optional(Type.String()),
      }),
      execute: async (_id, args: any) => {
        const todo = deps.butler.addTodo(args);
        return { content: [{ type: "text", text: `已创建待办: ${JSON.stringify(todo)}` }], details: {} };
      },
    },
    {
      name: "butler_generate_daily_plan",
      label: "生成今日计划并开启原生督促",
      description: "根据现有待办按优先级排定今天的时间块计划，到达时间点由手机原生通知督促。",
      parameters: Type.Object({
        startHour: Type.Optional(Type.Number({ description: "起始小时，默认 9" })),
      }),
      execute: async (_id, args: { startHour?: number }) => {
        const plan = deps.butler.generateDailyPlan(args.startHour ?? 9);
        await deps.portal
          .notify({
            id: `plan-${plan.date}`,
            title: "📅 今日行动计划已就绪",
            body: `共安排 ${plan.slots.length} 个任务块，将按时发出督促提醒。`,
            level: "reminder",
          })
          .catch(() => {});
        return { content: [{ type: "text", text: JSON.stringify(plan, null, 2) }], details: {} };
      },
    },
    {
      name: "butler_weekly_review",
      label: "生成每周复盘并迭代规则",
      description: "统计待办完成率与卡点生成周复盘报告，可选自动将优化建议回写 preferences.md。",
      parameters: Type.Object({
        applyOptimization: Type.Optional(Type.Boolean()),
      }),
      execute: async (_id, args: { applyOptimization?: boolean }) => {
        const rev = deps.butler.generateWeeklyReview(Boolean(args.applyOptimization));
        return { content: [{ type: "text", text: rev.markdownReport }], details: {} };
      },
    },
  ];
}
