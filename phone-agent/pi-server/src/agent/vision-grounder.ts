import type { Model, Models } from "@earendil-works/pi-ai";
import type { ScreenPerception } from "./portal-client.ts";

/**
 * Dual-model Vision Grounding Sidecar:
 * When the primary reasoning model is text-only (e.g. DeepSeek-Chat / GLM-4.7-Flash)
 * and the phone screen has a sparse/empty accessibility tree (e.g. WeChat self-drawn canvas),
 * this sidecar sends the coordinate-grid-annotated screenshot to any configured vision model
 * (e.g. free glm-4.6v-flash / Qwen2.5-VL / GPT-4o) to extract exact page state + (x, y) targets.
 */
export async function analyzeScreenshotWithVisionModel(
  models: Models,
  visionModel: Model<any>,
  screen: ScreenPerception,
  focusHint = "",
): Promise<string> {
  if (!screen.imageBase64) {
    return "(未能获取到手机截图，无法进行视觉识屏)";
  }

  const promptText = [
    `手机屏幕分辨率: ${screen.width}x${screen.height}，前台包名: ${screen.foregroundPackage || "未知"}。`,
    "截图上叠加了橙色像素坐标网格（每隔 200px 标有 x=... 和 y=...）。",
    focusHint ? `当前任务关注点: ${focusHint}` : "",
    "请严格按以下简洁中文结构输出，不要废话：",
    "1. 当前页面判定：（例如：微信首页聊天列表 / 微信搜索页 / 与某联系人的聊天窗口 / 登录页 / 弹窗遮罩）",
    "2. 关键可点击目标坐标（按像素估计中心点 x, y）：",
    "   - 列出最重要的 6~12 个可见按钮/图标/列表项/输入框，格式：`目标名称 -> (x, y)`",
    "3. 下一步最安全建议：（一句话指出应点击哪个坐标或输入框）",
  ]
    .filter(Boolean)
    .join("\n");

  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 22_000);
  try {
    const stream = await models.streamSimple(
      visionModel,
      {
        systemPrompt:
          "你是手机 GUI 视觉定位专家（Vision Grounder）。根据截图和橙色像素参考网格，精准识别当前页面状态与各交互控件的中心像素坐标 (x, y)。",
        messages: [
          {
            role: "user",
            content: [
              { type: "text", text: promptText },
              {
                type: "image",
                data: screen.imageBase64,
                mimeType: screen.imageMimeType || "image/jpeg",
              },
            ],
            timestamp: Date.now(),
          },
        ],
      },
      {
        maxTokens: 1024,
        cacheRetention: "none",
        signal: controller.signal,
      },
    );

    let text = "";
    let errMsg = "";
    for await (const ev of stream) {
      if (ev.type === "text_delta" && ev.delta) text += ev.delta;
      if (ev.type === "error") errMsg = ev.error?.errorMessage || "视觉模型返回错误";
      if (ev.type === "done" && ev.message?.errorMessage) errMsg = ev.message.errorMessage;
    }
    if (errMsg) return `(视觉辅助模型 ${visionModel.id} 调用失败: ${errMsg})`;
    return text.trim() || `(视觉辅助模型 ${visionModel.id} 未返回有效识别文本)`;
  } catch (err: any) {
    return `(视觉辅助模型 ${visionModel.id} 超时或异常: ${err?.message ?? String(err)})`;
  } finally {
    clearTimeout(timer);
  }
}
