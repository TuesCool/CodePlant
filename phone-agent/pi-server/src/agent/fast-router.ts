import type { ButlerStore } from "../butler/butler-store.ts";
import { fetchChongbuluoBackground } from "../butler/chongbuluo-fetcher.ts";
import type { ConnectorHub } from "../integrations/connectors.ts";
import type { PortalClient } from "./portal-client.ts";

export interface FastRouteDeps {
  portal: PortalClient;
  butler: ButlerStore;
  connectors: ConnectorHub;
  chongbuluoDir: string;
  onStep: (label: string) => void;
  onButlerUpdated: () => void;
}

export interface FastRouteResult {
  handled: true;
  intent: string;
  text: string;
  elapsedMs: number;
}

function parseWeChatSendCommand(input: string): { contact: string; message: string } | null {
  const s = input.trim();
  if (!/(微信|文件传输助手)/.test(s)) return null;
  if (/(视频|语音通话|打视频|打电话)/.test(s)) return null;

  // Pattern 1: "打开微信，给文件传输助手发送消息：你好" / "用微信给张三说我到了"
  const m1 = s.match(
    /(?:给|向|发给)\s*[「"']?([^「」"'\s，,。：:]{1,24}?)[」"']?\s*(?:发(?:送)?(?:一条)?(?:微信)?(?:消息)?|说)\s*[：:，,\s]*[「"']?(.+?)[」"']?$/,
  );
  if (m1?.[1] && m1?.[2]) {
    const contact = m1[1].replace(/(的微信|微信)$/, "").trim();
    const message = m1[2].trim();
    if (contact && message) return { contact, message };
  }

  // Pattern 2: "点开文件传输助手并输入发送：xxx"
  const m2 = s.match(
    /(?:点开|打开)\s*[「"']?([^「」"'\s，,。：:]{1,24}?)[」"']?\s*(?:并|然后)?(?:输入|发送|输入发送)\s*[：:，,\s]*(.+)$/,
  );
  if (m2?.[1] && m2?.[2]) {
    const contact = m2[1].trim();
    const message = m2[2].trim();
    if (contact && message) return { contact, message };
  }
  return null;
}

function parseMediaCommand(input: string): { action: "play" | "pause" | "next" | "prev"; appName?: string } | null {
  const s = input.trim();
  if (!/(播放|暂停|下一首|上一首|听歌|放首歌|放音乐|音乐)/.test(s)) return null;
  // Avoid hijacking complex multi-task prompts containing todo/wechat/search
  if (/(微信|待办|虫部落|秘塔|飞书|知识库)/.test(s)) return null;

  let action: "play" | "pause" | "next" | "prev" = "play";
  if (/暂停|停止播放/.test(s)) action = "pause";
  else if (/下一首|切歌/.test(s)) action = "next";
  else if (/上一首/.test(s)) action = "prev";

  let appName: string | undefined;
  const known = ["网易云音乐", "QQ音乐", "汽水音乐", "酷狗音乐", "酷我音乐", "小米音乐", "Apple Music", "Spotify"];
  for (const name of known) {
    if (s.toLowerCase().includes(name.toLowerCase())) {
      appName = name;
      break;
    }
  }
  if (!appName) {
    const m = s.match(/(?:打开|用)\s*([^\s，,。]{2,12}音乐)/);
    if (m?.[1]) appName = m[1];
  }
  return { action, appName };
}

function parseSimpleOpenApp(input: string): string | null {
  const s = input.trim().replace(/[。！!]+$/, "");
  const m = s.match(/^(?:请)?(?:帮我)?(?:打开|启动)\s*([^\s，,。：:]{2,16})$/);
  if (!m?.[1]) return null;
  const app = m[1];
  if (/(待办|知识库|配置|设置页|屏幕)/.test(app)) return null;
  return app;
}

function parseSimpleAddTodo(input: string): string | null {
  const s = input.trim().replace(/[。！!]+$/, "");
  if (/(排期|微信|打开|搜|复盘)/.test(s)) return null;
  const m1 = s.match(/^(?:请)?(?:帮我)?把\s*[「"']?(.+?)[」"']?\s*(?:写进|加入|记进|添加到)(?:我的)?待办$/);
  if (m1?.[1]) return m1[1].trim();
  const m2 = s.match(/^(?:请)?(?:帮我)?(?:添加|新建|记一条|写一条)待办\s*[：:，,\s]*(.+)$/);
  if (m2?.[1]) return m2[1].trim();
  return null;
}

function parseChongbuluoFast(input: string): { query: string; pushFeishu: boolean } | null {
  const s = input.trim();
  if (!s.includes("虫部落")) return null;
  const pushFeishu = /飞书/.test(s);
  const m = s.match(/虫部落(?:搜索|搜一下|搜|检索|查一下|查)\s*[：:，,\s]*([^\s，,。]+(?:\s+[^\s，,。]+){0,4})/);
  if (!m?.[1]) return null;
  const query = m[1].replace(/(并|然后)?(推送|推|更新|同步)到飞书.*$/, "").trim();
  return query ? { query, pushFeishu } : null;
}

/**
 * Human-speed Fast-Path router:
 * Dispatches unambiguous phone actions (WeChat send, music control, app open, simple todo)
 * directly to Android Portal's native macro engine (~0.3s - 2.5s) without wasting 15-40s on cloud LLM loops.
 */
export async function tryFastRoute(
  userText: string,
  deps: FastRouteDeps,
): Promise<FastRouteResult | null> {
  const started = Date.now();

  // 1. Native human-speed WeChat Send Macro (~1.5 - 3s!)
  const wx = parseWeChatSendCommand(userText);
  if (wx) {
    deps.onStep(`⚡ 极速直通微信宏：向「${wx.contact}」发送消息...`);
    try {
      const res = await deps.portal.runMacro({
        type: "wechat_send",
        contact: wx.contact,
        message: wx.message,
        autoSend: true,
      });
      const elapsedMs = Date.now() - started;
      const trace = res.steps?.length ? `\n执行链路：${res.steps.join(" → ")}` : "";
      return {
        handled: true,
        intent: "wechat_send_fast",
        text: `${res.ok ? "✅" : "⚠️"} ${res.message}${trace}`,
        elapsedMs,
      };
    } catch (err: any) {
      const msg = err?.message ?? String(err);
      if (/404/.test(msg)) {
        return {
          handled: true,
          intent: "wechat_send_fast_upgrade_needed",
          text: "⚠️ 当前手机上的 CodePlant Portal APK 版本过旧（缺少极速 /macro 接口）。请覆盖安装最新 **v0.4.0 app-debug.apk** 后即可 2 秒内完成微信发消息。",
          elapsedMs: Date.now() - started,
        };
      }
      return {
        handled: true,
        intent: "wechat_send_fast_error",
        text: `❌ 微信极速发送失败：${msg}`,
        elapsedMs: Date.now() - started,
      };
    }
  }

  // 2. Native human-speed Music / Media Control (~0.8 - 1.5s!)
  const media = parseMediaCommand(userText);
  if (media) {
    deps.onStep(`⚡ 极速媒体控制：${media.action}${media.appName ? ` (${media.appName})` : ""}...`);
    try {
      const res = await deps.portal.runMacro({
        type: "media_control",
        action: media.action,
        appName: media.appName || "",
      });
      const elapsedMs = Date.now() - started;
      return {
        handled: true,
        intent: "media_control_fast",
        text: `✅ ${res.message}`,
        elapsedMs,
      };
    } catch (err: any) {
      return {
        handled: true,
        intent: "media_control_fast_error",
        text: `❌ 媒体极速控制失败（请确认已安装 Portal v0.4.0）：${err?.message ?? String(err)}`,
        elapsedMs: Date.now() - started,
      };
    }
  }

  // 3. Instant single-app launch (~0.3s!)
  const openApp = parseSimpleOpenApp(userText);
  if (openApp) {
    deps.onStep(`⚡ 极速拉起应用：${openApp}...`);
    try {
      const res = await deps.portal.performAction({ type: "open_app", appName: openApp });
      const elapsedMs = Date.now() - started;
      return {
        handled: true,
        intent: "open_app_fast",
        text: `${res.ok ? "✅" : "⚠️"} ${res.message}（${elapsedMs}ms）`,
        elapsedMs,
      };
    } catch (err: any) {
      return {
        handled: true,
        intent: "open_app_fast_error",
        text: `❌ 打开「${openApp}」失败：${err?.message ?? String(err)}`,
        elapsedMs: Date.now() - started,
      };
    }
  }

  // 4. Instant Add Todo (~20ms!)
  const todoTitle = parseSimpleAddTodo(userText);
  if (todoTitle) {
    const todo = deps.butler.addTodo({ title: todoTitle, priority: "P1", estMinutes: 30 });
    deps.onButlerUpdated();
    const elapsedMs = Date.now() - started;
    return {
      handled: true,
      intent: "todo_add_fast",
      text: `✅ 已极速写入待办：「${todo.title}」[${todo.priority}]（${elapsedMs}ms）`,
      elapsedMs,
    };
  }

  // 5. Instant Chongbuluo search + optional Feishu push
  const cbl = parseChongbuluoFast(userText);
  if (cbl) {
    deps.onStep(`⚡ 极速虫部落检索：${cbl.query}...`);
    const res = await fetchChongbuluoBackground(cbl.query, deps.chongbuluoDir);
    let pushNote = "";
    if (cbl.pushFeishu) {
      const pushed = await deps.connectors.pushContent("feishu", {
        title: `虫部落检索：${cbl.query}`,
        markdown: res.markdownSummary,
        links: res.links,
      });
      pushNote = `\n\n飞书推送：${pushed.ok ? "✅" : "⚠️"} ${pushed.message}`;
    }
    const elapsedMs = Date.now() - started;
    return {
      handled: true,
      intent: "chongbuluo_fast",
      text: `${res.markdownSummary}${pushNote}\n（耗时 ${elapsedMs}ms）`,
      elapsedMs,
    };
  }

  return null;
}
