# CodePlant phone-agent

## 项目地图
- `android-portal/`：唯一主 App（Kotlin 独立无服务器版，内置 SQLite v10、大模型故障切换、QQ 自动回复机器人与文件抓取/直达/分发引擎、设置→MISC 出租房全物品分类台账与效期双节点提醒、设置→MISC 工艺步骤与实操指南、全量折叠项本页排序与跨页/MISC自由迁移、多镜像竞速更新与 R8 瘦身、无障碍控屏、悬浮 1 秒急停与 WebViewAssetLoader 界面），`applicationId` 保持 `com.codeplant.portal` 不变
- `tools/pc-file-receiver.py`：电脑端零依赖局域网 QQ 文件接收归档脚本
- `pi-server/`：旧版 Termux 调试后端（已默认关闭公网监听与默认 `*` CORS，不再是 APK 运行必需依赖）
- `docs/`：架构规划书、需求总纲与 `IDEA_CHANGELOG.md`
- `version.properties`：唯一版本来源（当前 `v1.6.3 / Build 23`）

## 规则
- 不提交密钥、令牌、`.env`、`*.jks` 或个人用户数据
- 调试端口（18788）默认关闭，不再使用硬编码开发令牌
- 界面统一采用深色设计变量（零原生白底 `<select>`），严格遵守安全分级（密码/支付/银行黑名单代码层硬拦截）
