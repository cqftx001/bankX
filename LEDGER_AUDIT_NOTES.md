# BankX 复式记账 + 审计日志 / Double-Entry Ledger & Audit Log

> 面试讲解用。代码在 `ledger/`、`audit/`、`common/audit/`。测试：`LedgerIntegrationTest`、`LedgerAtomicityIntegrationTest`、`AuditLogIntegrationTest`、`CsvCellTest`。

---

## 1. 复式记账 / Double-entry ledger

### 1.1 为什么需要 / Why

改动前，资金只体现在 `Account.balance` 这一个可变数字上。一旦它因为 bug 或手工改库被改错，系统里没有任何东西能证明"它本来应该是多少"。

复式记账引入一张**只追加**的分录表 `ledger_entries`：每笔交易至少写一借一贷两条分录，且借贷相等。从此：
- **余额是快照，分录是事实**。余额随时可以由分录重新算出来。
- 对账任务每晚校验两者是否一致，不一致就报警。

*Before, money lived only in one mutable number, `Account.balance`. If it ever drifted, nothing could prove what it should be. The append-only ledger is the source of truth; the balance is a cached projection that reconciliation checks every night.*

### 1.2 记账规则 / Posting rules

从银行视角看，客户存款账户是**负债**（银行欠客户的钱），所以是贷方余额：`余额 = 贷方合计 − 借方合计`。另一边用 `CASH_CLEARING`（银行现金/清算科目）表示"钱进出银行"。

| 交易 | 借 Debit | 贷 Credit |
|---|---|---|
| 存款 Deposit | CASH_CLEARING | 客户账户 |
| 取款 Withdraw | 客户账户 | CASH_CLEARING |
| 转账 Transfer | 转出客户 | 转入客户 |
| 冲正 Reversal | 原交易的贷方 | 原交易的借方（镜像分录） |

实现上只有**一条规则**（`LedgerService.record`）：`from` 有客户账户就借记它，否则借记现金；`to` 有客户账户就贷记它，否则贷记现金。冲正交易本身就是按 from/to 对调构建的，所以自然生成镜像分录，**不改原分录**。

*One rule covers everything: debit `from` (or cash), credit `to` (or cash). A reversal is built with swapped from/to, so it posts mirror entries; original rows are never edited.*

### 1.3 关键设计点 / Key design points

- **同一个数据库事务**：`LedgerService.record` 标注 `@Transactional(propagation = MANDATORY)`，必须在调用方事务内执行。余额更新、交易流水、分录三者同生共死。`LedgerAtomicityIntegrationTest` 注入一个写分录时抛异常的 spy，验证余额和流水都回滚了。
  *MANDATORY propagation forces the ledger write into the caller's transaction; the atomicity test proves a ledger failure rolls back the balance and the transaction row.*
- **只追加 Append-only**：实体加了 Hibernate `@Immutable`，所有列都是 `updatable = false`，也不提供删除接口。错账一律用冲正分录更正，这是会计的基本原则。
- **借贷平衡断言**：写入前 `assertBalanced` 检查借方合计 = 贷方合计，不平就抛异常回滚。
- **金额用 `BigDecimal` + `numeric(19,4)`**，绝不用 double。

### 1.4 对账 / Reconciliation

`LedgerReconciliationService.reconcile()` 检查三件事：
1. 每个账户：`balance == 贷方合计 − 借方合计`（一条 `LEFT JOIN ... GROUP BY ... HAVING` 查询）
2. 每笔交易：借方合计 == 贷方合计
3. 没有任何交易缺少分录

- 每晚 2 点定时执行（`bankx.ledger.reconciliation-cron`），管理员也可以通过 `GET /api/v1/admin/ledger/reconciliation` 立即触发。
- **多实例只跑一次**：定时任务先 `tryLock()` 抢 Redis 锁 `lock:job:ledger-reconciliation`，抢不到就跳过（ShedLock 的思路）。Redis 挂了就直接执行，因为这是只读任务，跑两次也无害。
- `LedgerIntegrationTest.reconciliation_detectsDrift` 绕过分录直接改余额，验证对账能把它抓出来。

> ⚠️ 已有数据：上线前已存在的交易没有分录，会出现在"缺少分录"列表里。真实迁移时需要写一个回填脚本，为历史交易补分录，或者给每个账户写一笔期初余额分录。
> *Pre-existing transactions have no entries; a real rollout needs a backfill or an opening-balance entry per account.*

### 1.5 面试问答 / Q&A

**Q：有了 balance 字段，为什么还要分录？ / Why keep entries if you already store the balance?**
中：balance 是读取快的派生值，分录是不可篡改的事实来源。有了分录才能审计"钱是怎么变成这个数的"，也能用对账发现 balance 被改错。
EN: The balance is a fast derived value; entries are the immutable source of truth. They explain how the balance got there, and reconciliation catches drift.

**Q：为什么不每次都从分录实时算余额？ / Why not always compute the balance from entries?**
中：账户分录越来越多，实时求和越来越慢，而且扣款前的余额检查需要加锁的、确定的值。所以采用"余额快照 + 分录 + 定期对账"。分录量大了以后，还可以加日终余额快照表，只对快照之后的分录求和。
EN: Summing a growing table on every debit gets slow, and the overdraft check needs a single lockable value. So: balance snapshot + entries + reconciliation; at scale, add daily balance snapshots and sum only newer entries.

**Q：冲正为什么不直接删除或修改原分录？ / Why not delete or edit the original entries on reversal?**
中：会计和监管要求账目只追加。改原记录会丢失"曾经发生过这笔交易"的事实，审计时说不清。冲正是一笔新的、方向相反的交易。
EN: Ledgers are append-only for audit and regulatory reasons. Editing would erase the fact that the transaction happened; a reversal is a new, opposite posting.

**Q：分录写失败了怎么办？ / What if writing the entries fails?**
中：分录和余额在同一个数据库事务里，写失败整个事务回滚，用户收到错误，余额不变。有专门的测试验证这一点。
EN: Same DB transaction, so the whole operation rolls back and the balance is untouched; a test proves it.

---

## 2. 审计日志 / Audit log

### 2.1 为什么需要 / Why

银行系统必须能回答"谁、在什么时候、从哪里、对什么、做了什么、成功没有"。`AUDIT_LOG:READ/EXPORT` 这两个权限早就种进了数据库，但之前没有对应的实现。

### 2.2 设计 / Design

- **声明式注解**：在 Controller 方法上加 `@Audited(action, resourceType, resourceId, detail)`，由 `AuditAspect` 统一记录。resourceId 和 detail 是 SpEL 表达式，可以引用参数（`#userId`、`#body.reason`）和返回值（`#result`）。
- **覆盖范围**：登录、存款/取款/转账、冲正、冻结/解冻用户、分配角色、冻结/解冻/关闭账户、对账、导出审计日志（"谁看了审计日志"本身也要记）。
- **成功和失败都记**：切面放在 Controller 层，位于业务事务之外。成功在事务提交后记录；失败时业务事务回滚，但审计写入用 `REQUIRES_NEW` 独立提交，所以失败记录不会丢。测试用"余额不足取款"验证了失败记录带有错误码 `2003`。
  *The aspect sits on controllers, outside the business transaction. Successes are recorded after commit; failures still land because the audit write uses REQUIRES_NEW.*
- **不泄露敏感信息**：从不整体序列化入参，只记录 SpEL 显式选取的字段。测试验证了登录审计里不会出现密码。
- **不可篡改**：实体加 `@Immutable`，列都是 `updatable = false`，不提供删除接口。生产环境还应在数据库层面收回应用账号对这张表的 `UPDATE/DELETE` 权限。
- **查询和导出**：`GET /api/v1/admin/audit-logs` 支持按操作人、动作、资源、成功与否、时间范围过滤并分页（`AUDIT_LOG:READ`）；`GET /export` 导出 CSV，最多 1 万行（`AUDIT_LOG:EXPORT`）。
- **防 CSV 注入**：以 `= + - @` 开头的单元格前面加单引号，防止审计员用 Excel 打开时被当成公式执行（例如有人把冻结原因写成 `=HYPERLINK(...)`）。

### 2.3 取舍 / Trade-offs

| 选择 | 理由 | 代价 / 替代方案 |
|---|---|---|
| 审计写入失败时**不影响**业务响应（fail-open，只记 error 日志） | 钱已经转了，返回错误会让客户端重试 | 更严格的做法是在业务事务内写审计（fail-closed）：审计写不进去，业务就回滚 |
| 同步写数据库 | 简单、强一致，查询方便 | 量大时改为异步：写入 Outbox 或消息队列，再落到 ES 或数仓 |
| AOP 注解而不是在每个 service 里手写 | 业务代码零侵入，不会漏记 | 注解要加在对的地方：内部自调用不会经过代理 |
| 被限流拒绝的请求不记审计 | 它们在拦截器阶段就被拒绝，没有进入 Controller | 需要的话可以在拦截器里单独记一笔 |

### 2.4 面试问答 / Q&A

**Q：业务失败回滚了，审计记录怎么还在？ / How does a failure get recorded if the business transaction rolls back?**
中：审计切面在 Controller 层，业务事务之外；写审计的方法用 `REQUIRES_NEW` 开新事务，单独提交，不受业务回滚影响。
EN: The aspect runs outside the business transaction, and the audit write uses REQUIRES_NEW, so it commits on its own.

**Q：`REQUIRES_NEW` 有什么坑？ / Pitfalls of REQUIRES_NEW?**
中：它会挂起外层事务，额外占用一个数据库连接。如果在已持有连接的事务里大量使用，连接池可能被耗尽。这里切面在事务外调用，只占一个连接。另外，同类内部方法自调用不会经过代理，`REQUIRES_NEW` 会失效。
EN: It suspends the outer transaction and takes a second connection, which can exhaust the pool; and self-invocation bypasses the proxy so the propagation is ignored.

**Q：怎么保证审计日志不被篡改？ / How do you keep the audit log tamper-proof?**
中：应用层用 `@Immutable` 并且不提供修改和删除接口；数据库层收回 `UPDATE/DELETE` 权限。更进一步，可以给每行加上前一行的哈希形成哈希链，或者把日志写进 WORM 存储（一次写入、多次读取，例如 S3 Object Lock）。
EN: @Immutable and no update/delete API; revoke UPDATE/DELETE at the DB; further, hash-chain the rows or ship them to WORM storage such as S3 Object Lock.

**Q：审计日志和普通应用日志有什么区别？ / Audit log vs application log?**
中：应用日志给开发者排查问题，可以采样、可以轮转删除；审计日志是合规证据，结构化、必须完整保存、要能按人和资源查询，而且有保存年限要求。
EN: App logs are for debugging and can be sampled or rotated; audit logs are structured compliance evidence that must be complete, queryable, and retained.
