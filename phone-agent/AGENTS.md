# CodePlant phone-agent

## 项目地图
- `android-portal/`：唯一主 App（Kotlin 独立无服务器版，内置 SQLite v10、GrowthScoreEngine 成长等级与番茄专注持久化、UpdateFlowPolicy 一键检查-下载-重启-更新日志闭环、全局命令面板⌘与MISC搜索筛选、指令模板历史、Plan Mode 无限步自纠偏闭环与无损长文草稿采集、标题栏活跃模型剩余Token监控、无障碍 swipe 自由滑动与手势轨迹实验室、MISC toolbox[语音/OCR/翻译/PDF-MD-DOCX-CSV互转/图转GIF-PDF/链接图文梳理与内置浏览器DOM提取]、QQ 自动回复与文件抓取/直达/分发、出租房物品台账、工艺步骤、全量折叠项本页排序与跨页/MISC迁移），`applicationId` 保持 `com.codeplant.portal` 不变
- `tools/pc-file-receiver.py`：电脑端零依赖局域网 QQ 文件接收归档脚本
- `pi-server/`：旧版 Termux 调试后端（已默认关闭公网监听与默认 `*` CORS，不再是 APK 运行必需依赖）
- `docs/`：架构规划书、需求总纲与 `IDEA_CHANGELOG.md`
- `version.properties`：唯一版本来源（当前 `v1.9.0 / Build 27`）

## 规则
- 不提交密钥、令牌、`.env`、`*.jks` 或个人用户数据
- 调试端口（18788）默认关闭，不再使用硬编码开发令牌
- 界面统一采用深色设计变量（零原生白底 `<select>`），严格遵守安全分级（密码/支付/银行黑名单代码层硬拦截）
