# CodePlant phone-agent

## 项目地图
- `android-portal/`：唯一主 App（Kotlin 独立无服务器版，内置 SQLite、大模型故障切换、无障碍控屏、悬浮 1 秒急停与 WebViewAssetLoader 界面），`applicationId` 保持 `com.codeplant.portal` 不变
- `pi-server/`：旧版 Termux 调试后端（已默认关闭公网监听与默认 `*` CORS，不再是 APK 运行必需依赖）
- `docs/`：架构规划书、APK_PLAN 与操作手册
- `version.properties`：唯一版本来源

## 规则
- 不提交密钥、令牌、`.env`、`*.jks` 或个人用户数据
- 调试端口（18788）默认关闭，不再使用硬编码开发令牌
- 界面统一采用深色设计变量（零原生白底 `<select>`），严格遵守安全分级（密码/支付/银行黑名单代码层硬拦截）
