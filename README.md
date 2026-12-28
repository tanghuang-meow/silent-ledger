# SilentLedger (静记)

面向 **Android（重点适配 vivo OriginOS）** 的纯本地、零打扰自动记账工具。

- **零通知依赖**：完全不依赖任何 App 的通知权限，也不用 Root / Xposed。
- **零浮窗打扰**：不做灵动岛、不弹悬浮窗、不发通知栏提醒——后台静默入账，打开 App 即可直观查看消费数据。
- **精准覆盖真实个人消费通道**：
  1. **微信支付 & 支付宝 & 京东 / 美团 / 抖音**：通过 Android `AccessibilityService`（无障碍识屏）在实时支付成功页静默抓取金额、商户与付款账户（含绑定的银行卡与京东/美团/抖音银行卡直连支付）；跨 App 跳转 90 秒内同额自动合并防双记。
  2. **境外银行卡消费**：通过后台短信监听静默解析银行境外动账短信，保留原币种与金额并按汇率折算人民币汇总。
  3. **官方账单导入补漏（原生支持 `.xlsx` & `.csv`）**：支持导入微信 / 支付宝官方导出的 `.xlsx` 与 `.csv` 年度/月度账单（纯 JDK 安全解析，无需重型 POI 依赖），自动进行**多来源合并与疑似重复复核**。
  4. **零元流水 & 噪音商户静默隔离区**：默认自动隔离 `0.00` 元预充消费（如企鹅科技饮水机通用小票、校园一卡通 0 元流水），并支持自定义商户/渠道隔离规则，隔离区随时可查可一键恢复。
- **直观的数据体验与 A+C 动态天气美学**：
  - **跟随手机深色模式（浅色晴窗毛玻璃 A / 深色暗调微光 C）**，内建 5 种实时动态天气背景（晴朗/细雨/多云/晴夜/微雪），可选城市级粗略定位（仅 `ACCESS_COARSE_LOCATION`，坐标保留约 1 公里精度）或手动城市单向拉取 Open-Meteo 天气，也支持一键关闭联网天气；退后台自动暂停动画零耗电。
  - **3 款可切换 OC 桌面图标**：内置「歪头元气（默认）/ 温柔微笑 / 委屈鼓嘴」，可在「设置」实时切换。
  - 首页一眼看清本月净支出、扣除未付固定开销后的**日均可用预算**、近 7 日消费柱状图、分类环形图与商户排行下钻、消费热力日历。
  - 退款自动冲减原支出（含跨月退款与手动关联），避免网购退货拉高支出曲线。
  - 修改分类旁一键「以后也这样记」（带历史命中条数预览与独立回溯历史），自动学习个人消费规则。
  - 100% 本地离线存储（Room / SQLite，账本永不联网），显式禁用云端备份与设备迁移，支持带版本号的 JSON 全量备份与原子替换恢复。

## 模块结构

| 模块 | 职责 | 依赖范围 |
| --- | --- | --- |
| `:core:model` | 领域模型、整数分金额与多币种模型、多来源溯源、规则与预算模型 | 纯 Kotlin JVM（零 Android 依赖） |
| `:core:engine` | 微信/支付宝无障碍快照解析、境外银行短信解析、微信/支付宝 CSV 账单导入、多来源去重合并、规则引擎、退款冲减与预算统计引擎 | 纯 Kotlin JVM（零 Android 依赖，可毫秒级跑全量单测） |
| `:core:database` | Room 数据库、DAO、Repository、本地备份/恢复序列化 | Android Library + Room |
| `:app` | Jetpack Compose Material 3 界面、直观统计图表、Android 无障碍与短信监听服务、vivo OriginOS 保活向导 | Android App |

完整产品与架构规格见 [docs/SPEC.md](docs/SPEC.md)。

## 本地构建（Windows PowerShell）

本项目默认使用 Android Gradle Plugin `8.13.0` + Kotlin `2.2.20` + Android SDK `36`（`minSdk = 28`, `targetSdk = 36`），需 JDK 21：

```powershell
$env:JAVA_HOME = "D:\SDK\jbr"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

# 运行纯 Kotlin 核心引擎单元测试
.\gradlew.bat :core:model:test :core:engine:test

# 构建 Debug APK
.\gradlew.bat :app:assembleDebug
```

编译产物位于 `app/build/outputs/apk/debug/app-debug.apk`，可通过数据线 `adb install -r` 或直接传输至手机安装。

## 协作分工

- **Core Architecture & Engines (`:core:model`, `:core:engine`, `:core:database`)**：Codex (Yukino) 主导核心解析、去重合并、规则引擎、统计口径与高覆盖率单测。
- **Android Integration & UI/UX (`:app`)**：Gemini 主导 Jetpack Compose Material 3 视觉与图表看板、Android 系统服务桥接、vivo OriginOS 权限保活引导与整包集成。

## License

MIT
