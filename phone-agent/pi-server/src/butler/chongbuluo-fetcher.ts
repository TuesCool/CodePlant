import fs from "node:fs";
import path from "node:path";

export interface ChongbuluoLinkItem {
  title: string;
  url: string;
  snippet: string;
  source: string;
}

export interface ChongbuluoSearchResult {
  query: string;
  mode: "background_fetch" | "needs_phone_control";
  links: ChongbuluoLinkItem[];
  sources: Array<{ name: string; url: string; title: string; snippet: string }>;
  markdownSummary: string;
  savedPath?: string;
  fallbackReason?: string;
}

function stripHtmlToText(html: string): string {
  return html
    .replace(/<script[\s\S]*?<\/script>/gi, " ")
    .replace(/<style[\s\S]*?<\/style>/gi, " ")
    .replace(/<[^>]+>/g, " ")
    .replace(/&nbsp;/gi, " ")
    .replace(/&amp;/gi, "&")
    .replace(/&lt;/gi, "<")
    .replace(/&gt;/gi, ">")
    .replace(/&quot;/gi, '"')
    .replace(/&#39;/g, "'")
    .replace(/\s+/g, " ")
    .trim();
}

function extractTitle(html: string): string {
  const m = html.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
  return m ? stripHtmlToText(m[1]).slice(0, 120) : "";
}

function decodeBingUrl(rawUrl: string): string {
  const clean = rawUrl.replace(/&amp;/gi, "&");
  try {
    const parsed = new URL(clean);
    if (parsed.hostname.includes("bing.com") && parsed.pathname.startsWith("/ck/a")) {
      const u = parsed.searchParams.get("u");
      if (u && u.startsWith("a1")) {
        const b64 = u.slice(2).replace(/-/g, "+").replace(/_/g, "/");
        const decoded = Buffer.from(b64, "base64").toString("utf-8");
        if (/^https?:\/\//i.test(decoded)) return decoded;
      }
    }
  } catch {
    // keep raw url
  }
  return clean;
}

function extractBingLinks(html: string): ChongbuluoLinkItem[] {
  const items: ChongbuluoLinkItem[] = [];
  const blockRegex = /<li[^>]*class="[^"]*b_algo[^"]*"[^>]*>([\s\S]*?)<\/li>/gi;
  let m: RegExpExecArray | null;
  while ((m = blockRegex.exec(html)) !== null && items.length < 10) {
    const block = m[1];
    const linkMatch = block.match(/<h2[^>]*>[\s\S]*?<a[^>]*href="([^"]+)"[^>]*>([\s\S]*?)<\/a>/i);
    if (!linkMatch) continue;
    const url = decodeBingUrl(linkMatch[1]);
    const title = stripHtmlToText(linkMatch[2]).slice(0, 120);
    if (!/^https?:\/\//i.test(url) || !title) continue;
    const snipMatch = block.match(/<p[^>]*>([\s\S]*?)<\/p>/i);
    const snippet = snipMatch ? stripHtmlToText(snipMatch[1]).slice(0, 220) : "";
    items.push({ title, url, snippet, source: "Bing 虫部落站内索引" });
  }
  return items;
}

function extractChongbuluoForumLinks(html: string): ChongbuluoLinkItem[] {
  const items: ChongbuluoLinkItem[] = [];
  const seen = new Set<string>();
  const aRegex = /<a[^>]*href="([^"]*(?:thread-\d+-\d+-\d+\.html|mod=viewthread[^"]*))"[^>]*>([\s\S]*?)<\/a>/gi;
  let m: RegExpExecArray | null;
  while ((m = aRegex.exec(html)) !== null && items.length < 10) {
    let href = m[1].replace(/&amp;/gi, "&").trim();
    if (!href.startsWith("http")) {
      href = `https://www.chongbuluo.com/${href.replace(/^\/+/, "")}`;
    }
    const title = stripHtmlToText(m[2]).slice(0, 120);
    if (!title || title.length < 4 || seen.has(href)) continue;
    seen.add(href);
    items.push({ title, url: href, snippet: "虫部落社区原帖直达链接", source: "虫部落社区" });
  }
  return items;
}

/**
 * 虫部落优先后台抓取器（v0.3）：
 * - 抓取真实可点击链接（虫部落帖子 + Bing site:chongbuluo.com 直链解码）
 * - 同时附带虫部落快搜聚合直达入口，支持一键点击跳转、入库或推送飞书
 */
export async function fetchChongbuluoBackground(
  query: string,
  outputDir: string,
): Promise<ChongbuluoSearchResult> {
  const cleanQuery = query.trim();
  const encoded = encodeURIComponent(cleanQuery);

  const targets = [
    { name: "Bing 虫部落站内索引", url: `https://cn.bing.com/search?q=site:chongbuluo.com+${encoded}` },
    { name: "虫部落社区检索", url: `https://www.chongbuluo.com/search.php?mod=forum&srchtxt=${encoded}` },
    { name: "虫部落快搜导航", url: "https://search.chongbuluo.com/" },
  ];

  const sources: ChongbuluoSearchResult["sources"] = [];
  const extractedLinks: ChongbuluoLinkItem[] = [];
  const seenUrls = new Set<string>();
  let blockedOrJsHeavy = 0;

  const pushLink = (item: ChongbuluoLinkItem) => {
    if (!item.url || seenUrls.has(item.url)) return;
    seenUrls.add(item.url);
    extractedLinks.push(item);
  };

  await Promise.all(
    targets.map(async (target) => {
      try {
        const resp = await fetch(target.url, {
          headers: {
            "User-Agent":
              "Mozilla/5.0 (Linux; Android 14; Xiaomi 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36",
            "Accept-Language": "zh-CN,zh;q=0.9",
          },
          signal: AbortSignal.timeout(10_000),
        });
        const html = await resp.text();
        const title = extractTitle(html);
        const text = stripHtmlToText(html);

        if (target.url.includes("bing.com")) {
          extractBingLinks(html).forEach(pushLink);
        } else if (target.url.includes("www.chongbuluo.com")) {
          extractChongbuluoForumLinks(html).forEach(pushLink);
        }

        const looksBlocked =
          !resp.ok ||
          text.length < 180 ||
          /请先登录|验证码|Just a moment|cf-browser-verification/i.test(text);
        if (looksBlocked) blockedOrJsHeavy++;

        sources.push({
          name: target.name,
          url: target.url,
          title: title || target.name,
          snippet: text.slice(0, 800),
        });
      } catch (err: any) {
        blockedOrJsHeavy++;
        sources.push({
          name: target.name,
          url: target.url,
          title: `${target.name}（请求异常）`,
          snippet: err?.message ?? String(err),
        });
      }
    }),
  );

  // Append direct jump links so the user always has 1-click clickable search portals
  pushLink({
    title: `虫部落快搜聚合页：${cleanQuery}`,
    url: `https://search.chongbuluo.com/`,
    snippet: "打开虫部落快搜多引擎聚合页",
    source: "快搜直达",
  });
  pushLink({
    title: `虫部落社区站内搜索：${cleanQuery}`,
    url: `https://www.chongbuluo.com/search.php?mod=forum&srchtxt=${encoded}`,
    snippet: "直接打开虫部落论坛搜索结果页",
    source: "社区直达",
  });
  pushLink({
    title: `Bing 虫部落站内全文检索：${cleanQuery}`,
    url: `https://cn.bing.com/search?q=site:chongbuluo.com+${encoded}`,
    snippet: "免登录直达 Bing 收录的虫部落原帖",
    source: "站内直达",
  });

  const needsPhone = extractedLinks.length <= 3 && blockedOrJsHeavy >= targets.length;
  const markdownLines = [
    `# 虫部落搜索整理：${cleanQuery}`,
    `- 采集时间：${new Date().toLocaleString("zh-CN")}`,
    `- 命中直达链接：${extractedLinks.length} 条`,
    `- 模式：${needsPhone ? "部分源受限（已附直达链接，可点击或切换手机控屏）" : "后台抓取完成"}`,
    "",
    "## 直达链接清单",
    ...extractedLinks.map(
      (item, idx) =>
        `${idx + 1}. **[${item.title}](${item.url})**（${item.source}）\n   ${item.snippet || ""}`,
    ),
    "",
  ];

  const markdownSummary = markdownLines.join("\n");
  fs.mkdirSync(outputDir, { recursive: true });
  const safeSlug = cleanQuery.replace(/[^a-zA-Z0-9\u4e00-\u9fa5_-]+/g, "_").slice(0, 40) || "query";
  const savedPath = path.join(outputDir, `${new Date().toISOString().slice(0, 10)}_${safeSlug}.md`);
  fs.writeFileSync(savedPath, markdownSummary, "utf-8");

  return {
    query: cleanQuery,
    mode: needsPhone ? "needs_phone_control" : "background_fetch",
    links: extractedLinks,
    sources,
    markdownSummary,
    savedPath,
    fallbackReason: needsPhone ? "站内检索可能需登录或动态渲染，已保留直达链接。" : undefined,
  };
}
