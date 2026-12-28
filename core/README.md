# 静记核心模块接入

三个模块都使用 `com.tanghuang.silentledger.core` 包前缀。金额按原币最小单位和人民币分存储，类型决定方向。不要传负金额，也不要在界面层重新按当前汇率折算历史记录。

## 采集与落库

下列对象在应用或服务生命周期内复用。仓储可由多个入口共享。单条和批量写入分别在一个 Room 事务中完成。解析和看板计算放到后台线程执行。

```kotlin
val repository: LedgerRepository = RoomLedgerRepository.create(applicationContext)
val payments = AccessibilitySessionDebouncer()
val alerts = DefaultOverseasSmsParser()
val statements = CompositeBillStatementParser()
```

- 仅在用户开启服务后传入下表支持的 `ScreenSnapshot`。按采集顺序调用 `payments.offer(snapshot)`。两次有效采样一致可以出单，使用平台默认名时先留出时间等商户信息出现。只出现一帧的回执默认等待 500 ms，最长缓冲 2 秒。各包独立计时，同包历史或失败帧仍会撤销候选。勿逐帧 reset，否则会清除 45 秒冷却记录。
- 已获用户授权的短信，先按消息拼接分段，用 `alerts.parse(sender, body, timestampMillis)`。同一条短信重试沿用原始时间戳。解析返回 null 即忽略，勿持久化或记录原短信、屏幕树、验证码。银行名称与服务号只作为格式线索。
- 用 `statements.parse(bytes, fileName)` 识别微信、支付宝 CSV 和 XLSX。选择器同时接受 `text/csv` 和 `application/vnd.openxmlformats-officedocument.spreadsheetml.sheet`。应用层读取数据时限制为 8 MiB，解析器按文件头分流，旧的 `CompositeBillCsvParser` 仍可单独使用。两种格式共用交易指纹、退款关联和单号清洗逻辑。向用户显示 `warnings` 和 `skippedRows`。只有退款状态、没有独立退款明细时保留原支出并提示核对。
- CSV 支持 UTF-8、UTF-8 BOM、GBK 和 GB18030。日期与时间可用制表符或连续空白分隔。引号内可换行，末尾未闭合时保留之前的完整记录并提示跳过残段。列数不符的行单独跳过，其他引号结构错误拒收整份文件。
- 支付宝支出中，待发货、等待卖家发货、待收货、等待确认收货等状态按已实付处理。等待买家付款、交易关闭、货到付款、失败等状态仍跳过。确认收货后再次导入相同交易单号不会新增支出。后续独立退款行能按原单号冲减支出。
- XLSX 读取 `xl/worksheets/sheet1.xml`，支持 UTF-8 XML、共享及内联文本、日期样式、1900 和 1904 日期系统，时间按 UTC+8 解释。公式行跳过并告警。拒绝 DTD、外部实体、异常路径、超限 ZIP 和损坏的 XML。每次扫描累计解压上限为 64 MiB，最多 256 个成员。两种格式最多 5 万行，XLSX 含表头与说明行。请直接选择原始导出文件，避免编辑器将长单号保存为舍入后的数值。
- 解析成功后调用 `repository.ingestDraft(draft)` 或 `repository.ingestDrafts(result.drafts)`。批量结果与输入顺序一致。四种结果为 Inserted、AttachedToExisting、QueuedDuplicate 和 Skipped。重复导入和等待复核中的来源均不重复入账。手工新建用独立 UUID 做 fingerprint，重试复用该值。
- 需要自定义离线汇率时，传入 `RoomLedgerRepository.create(context, rates)`，实现 `FxRateProvider`。短信给出的人民币值优先。默认值为内置估算汇率，界面可按 `fxRateSource == "builtin-estimate"` 标注估算。待复核的汇率也按首次接收时保存。没有在线汇率服务。

## 支付页与跨应用合并

| 应用 | 包名 | SourceType |
| --- | --- | --- |
| 微信 | `com.tencent.mm` | `WECHAT_ACCESSIBILITY` |
| 支付宝 | `com.eg.android.AlipayGphone` | `ALIPAY_ACCESSIBILITY` |
| 京东 | `com.jingdong.app.mall` | `JD_ACCESSIBILITY` |
| 美团、美团外卖 | `com.sankuai.meituan`、`com.sankuai.meituan.takeoutnew` | `MEITUAN_ACCESSIBILITY` |
| 抖音 | `com.ss.android.ugc.aweme` | `DOUYIN_ACCESSIBILITY` |

`CompositeAccessibilityParser` 统一路由。商户页明确标注微信或支付宝付款时跳过。否则，一条钱包采集和一条商户采集的人民币支出金额完全一致且时间差不超过 90 秒时，自动配对一次。多个候选优先选择时间最近的未配对记录。明确的卡尾号冲突，或最近的候选在时间和商户证据上仍然并列时，进入复核。保留商户名、商品备注和钱包付款方式，官方账单可根据钱包原始商户继续补单号。不同消费在窗口内恰好同额仍有误合并风险。两个钱包之间、两个商户应用之间以及账单文件均不使用这条 90 秒规则。

### 快捷收银台与商户补全

微信和支付宝的实时消费回执可以没有“完成”按钮。美团及外卖支持购买成功、支付完成、出券成功和已支付等回执，识别极速支付及银行卡。商户应用会先排除推荐区，再检查回执中的历史、失败和外部钱包标记。标题下独立的“查看订单详情”属于跳转操作。单独的“已支付”状态和金额仍需付款方式、明确实付标签或结果按钮佐证，避免抓取历史列表。

有唯一明确的正实付金额时，依次使用商户标签、商品标签和靠近标题或金额的可用文本。缺少可信名称的消费用 `SourceType.fallbackMerchant()` 返回的平台名。多个明确商户互相冲突、金额冲突、零元和历史页仍会跳过。相邻帧从平台名变为真实商户时，去抖器会避免重复出单。

钱包默认名与同平台官方账单的人民币支出金额相同、原始时间相差不超过 120 秒、卡尾号无冲突且候选唯一时，可合并来源并补全商户。已有真实商户名或手动分类会保留。整份文件请一次传给 `ingestDrafts`，以便在关联前检查同批多笔同额候选，存在歧义时交给用户复核。

### 服务调度与可选诊断

多应用回跳时，让单消费者按采集顺序处理快照和定时事件。在同一帧上，`offer` 和 `offerDiagnosed` 只调用一个。启用诊断时推荐下面的入口。

```kotlin
val result = payments.offerDiagnosed(snapshot)
val frame = result.diagnostic
val stage = result.stage
val emitted = result.emitted
val deadline = payments.nextFlushAtEpochMs
```

- `CaptureStage` 有 `REJECTED`、`WAITING`、`COOLDOWN`、`EMITTED` 四种状态。`emitted` 表示去抖后应写入的草稿。收到仓储的成功结果后，才能显示入账状态。
- 每次消费事件后，按 `nextFlushAtEpochMs` 安排最早一次唤醒，值为 null 时不安排。定时器只投递事件。到期用 `payments.flushReady(System.currentTimeMillis())` 取出所有已到期的草稿，再安排下一次唤醒。`flush(now)` 兼容原调用，每次最多返回一条。不应让其他包的新帧反复推迟钱包的截止时间。
- 单独提交写库任务。取消或刷新定时器时保留已产出的写库任务。写入失败时用原草稿及指纹重试，勿靠重放屏幕树恢复。

### 单帧诊断

`com.tanghuang.silentledger.core.engine.AccessibilityParseDiagnostics` 是无状态 Kotlin 对象，使用与正式解析相同的判断。输入最多 2048 个节点、单段文本最多 4096 个字符、总文本最多 256 Ki 个字符，超限会返回诊断原因。

```kotlin
val result: ParseDiagnostic = AccessibilityParseDiagnostics.diagnose(snapshot)
val safeSummary = result.toString()
```

`draft` 是当前帧的可空草稿。独立诊断不会推进去抖状态，请勿把 `diagnostic.draft` 直接入库。默认 `toString()` 只含是否命中和节点数。单帧命中不代表去抖或落库成功。只在用户开启诊断后临时使用，关闭后清空。可复制的摘要仅含固定中文 `reason`、白名单标题 `extractedHeading` 和 `nodeCount`。草稿、`extractedAmountFen` 和 `extractedMerchant` 含个人数据，勿放入复制文本、日志或文件。无障碍快照不应持久化。

## 隔离与恢复

- `observeActiveEntries()` 排除隔离项，`observeIgnoredEntries()` 仅返回未删除的隔离项。用 `IngestOutcome.Inserted.ignored` 区分新增有效记录和新增隔离记录，分别计数。零元小票默认隔离，保留单号与指纹，跳过模糊复核。即使手动恢复零元记录，也不参与统计和商户排行。正金额的“不计收支”按转账处理。
- `observeIgnoreRules()` 的首项为默认启用的 `IgnoreRule.zero`。用 `saveIgnoreRule(IgnoreRule.zero.copy(enabled = false))` 关闭全局零元隔离，`deleteIgnoreRule(IgnoreRule.ZERO_ID)` 也会关闭。关闭后仍检查自定义规则，未命中时按原方向入账。规则只影响后续入账。
- 自定义规则使用独立 id。示例为 `saveIgnoreRule(IgnoreRule(id, "示例水站", paymentChannelContains = "通用小票", onlyZeroAmount = true))`。商户关键词必填，付款方式可选，条件同时匹配。设为 `onlyZeroAmount = false` 时正金额也会隔离。用 `deleteIgnoreRule(id)` 删除自定义规则。
- 展示 `LedgerEntry.ignoreReason`。恢复时建议调用 `restoreIgnoredEntry(entry.id, entry.originalType ?: EntryType.EXPENSE)`，可手选其他有效方向，省略第二参数默认支出。原位恢复会清除原因、重新分类并尝试关联退款，保留来源、汇率及原交易方向以防重复导入。

## 核对、规则、预算

- `observeActiveEntries()` 返回有效账单，`observeSourcesForEntry(id)` 返回原始来源、平台交易号和支付方式。订阅 `observePendingDuplicates()`，按 existingEntryId 从有效账单取出原单，与 incomingDraft 并排展示，reasons 为中文命中理由。只在明确选择后调用 `mergeDuplicate(id)` 或 `keepBothDuplicate(id)`。`deferDuplicate(id)` 保持待核对。未决草稿不进入统计。软删前需处理该笔待核对记录。多个待核对项指向同一原单时，仓储会复查同平台交易号。遇到不同单号会拒绝合并并保留待核对项，可选择两笔都保留。
- 交易号按支付平台区分。退款与消费可复用原单号。优先按原交易号关联退款，其次用唯一且同商户、同平台的商户单号。多笔退款合计不能超过原币实付。缺少可靠关联的退款仍按到账日显示，允许手动 `linkRefundToExpense(refundId, purchaseId)`。已关联的退款跟随原消费分类，需编辑原消费。批量导入会等全部来源写入后判断商户单号是否唯一。
- `DefaultCategories.all` 提供默认分类、图标和颜色。只改分类调用 `updateEntryCategory(id, categoryId)`。若要预览“以后也这样记”，用 `DefaultCategoryRuleEngine().fromEntry(entry.copy(categoryId = categoryId))` 构造草案，`previewRule(rule)` 按账单计数。确认后使用 `saveCategoryRule(rule)`。也可直接传 `updateEntryCategory` 的第三个参数一次完成改分类和生成规则，两个入口择一使用。同一匹配方式及商户的快捷规则再次生成时使用同一 ID，旧版 UUID 规则仍保留。缺少商户的“支付宝消费”等平台名不允许一键生成规则，此时请只改当前分类。
- `observeCategoryRules()`、`deleteCategoryRule(id)`、`applyRuleToHistory(rule)` 供管理页使用。优先级数字越大越优先，同级按 id 排序。时段端点与金额上下限都包含在内，支持跨午夜。时间默认 UTC+8。正则采用 RE2/J，保存时捕获 IllegalArgumentException 提示用户，不支持反向引用、环视。保存不自动修改历史。
- 月预算用 `setMonthlyBudget(year, month, amountCnyFen)`，传 null 清除。`observeMonthlyBudget(year, month)` 返回可空金额。固定项使用 `saveFixedExpense(item)`、`deleteFixedExpense(id)` 和 `observeFixedExpenses()`。每笔实付最多解除一项预留，金额需完全相同。有商户关键词时优先按关键词匹配，否则要求分类一致。完全退款后恢复预留。月度收付和全部启用固定项会在写入事务内检查整数范围，无法安全汇总时回滚整次写入。
- 用 `LedgerAnalyticsEngine().monthly(entries, year, month, budget, fixed, pendingDuplicateCount = pending.size)` 计算看板。传全量有效账单，包含其他月份的退款。netExpenseCnyFen、dailyPoints 和 categoryBreakdowns 按购买日扣除已关联退款，appliedRefundCnyFen 为本月消费被抵扣的金额。外币退款按累计原币退款占原币实付的比例冲回原单人民币成本，一次四舍五入至分。refundedCnyFen 按实际回款月和实结人民币金额计算，因此汇率变化时两者可能不同。cashInflowCnyFen 含收入与退款，cashOutflowCnyFen 为原始支出，均不计内部转账。未关联退款只影响现金流。safeBudget 为 null 表示没有设置预算。剩余天数含今日，超支日均向下取整至分，过去月份日均可用显示 0。

## 备份与验证

`RoomLedgerRepository.create(context)` 自动注册 `SilentLedgerDatabase.MIGRATION_1_2`，自建 Room 实例时需显式注册。v1 升级保留原表和记录，新增两个可空字段及隔离规则表。

`exportBackupJson()` 返回 v2 本地明文 JSON，包含来源、软删记录、隔离记录和规则、预算、全部复核状态与保留指纹。只写入用户选择的文件，勿写日志或上传。用户明确确认替换后再调用 `importBackupJson(json)`。它校验版本、来源、金额和关联关系，再在同一事务内替换数据，返回恢复的有效账单数（不含隔离和软删）。v1 备份仍能恢复，隔离规则回到默认配置。请使用原始导出的 JSON，缺失删除标记、复核关联不完整或金额与冻结汇率矛盾的备份会被拒绝。单笔草稿和规则备注最多 16,384 个字符，合并备注最多 65,536 个字符。恢复时另行检查待核对草稿的单号字段、备注和列表大小，以免超长记录写入后无法读取。格式校验无法证明文件来源或防止人为篡改。不要在主线程读取大文件。

```powershell
.\gradlew.bat :core:model:test :core:engine:test :core:database:testDebugUnitTest :app:assembleDebug
```

整包构建需要界面层支持新增的三种 SourceType。数据库测试使用 Robolectric API 34、内存 Room 以及按 v1 导出 schema 创建的磁盘数据库。测试短信、页面和账单均为脱敏构造样例。真机需另行验证 vivo 后台运行、各版本支付页的无障碍可见字段、原始导出文件及实际发卡行的短信变体。
