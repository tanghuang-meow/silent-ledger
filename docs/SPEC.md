# SilentLedger (静记) — V1 产品与技术规格说明书

> **版本**：V1.0 Spec Baseline  
> **目标设备**：Android（主适配 vivo OriginOS，无需 Root）  
> **核心理念**：零通知权限、零悬浮窗打扰、纯本地离线、静默自动记账、数据极致直观

---

## 1. 已确认的用户需求与硬约束

1. **纯个人自用，仅需 Android 适配**，技术栈为 **Kotlin + Jetpack Compose (Material 3) + Room**。
2. **所有第三方 App 通知权限均已关闭**：严禁依赖 `NotificationListenerService`。
3. **拒绝悬浮窗 / 灵动岛打扰**：严禁申请 `SYSTEM_ALERT_WINDOW`，不弹任何浮窗、不发通知栏消息，后台静默入账；用户主动打开 App 查看看板与复核。
4. **消费通道边界（已确认无国内线下直接刷实体卡 / 银行 App 直接转账）**：
   - **微信支付 & 支付宝**：覆盖全部国内日常消费（包含微信/支付宝绑定银行卡扣款，因双方支付成功页与官方账单均完整记录付款卡片）。
   - **境外银行卡动账短信**：仅境外消费会收到银行短信，需要后台静默监听短信、识别多币种并折算人民币。
   - **微信 / 支付宝官方账单 CSV 导入**：作为后台静默扣款（如乘车码延迟扣款、会员自动续费）的补漏手段，支持多来源自动合并与疑似重复复核。
5. **数据必须直观、真实**：
   - 首页直观呈现本月净支出、**扣除固定开销后的日均可用预算**、每日消费趋势、分类占比与商户下钻。
   - 网购退款必须能冲减原支出，不将退款错误计入“收入”污染图表。

---

## 2. 系统架构与模块边界

采用 4 模块解耦架构，将所有复杂业务逻辑下沉至**零 Android 依赖的纯 Kotlin JVM 模块**，确保算法可被极速、完备地单元测试，且 Android 框架层仅作薄壳桥接：

```text
silent-ledger/
├── core/
│   ├── model/        # 纯 Kotlin JVM：金额/币种、账单、多来源、复核队列、规则、固定开销、统计 DTO
│   ├── engine/       # 纯 Kotlin JVM：无障碍快照解析、境外短信解析、CSV 导入、去重合并、规则引擎、统计与预算引擎
│   └── database/     # Android Library：Room Entity/DAO/Database、Repository、JSON/CSV 全量备份与恢复
└── app/              # Android App：Compose Material 3 UI、图表看板、AccessibilityService、SmsReceiver、vivo 保活引导
```

---

## 3. 核心数据模型约束（`:core:model`）

### 3.1 金额与多币种（严禁使用 `Float` / `Double` 参与存储与累加）
- 所有本币统计金额以 `Long` 存**人民币分**（`amountCnyFen: Long`，例如 `¥24.50` 存为 `2450L`）。
- 原币种字段：`originalAmountMinor: Long` + `currencyCode: String`（ISO-4217，如 `"CNY"`, `"USD"`, `"JPY"`, `"HKD"`, `"EUR"`, `"GBP"`, `"SGD"`, `"AUD"`, `"CAD"`, `"KRW"`, `"THB"`, `"TWD"`, `"MOP"`）。
  - 注意零位小数币种（如 `JPY`, `KRW`）的 `minorUnitDigits = 0`，常规币种为 `2`。
- 汇率折算时使用 `BigDecimal` 与 `RoundingMode.HALF_UP` 计算 `amountCnyFen`，并在记录上快照保存 `fxRateUsedMicros: Long`（百万分之一倍率，如 `7.2450` 存为 `7_245_000L`）与 `fxRateSource: String`，确保历史账单不会因后续汇率变化而漂移。

### 3.2 同步友好的主键与软删除
- 所有主表实体使用 `UUID` 字符串主键（`id: String`），包含 `createdAtEpochMs: Long`、`updatedAtEpochMs: Long`、`deletedAtEpochMs: Long?`（软删除，便于未来无缝接入 WebDAV 同步）。

### 3.3 一笔账单保留多条来源（`EntrySource`）
吸收多来源对账思路：一笔逻辑消费 `LedgerEntry` 对应 `1..N` 条 `EntrySource`：
- `sourceType`:
  - `WECHAT_ACCESSIBILITY`
  - `ALIPAY_ACCESSIBILITY`
  - `BANK_SMS_OVERSEAS`
  - `WECHAT_BILL_IMPORT`
  - `ALIPAY_BILL_IMPORT`
  - `MANUAL`
  - `RECURRING`
- `externalTradeNo: String?`（微信交易单号 / 支付宝交易订单号）
- `paymentChannel: String?`（例如 `零钱`、`花呗`、`招商银行储蓄卡(1234)`、`Visa尾号5678`）
- `rawMerchant: String`
- `rawTimestampEpochMs: Long`
- `fingerprint: String`（防无障碍同一屏重复触发、防同一条短信重复入库）
- `rawSnippet: String`（脱敏后的原始文本摘要，仅存本地供核对）

### 3.4 账单类型与退款冲减
- `EntryType`: `EXPENSE`、`INCOME`、`REFUND`、`TRANSFER`、`IGNORED`
- `linkedEntryId: String?`：退款单可关联到原支出单。
  - **统计口径**：原支出 `10000` 分，关联退款 `3000` 分 → 归属分类净支出为 `7000` 分，不增加 `INCOME`；若跨月退款，现金流视图仍可在退款实际发生日呈现资金回流。
- 预留 V2 扩展字段（V1 保持默认可空/默认 0）：`reimbursableMinor: Long = 0`（待收/报销/AA 份额扩展位）、`tags: List<String>`。

---

## 4. 核心引擎设计规格（`:core:engine`）

### 4.1 微信 & 支付宝无障碍快照解析器
为了彻底解耦 Android `AccessibilityNodeInfo` 并支持全量单元测试，定义纯 Kotlin 输入模型：
```kotlin
data class UiNodeSnapshot(
    val text: String?,
    val contentDescription: String?,
    val viewIdResourceName: String?,
    val className: String?,
    val boundsLeft: Int = 0,
    val boundsTop: Int = 0,
    val boundsRight: Int = 0,
    val boundsBottom: Int = 0,
    val isClickable: Boolean = false,
)

data class ScreenSnapshot(
    val packageName: String,          // com.tencent.mm / com.eg.android.AlipayGphone
    val windowClassName: String?,
    val capturedAtEpochMs: Long,
    val nodes: List<UiNodeSnapshot>,
)
```

**关键防误抓与鲁棒性要求**：
1. **严格区分“实时支付结果页”与“历史账单详情页”**：
   - 用户自己打开微信/支付宝翻看旧账单时，页面会出现“账单详情 / 交易单号 / 商户单号 / 对此订单有疑问”等特征词——解析器必须识别并**拒绝抓取历史账单页**！
   - 仅当页面存在明确的实时支付完成特征（如微信「支付成功」「完成」按钮组合；支付宝「支付成功」「付款成功」「完成」组合且不含历史详情页特征）时才产出草稿。
2. **优先提取实付金额而非原价/优惠金额**：
   - 面对满减、立减金、红包抵扣同时出现在屏幕上的场景，必须准确提取最终实付金额，不被“已优惠 ¥5.00”或营销广告数字（如“满100减20”“开通省钱卡立省18元”）干扰。
3. **提取付款方式与商户名**：
   - 提取商户名并做清洗（去掉多余空白、前缀符号）。
   - 提取付款方式（零钱、零钱通、花呗、余额宝、XX银行储蓄卡/信用卡(尾号)）。
4. **防抖与防重复触发（Stateful Session Debouncer）**：
   - Android 无障碍在支付成功页停留期间会连续派发多次 `TYPE_WINDOW_CONTENT_CHANGED`。
   - 引擎内置去抖器：同一签名（包名 + 实付金额 + 商户）在可配置冷却窗口（默认 45 秒）内只产出一次消费草稿；同时提供屏幕稳定帧判断（等到金额和商户均非空且页面稳定后触发）。

### 4.2 境外银行卡动账短信解析器
输入 `(sender: String, body: String, receivedAtEpochMs: Long)`：
1. **严格白名单/排除过滤（零误报优先）**：
   - 坚决拒绝：验证码、动态密码、登录提醒、还款提醒、账单出账通知、额度调整、营销推广、消费失败/余额不足/交易被拒通知。
   - 仅放行明确的境外消费入账或境外退款/撤销短信。
2. **覆盖主流国内银行境外发卡短信模板**：
   - 至少覆盖并实测单测样例：招商银行、中国银行、工商银行、建设银行、农业银行、交通银行、中信银行、浦发银行、广发银行、兴业银行、光大银行、平安银行、汇丰中国（以及通用中英文外币消费模板兜底）。
3. **多币种与金额精准解析**：
   - 支持币种代码（USD/JPY/HKD/EUR/GBP/SGD/AUD/CAD/KRW/THB/TWD/MOP）、中文币种名（美元/日元/港币/港元/欧元/英镑/新元/澳元/加元/韩元/泰铢/新台币/澳门元）与符号（`$`, `US$`, `HK$`, `€`, `£`, `¥`/`JPY` 结合上下文区分日元与人民币）。
   - 正确解析带千分位逗号金额（`1,234.56`、`12,800`）。
   - 若短信同时给出外币金额和折合人民币金额（如“消费USD12.99，折合人民币94.12元”），优先使用短信内自带折合人民币金额，否则通过 `FxRateProvider` 自动换算。
   - 提取银行名、卡尾号（4 位）、商户名（如 `APPLE.COM/BILL`、`AMAZON JP`、`7-ELEVEN`）、消费 vs 退款类型。

### 4.3 微信 & 支付宝官方账单 CSV 导入解析器
1. **微信支付 CSV**：
   - 支持 UTF-8 / UTF-8 BOM；自动跳过文件头部的导出汇总说明行，动态定位 `交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注` 表头行。
   - 正确清洗 `¥` 符号、千分位逗号、字段内嵌逗号与引号、单号尾部制表符 `\t`。
   - 正确处理 `收/支` 为 `/`（如零钱提现、信用卡还款、零钱通转入转出 → `TRANSFER`）以及 `已全额退款` / `已退款(￥xx)` / `对方已退还` 状态。
2. **支付宝 CSV**：
   - 同时支持 **GBK / GB18030** 与 **UTF-8 (BOM)** 自动编码探测（支付宝官方导出默认常为 GBK）。
   - 自动定位真实表头行，兼容新旧两版支付宝账单表头字段名差异。
   - 过滤 `交易关闭`、`等待付款` 等未实际扣款流水；正确识别退款流水并尝试通过关联订单号自动关联原支出。

### 4.4 多来源去重与疑似重复复核引擎（`DeduplicationEngine`）
- **Tier 1：强确定自动合并（无需打扰用户）**
  - `externalTradeNo` 相同 → 跳过重复导入；
  - 同一账单来源的 `fingerprint` 相同 → 跳过；
  - 实时无障碍抓取记录 + 后续导入的微信/支付宝官方账单：**同平台 + 金额完全一致 + 时间差 ≤ 120 秒 + 商户高度匹配** → 自动将官方账单挂接为该 `LedgerEntry` 的第二条 `EntrySource`（补全交易单号与精准支付卡片），支出金额不变！
- **Tier 2：疑似重复复核队列（`DuplicateCandidate`）**
  - 同金额且时间接近（如 ≤ 10 分钟内）但商户文字不完全一致，或跨渠道同金额疑似重复 → 不静默丢弃，也不强行合并，生成带可读理由（如 `金额相同 ¥24.00 · 时间相差 52 秒 · 商户相似`）的 `DuplicateCandidate` 进入 App 内「待核对」区。
  - 支持三种决策：**合并为同一笔**、**两笔都保留**（记录 `pairFingerprint`，下次导入不再对同一对记录反复弹窗）、**稍后处理**。

### 4.5 自动归类规则引擎（`CategoryRuleEngine`）
- 支持用户「修改分类 → 勾选『以后也这样记』」一键生成规则。
- 规则支持：商户关键词包含/精确/正则、支付平台、时间段（如 `06:00-10:00` 早餐 vs `11:00-14:00` 午餐）、金额区间、优先级与启停开关；保存规则前支持预览历史命中条数，默认只作用于未来新消费（可选一键回溯应用）。
- 内置高质量中文日常商户预设词库，首次使用即有高自动分类命中率。

### 4.6 统计与直观预算引擎（`LedgerAnalyticsEngine`）
1. **退款净额口径**：分类统计、月度总支出、每日趋势均自动扣除已关联退款金额，保证消费图表真实反映净花销。
2. **扣除固定开销后的日均可用预算**：
   - 公式：`remainingSafeBudget = monthlyBudgetCnyFen - monthNetExpenseCnyFen - unpaidFixedExpensesCnyFen`
   - `dailyAvailableCnyFen = remainingSafeBudget / remainingDaysInclusive`
   - 当某项固定开销（如房租/话费/宽带）在本月实际入账后，自动解除对应预留，避免重复扣除。
3. **直观看板输出**：
   - 月度总览卡片（净支出、收入、日均支出、剩余预算、日均可用）
   - 每日净支出序列（驱动柱状图与热力日历）
   - 分类汇总 + 每个分类下的商户消费排行榜（按金额降序）
   - 待核对提醒计数（未分类条目数 + 待复核疑似重复数）

---

## 5. Android 系统集成与 vivo OriginOS 适配（`:app`）

1. **权限最小化**：
   - 仅申请：`BIND_ACCESSIBILITY_SERVICE`（系统设置开启）、`RECEIVE_SMS`（仅解析境外银行短信）。
   - **不申请**：`SYSTEM_ALERT_WINDOW`（无悬浮窗）、`POST_NOTIFICATIONS`（零通知打扰）、`BIND_NOTIFICATION_LISTENER_SERVICE`、`INTERNET`（默认纯离线；若未来加手动拉取汇率则明确可选）。
2. **无障碍服务轻量化保活**：
   - `accessibility_service_config.xml` 仅监听 `com.tencent.mm` 与 `com.eg.android.AlipayGphone`，绝不遍历其他 App 屏幕，省电且保护隐私。
   - 事件处理在后台单线程协程调度器上节流执行，避免卡顿或阻塞主线程。
3. **vivo OriginOS 专属配置向导**：
   - 检测无障碍服务状态、短信权限状态、电池优化白名单状态。
   - 提供清晰的 vivo OriginOS 分步操作指引（自启动、允许后台高耗电、最近任务下滑加锁）及直达系统设置跳转按钮。

---

## 6. 质量与验收标准

1. `:core:model` 与 `:core:engine` 保持 **100% 纯 Kotlin JVM**，所有测试通过 `.\gradlew.bat :core:model:test :core:engine:test` 秒级通过。
2. 核心解析与引擎测试必须覆盖真实脏数据与边界场景：
   - 微信/支付宝多种支付成功页布局 + 优惠立减 + 严防误抓历史账单详情页 + 连续触发去抖；
   - 10+ 家主流银行境外消费/退款短信 + 多币种（含 JPY/KRW 零位小数与千分位逗号）+ 严防误抓验证码/还款/拒绝交易短信；
   - 微信 UTF-8 BOM CSV 与支付宝 GBK/UTF-8 CSV 解析 + 退款行关联；
   - 多来源自动合并 + 疑似重复复核 + `KEPT_BOTH` 记忆防反复打扰；
   - 退款净支出统计 + 扣除未付固定开销后的日均可用预算及扣款后解除预留。
3. `:app:assembleDebug` 在本地 Windows 环境（JDK 21 + Android SDK 36）零错误产出可安装 APK。
