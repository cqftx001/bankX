# BankX × Redis 设计笔记 / Redis Design Notes

> 用途：面试时讲清楚 BankX 里 Redis 用在哪、为什么这样设计、踩过/考虑过哪些坑。
> Purpose: explain where BankX uses Redis, why it is designed this way, and which pitfalls were considered.
>
> 状态 Status：§1 是改动前的审计；§2、§3 **已实现**（branch `feat/redis`），§4 缓存只做设计讲解、未落地。
>
> 代码地图 Code map：
> - 分布式锁 Lock：`common/lock/AccountLockExecutor.java`、`transaction/service/impl/AccountLockingTransactionService.java`、`common/config/RedissonConfig.java`
> - 限流 Rate limit：`resources/scripts/sliding_window_rate_limit.lua`、`common/ratelimit/*`、`security/service/impl/LoginAttemptService.java`、`common/config/WebMvcConfig.java`

---

## 0. 一句话版本 / Elevator pitch

**中文：** BankX 的资金正确性由数据库兜底（`@Version` 乐观锁 + 幂等键唯一约束），Redis 只做"前置挡板"：用分布式锁把同一账户的并发扣款串行化，减少乐观锁冲突重试；用 Lua 原子限流防暴力登录和高频转账。Redis 挂了或锁失效，最坏结果是"多重试几次"，而不是"钱算错"。

**English:** In BankX, money correctness is guaranteed by the database (`@Version` optimistic locking + a unique constraint on the idempotency key). Redis is a front-line guard: a per-account distributed lock serializes concurrent debits to cut down optimistic-lock retries, and an atomic Lua rate limiter blocks brute-force logins and high-frequency transfers. If Redis fails or a lock expires, the worst case is extra retries, never a wrong balance.

> 这句话是整份笔记的核心 —— 面试官追问任何 Redis 故障场景，都回到"DB 是最后一道防线"。
> This is the core idea: whatever Redis failure the interviewer asks about, the answer comes back to "the DB is the last line of defense."

---

## 1. 改动前审计 / Audit before this change

| 能力 Capability | 现状 Status | 位置 Where |
|---|---|---|
| 缓存 Caching | ❌ 没有。无 `@EnableCaching` / `@Cacheable`，Redis 只当 KV 用 | — |
| 分布式锁 Distributed lock | ❌ 没有。并发靠 JPA `@Version` 乐观锁 + `@Retryable(maxAttempts=3)` | `common/base/VersionedEntity.java:12`, `TransactionServiceImpl.java:86/123/164` |
| 幂等 Idempotency | ✅ 有，且是 DB 级：`idempotency_key` 唯一约束 + 先查后写 + 冲突后重试返回赢家结果 | `transaction/entity/Transaction.java:25`, `TransactionServiceImpl.java:441` |
| 限流 Rate limiting | ⚠️ 仅邮件验证码 5 分钟重发限制，且是 `hasKey` + `set` 两步，非原子 | `AuthServiceImpl.java:204-235`, `UserProfileServiceImpl.java:139-166` |

Redis 现有用途 / Existing Redis usage：`token:{userId}`（登录态）、`blacklist:{token}`（登出黑名单，`JwtAuthenticationFilter.java:48`）、`email:code*` / `email:limit*`（验证码与重发限制）。

### 审计中发现的小问题 / Small issues found（✅ = 本分支已修）

1. ✅ **限流非原子 Non-atomic limiter**：`hasKey` 再 `set`，两个并发请求可以同时通过检查，各发一封邮件。应改为一条 `SET key 1 NX EX 300`，返回 false 即拒绝。
   *Check-then-set lets two concurrent requests both pass; use a single `SET NX EX`.*
2. ✅ **登录无限流 No login throttling**：`/api/v1/auth/login` 可以被无限次撞库/暴力破解。银行场景这是合规级问题。
   *Unlimited password attempts — a compliance-level gap for a bank.*
3. ✅ **Key 前缀缺冒号**：`email:code` / `email:limit` 后面直接拼邮箱，变成 `email:codea@b.com`，和 `email:change:` 风格不一致。
4. ✅ **验证码写进日志**：`AuthServiceImpl` 里 `log.info("... code={}", code)`，生产环境属于敏感信息泄露。
5. ✅ **未使用的常量**：`REDIS_FROZEN_USER_PREFIX` 定义了但没用 —— 冻结用户的 token 在过期前仍然有效。
6. ⏳ **幂等键未校验请求体**：同一个 key 换一个金额再发，会静默返回旧结果。Stripe 的做法是返回 422。可以存请求指纹（hash of amount/from/to）做比对。
   *Same key + different payload silently returns the old result; Stripe returns 422 instead.*

---

## 2. 方案 A：账户级分布式锁 / Per-account distributed lock

### 2.1 为什么需要（已经有乐观锁了）/ Why, given optimistic locking already exists

- 乐观锁适合**低冲突**。热点账户（工资代发、商户收款账户）同时被几十个请求扣款时，`@Retryable(maxAttempts=3)` 很快耗尽，用户看到 409，体验差。
  *Optimistic locking suits low contention. On a hot account, 3 retries run out fast and users see 409s.*
- 分布式锁把同一账户的写操作**排队**，从"失败重试"变成"等待执行"；而 `@Version` 仍保留，作为锁失效时的最后防线。
  *The lock turns "fail and retry" into "wait your turn"; `@Version` stays as the safety net.*
- 为什么不用 DB 悲观锁 `SELECT ... FOR UPDATE`？它也可行，而且更简单。面试时要能说清取舍：悲观锁占用 DB 连接等待，高并发下连接池先被打满；Redis 锁把排队放在 DB 之外。**两者都是合理答案，关键是讲出 trade-off。**
  *`SELECT FOR UPDATE` also works and is simpler; it holds DB connections while waiting. Redis keeps the queue outside the DB. Either is defensible — state the trade-off.*

### 2.2 设计 / Design

```
Controller → TransactionService (@Primary = AccountLockingTransactionService, 装饰器 decorator)
  └─ AccountLockExecutor.executeWithAccountLocks([fromId, toId], () -> TransactionServiceImpl.transfer(...))
        1. 账户 ID 去重 + 排序（防死锁 / sorted to avoid deadlock）
        2. Redisson MultiLock: lock:account:{id}，waitTime=3s，leaseTime 不设（启用 watchdog）
        3. 调用 @Retryable + @Transactional 方法 → 事务提交（重试也全部发生在锁内）
        4. finally 释放锁；若锁已丢失只记 warn（@Version 已兜底）
```

为什么用**装饰器**而不是在 Controller 里加锁？所有调用 `TransactionService` 的地方（包括测试）自动拿到加锁版本，且天然保证锁在事务代理外层。
*Why a decorator: every caller, including tests, gets the locked version, and the lock is guaranteed to sit outside the transactional proxy.*

关键点 Key points：

- **锁必须包在事务外面 Lock must wrap the transaction**。如果在 `@Transactional` 方法内部加锁、方法结束时解锁，此时事务还没提交，下一个线程拿到锁后读到的是旧余额。所以锁放在一个单独的 bean 里，调用顺序：加锁 → 开事务 → 提交 → 解锁。
  *If you unlock inside the transactional method, the commit hasn't happened yet and the next holder reads a stale balance.*
- **多账户按序加锁 Ordered multi-lock**：转账同时锁 from/to，按 UUID 排序，与现有代码 `TransactionServiceImpl.java:174` 的思路一致。
- **幂等检查放锁内 Idempotency check inside the lock**：拿锁后再查 `idempotency_key`，同 key 的重复请求会排队，然后直接返回第一次的结果。
- **拿不到锁 Lock timeout**：等待 3 秒（`bankx.lock.wait-ms`）仍拿不到，返回 `409 ACCOUNT_BUSY`，而不是无限等待。
- **Redis 挂了 Redis down**：fail-open，直接执行业务，靠 `@Version` 保证正确性，并打 warn 日志。不能因为一个"效率锁"让全行停止转账。
- **实现选型 Implementation choice**：Redisson 4.3.0 **核心包**，手动构建 `RedissonClient`（复用 `spring.data.redis.*`），没用 `redisson-spring-boot-starter`，避开与 Spring Boot 4 的兼容风险；开启 `lazyInitialization`，Redis 不在时应用照样能启动。
  面试追问"Redisson 底层怎么实现"时可讲手写原理：`SET lock:account:{id} {uuid} NX PX 30000` 加锁 + Lua 校验 value 再删除 + 定时续期；Redisson 实际用 Hash 结构 `{clientId:threadId → 重入次数}` 实现可重入。

### 2.3 锁的坑 / Lock pitfalls

| 坑 Pitfall | 后果 Consequence | 对策 Mitigation |
|---|---|---|
| 加锁和设过期分两步（`SETNX` 后 `EXPIRE`） | 中间宕机 → 死锁，key 永不过期 | 一条命令 `SET NX PX` |
| 释放了别人的锁 | A 的锁过期，B 拿到；A 执行完 `DEL` 把 B 的锁删了 | value 存唯一 token，Lua 脚本 `if get==token then del` 原子校验 |
| **锁过期但业务没跑完 Lock expires mid-work** | 两个线程同时改余额 | ① Redisson watchdog：默认 30s 租期，每 10s 续期，进程死了就不再续；② `@Version` 兜底，第二个提交会失败回滚 |
| 长 GC / 网络分区 Long GC pause | 持锁方"以为"自己还持有锁 | 锁本身无法彻底解决，需要 **fencing token**（单调递增号，存储层拒绝旧号）。BankX 中 `@Version` 就扮演了 fencing token 的角色 ✨ |
| 不可重入 | 同线程嵌套调用自己把自己锁死 | Redisson RLock 用 hash 记录线程 + 重入次数 |

> **面试亮点 Interview highlight：** "Martin Kleppmann 批评 Redlock 时说，分布式锁必须配 fencing token 才安全。我们的 JPA `@Version` 就是天然的 fencing token —— 锁失效时，旧持有者的 `UPDATE ... WHERE version = ?` 会影响 0 行而失败。"
> *"Kleppmann argued a distributed lock is only safe with a fencing token. Our JPA `@Version` is exactly that: a stale holder's `UPDATE ... WHERE version = ?` matches 0 rows and fails."*

### 2.4 主从切换 / Master-replica failover

- **问题 Problem**：Redis 主从复制是异步的。客户端在 master 上加锁成功 → master 还没同步给 replica 就宕机 → Sentinel 把 replica 提升为新 master → 新 master 上没有这把锁 → 另一个客户端也能加锁成功。**同时两个持有者。**
  *Replication is async: lock written to master, master dies before replicating, replica promoted, second client acquires the same lock.*
- **Redlock**：向 N（通常 5）个**独立** master 加锁，过半成功且耗时小于租期才算成功。能缓解故障切换问题，但依赖时钟、运维成本高，且 Kleppmann 认为它在 GC 停顿/时钟漂移下仍不安全。Redisson 已将 `RedLock` 标为 deprecated。
  *Redlock locks a majority of N independent masters. It mitigates failover but depends on timing assumptions; Redisson has deprecated it.*
- **BankX 的取舍 Our choice**：单 Redis（或 Sentinel）+ `@Version` 兜底。理由：锁在这里是**性能优化**（减少冲突），不是**正确性保证**；正确性由 DB 负责。如果业务要求锁本身强一致，应该换 ZooKeeper / etcd（CP 系统）或直接用 DB 悲观锁。
  *Here the lock is an efficiency optimization, not a correctness guarantee. If the lock itself must be strongly consistent, use ZooKeeper/etcd (CP) or DB row locks.*

> 背诵句 Memorize：**"Efficiency lock vs. correctness lock"** —— 先说清楚你的锁属于哪一种，再谈要不要 Redlock。

---

## 3. 方案 B：Redis 原子限流 / Atomic rate limiting

### 3.1 为什么 / Why

- 登录暴力破解、撞库：银行合规（如 PCI-DSS、FFIEC 指引）要求限制失败登录次数。
- 转账高频调用：盗号后批量转出、脚本刷接口；限流是反欺诈的第一层。
- 修复现有验证码限流的竞态问题。

### 3.2 设计 / Design（已实现 implemented）

| 场景 | 维度 | 规则 | 位置 |
|---|---|---|---|
| 登录失败 Login failures | email | 15 分钟内失败 5 次 → 拒绝直到窗口滑出；成功登录清零 | `LoginAttemptService` |
| 登录请求 Login requests | IP | 每分钟 20 次 | `AuthController#login` |
| 发验证码 Send code | IP | 每小时 5 次（另有每邮箱 5 分钟 1 次的 `SET NX`） | `AuthController#sendCode` |
| 存款/取款/转账 Money movement | userId | 三个接口**共享**每分钟 10 次 | `SelfTransactionController` |

- **登录只统计失败次数**：正常用户不会被误伤；不存在的邮箱同样计数，响应一致，避免用户枚举。
  *Only failures count; unknown emails are counted too, so lockout doesn't reveal which emails exist.*
- **算法 Algorithm**：滑动窗口，ZSET + 一个 **Lua 脚本**（`ZREMRANGEBYSCORE` 清旧 → `ZCARD` → 条件 `ZADD` → `PEXPIRE`）。脚本有三种模式：`acquire`（未超限才计数，用于接口限流）、`peek`（只查不计，用于登录前检查）、`record`（必计数，用于记录失败）。
- **时间取 Redis 服务器时间**：脚本内用 `redis.call('TIME')`，多台应用服务器时钟不一致也不影响窗口。
  *Uses Redis server time inside the script, so app-server clock skew doesn't matter.*
- **落地方式 Wiring**：自定义注解 `@RateLimit(name, scope, limit, windowSeconds)` + `HandlerInterceptor`（而不是 AOP：不需要额外引入 aspectj，且拦截器在 Security 过滤器之后执行，能拿到当前用户）。超限返回 `429 Too Many Requests` + `Retry-After` 头（秒）。

### 3.3 算法对比（面试常问）/ Algorithm comparison

| 算法 | 原理 | 优点 | 缺点 |
|---|---|---|---|
| 固定窗口 Fixed window | `INCR` + `EXPIRE` | 最简单，O(1) | 窗口边界突刺：59s 和 61s 各打满 = 2 倍流量 |
| 滑动窗口 Sliding window | ZSET 存时间戳 | 精确，无边界突刺 | 内存 O(limit)，每次多条命令（用 Lua 合并） |
| 令牌桶 Token bucket | 按速率补充令牌 | 允许短时突发，平滑 | 实现稍复杂；Guava/Bucket4j 有现成 |
| 漏桶 Leaky bucket | 恒定速率流出 | 输出最平滑 | 不允许突发 |

**选择理由 Why sliding window**：转账/登录的阈值都很低（5、10 次），ZSET 内存可以忽略；而银行场景最怕边界突刺被利用。

### 3.4 限流的坑 / Pitfalls

- **非原子 Non-atomic**：读-判断-写分开会被并发穿透 → 一律 Lua 或 `SET NX`。
- **Redis 不可用时 Fail-open vs fail-closed**：登录限流 Redis 挂了怎么办？fail-open（放行）保可用性，fail-closed（拒绝）保安全。BankX 选择：**登录 fail-open + 告警**（否则 Redis 故障 = 全站无法登录），**转账 fail-open**，因为资金安全仍由 DB 保证。
- **IP 维度的坑**：NAT/公司出口导致很多用户共享 IP，所以登录 IP 阈值放宽到 20/min，真正的防线是按 email 的失败计数。代码用 `request.getRemoteAddr()`，部署在负载均衡后面时要配 `server.forward-headers-strategy=framework`，只信任可信代理的 `X-Forwarded-For`；直接读该 header 会被伪造。
- **用户枚举 User enumeration**：锁定提示不要暴露"该邮箱存在"。

---

## 3.5 附：JWT 即时吊销 / Instant JWT revocation

**问题 Problem**：JWT 是无状态的。管理员冻结用户或修改角色后，用户手里的旧 token 在过期前（1 小时）仍然有效，而且旧角色就写在 token 的 claims 里。
*JWTs are stateless: after a freeze or role change, the old token keeps working, with the old roles baked into its claims, until it expires.*

**做法 Approach**：每个用户存一个时间戳 `auth:revoked-before:{userId}`（TTL = JWT 有效期），`JwtAuthenticationFilter` 拒绝 `iat` 早于它的 token。冻结或改角色时，**在事务提交后**写入这个时间戳（`TransactionSynchronization.afterCommit`），这样回滚的操作不会把人踢下线。
*Store one timestamp per user; the filter rejects tokens issued before it. Written after the DB commit, so a rolled-back change never logs anyone out.*

**取舍 Trade-offs**
- 和"每个 token 拉黑"相比：吊销一个用户的所有设备只需要写一个 key，不用记录他签发过哪些 token。
- 代价：每个请求多一次 Redis `GET`（O(1)，亚毫秒级）。纯无状态 JWT 做不到即时吊销，这是必须付的成本。另一种做法是缩短 access token 有效期并配合 refresh token。
- `iat` 只精确到秒，所以吊销时间**向上取整**到下一秒：吊销那一秒内新签发的 token 也会被拒（用户隔一秒重新登录即可），宁可误伤，也不放过吊销前签发的 token。

代码 Code：`security/service/TokenRevocationService.java`、`security/filter/JwtAuthenticationFilter.java`、`user/service/impl/AdminUserServiceImpl.java`

## 4. 缓存：为什么暂时不缓存余额 / Caching: why balances are not cached

银行系统里**余额绝不能读缓存后做扣款判断**，强一致要求下缓存收益很低。适合缓存的是读多写少的数据：用户资料、角色权限、账户列表（不含余额）、汇率。下面三大问题以"缓存账户详情 `account:{id}`"为例讲解，面试必问。

*Never make a debit decision from a cached balance. Cache read-heavy, rarely-changing data instead: profiles, permissions, account lists (without balance), FX rates.*

### 4.1 更新策略 / Cache-aside

- 读：先查缓存 → miss 查 DB → 回填。写：**先更新 DB，再删除缓存**（不是更新缓存）。
- 为什么删而不是更新：并发写时"更新缓存"的顺序可能与 DB 不一致；删除只会多一次 miss。
- 仍存在的窗口：读线程 miss 后读到旧值，在写线程删缓存之后才回填 → 脏数据。对策：**延迟双删**或订阅 binlog（Canal / Debezium）异步删，再加 TTL 兜底。

### 4.2 缓存穿透 / Cache penetration

- **是什么**：查询**根本不存在**的 key（如随机 UUID 的账户），缓存永远 miss，每次打到 DB。常见于恶意扫描。
  *Requests for keys that don't exist anywhere bypass the cache every time.*
- **对策**：① 缓存空值 `account:{id} = NULL`，短 TTL（如 60s）；② 布隆过滤器（Redisson `RBloomFilter`）预存所有合法账户 ID，不在过滤器里直接拒绝；③ 参数校验 + 限流。

### 4.3 缓存击穿 / Cache breakdown (hot key expiry)

- **是什么**：**一个热点 key** 过期瞬间，大量并发同时 miss，一起打 DB。
  *A single hot key expires and a burst of concurrent misses all hit the DB.*
- **对策**：① 互斥重建：只让拿到 `SET NX` 锁的线程查 DB 回填，其他线程短暂等待后重读缓存；② 逻辑过期：value 里存过期时间，物理上不过期，发现逻辑过期时异步重建、先返回旧值；③ 热点 key 永不过期 + 主动刷新。

### 4.4 缓存雪崩 / Cache avalanche

- **是什么**：**大量 key 同时过期**，或 Redis 整体宕机，流量全部压到 DB。
  *Many keys expire at once, or Redis goes down entirely.*
- **对策**：① TTL 加随机抖动（如 30min ± 5min）；② Redis 高可用（Sentinel / Cluster）；③ 服务降级 + DB 侧限流 / 熔断（Resilience4j）；④ 多级缓存（Caffeine 本地 + Redis）。

> 记忆口诀 Mnemonic：**穿透 = 不存在；击穿 = 一个热点；雪崩 = 一大片。**
> *Penetration = doesn't exist; Breakdown = one hot key; Avalanche = many keys / whole Redis.*

---

## 5. 面试问答 / Interview Q&A

**Q1. 已经有乐观锁了，为什么还要分布式锁？ / You have optimistic locking — why add a distributed lock?**
中：乐观锁在热点账户高冲突时重试会耗尽，用户收到 409。分布式锁让请求排队，把失败变等待。乐观锁保留作为兜底，锁失效时不会算错钱。
EN: Under high contention on a hot account, optimistic retries run out and users get 409s. The lock makes requests queue instead of fail. Optimistic locking stays as the backstop, so a failed lock can't corrupt balances.

**Q2. 锁的过期时间怎么设？业务没执行完锁过期了怎么办？ / How do you size the lease, and what if it expires mid-work?**
中：不手动设 leaseTime，用 Redisson watchdog 每 10s 续期到 30s；进程挂了就停止续期，最多 30s 后自动释放。即使因 GC 停顿真的过期，第二个持有者提交时 `@Version` 会冲突，不会双花。
EN: Let the Redisson watchdog renew the 30s lease every 10s; if the process dies, renewal stops and the lock frees itself. If a GC pause still causes expiry, `@Version` rejects the stale commit, so no double spend.

**Q3. Redis 主从切换会丢锁吗？要不要用 Redlock？ / Can failover lose a lock? Should you use Redlock?**
中：会，因为复制是异步的。Redlock 能缓解但有时钟假设争议、运维成本高，Redisson 也已弃用。我们的锁是效率锁不是正确性锁，正确性由 DB 保证，所以单实例 + Sentinel 足够。如果必须强一致，用 etcd/ZooKeeper 或 DB 行锁。
EN: Yes, replication is async. Redlock mitigates it but relies on timing assumptions and is deprecated in Redisson. Our lock is for efficiency, not correctness — the DB guarantees correctness — so a single instance with Sentinel is enough. For a correctness lock, use etcd/ZooKeeper or DB row locks.

**Q4. 为什么锁要加在事务外面？ / Why must the lock wrap the transaction?**
中：如果在事务内解锁，解锁时还没提交，下一个线程拿到锁读到的是旧余额。顺序必须是 加锁 → 开事务 → 提交 → 解锁。
EN: Unlocking inside the transaction releases before commit, so the next holder reads a stale balance. The order must be lock → begin → commit → unlock.

**Q5. 幂等怎么做的？Redis 能替代 DB 唯一约束吗？ / How is idempotency done? Can Redis replace the DB unique constraint?**
中：客户端带 `Idempotency-Key`，DB 上有唯一约束；先查已有结果直接返回，并发冲突时唯一约束报错、事务回滚、重试后返回赢家的结果。Redis `SET NX` 可以做前置去重，减少 DB 压力，但不能替代唯一约束，因为 Redis 不和 DB 在同一个事务里。
EN: The client sends an `Idempotency-Key` backed by a DB unique constraint; an existing result is returned directly, and a concurrent duplicate hits the constraint, rolls back, and on retry returns the winner's result. Redis `SET NX` can dedupe early, but it can't replace the constraint because it isn't in the same transaction as the DB.

**Q6. 限流为什么用 Lua？ / Why Lua for rate limiting?**
中：Redis 单线程执行 Lua 脚本，脚本内的多条命令是原子的，避免"查-判-写"之间被并发穿透；也减少网络往返。
EN: Redis runs a Lua script atomically, so check-and-write can't interleave with other clients, and it saves round trips.

**Q7. 为什么不缓存余额？ / Why not cache balances?**
中：余额要求强一致，读缓存做扣款判断可能用到旧值；而且余额写频繁，缓存命中率不高。缓存只用于读多写少、可容忍短暂不一致的数据。
EN: Balances need strong consistency; a stale cached value could approve an overdraft. They also change often, so hit rates are poor. Cache only read-heavy data that tolerates brief staleness.

**Q8. 穿透、击穿、雪崩的区别？ / Penetration vs. breakdown vs. avalanche?**
中：穿透是查不存在的数据（空值缓存/布隆过滤器）；击穿是单个热点 key 过期（互斥重建/逻辑过期）；雪崩是大量 key 同时过期或 Redis 宕机（TTL 抖动/高可用/降级）。
EN: Penetration is querying non-existent data (cache nulls, Bloom filter); breakdown is one hot key expiring (mutex rebuild, logical expiry); avalanche is mass expiry or Redis outage (TTL jitter, HA, degradation).

---

## 6. 测试 / Tests

| 测试类 Test class | 类型 | 覆盖点 What it proves |
|---|---|---|
| `lock/AccountLockExecutorTest` | 单元 (Mockito) | 拿锁超时 → `ACCOUNT_BUSY` 且业务不执行；Redis 宕机 → fail-open 照常执行；解锁时锁已丢失 → 只记日志；业务抛异常仍会解锁；双账户按 UUID 排序加锁；同账户去重 |
| `lock/AccountLockMutualExclusionIntegrationTest` | 集成 (真实 Redis) | 20 线程抢同一账户，临界区内**最多 1 个**；不同账户互不阻塞；A→B 与 B→A 同时进行不死锁；等待超时返回 `ACCOUNT_BUSY` |
| `ratelimit/SlidingWindowRateLimiterIntegrationTest` | 集成 (真实 Redis) | 超限后返回等待时间且被拒请求不计数；窗口滑动后放行；`peek` 不计数、`record` 必计数；**50 线程并发抢 10 个名额，恰好 10 个通过**（证明 Lua 原子性） |
| `ratelimit/RateLimitEndpointIntegrationTest` | 集成 (MockMvc) | 错误密码 5 次后第 6 次即使密码正确也 429 + `Retry-After`；成功登录清零计数；**不存在的邮箱同样返回 401 并同样被锁**（防用户枚举）；每用户每分钟第 11 笔资金操作 429，其他用户不受影响 |
| `transaction/TransactionConcurrencyIntegrationTest` | 集成（原有） | 加锁后仍全部通过：余额守恒、幂等键只生效一次 |
| `benchmark/HotAccountContentionBenchmark` | 压测（默认跳过） | 见 §7 |

运行 Run（需要本地 Redis，以及 `.env` 里的环境变量）：

```bash
cd demo
mvn test        # 全量；benchmark 默认跳过
```

> 测试中顺带修复了一个问题：登录时只捕获了 `BadCredentialsException`，不存在的邮箱会走另一条异常路径。现在统一捕获 `AuthenticationException`，两种情况都返回同样的 401 并计入失败次数。

## 7. 压测数字怎么来、怎么讲 / Where the numbers come from

### 7.1 怎么跑 How to run

```bash
cd demo
mvn test -Dtest=HotAccountContentionBenchmark -Dbenchmark=true -Dbench.threads=100 -Dbench.rounds=5
# 结果打印在控制台，并写入 target/benchmark/hot-account-<时间>.md
```

- 做法：每一轮 N 个线程用 `CountDownLatch` **同一时刻**对**同一个账户**各取款 1 元（每个请求的幂等键都不同），对比 A「只用乐观锁」（直接调用 `TransactionServiceImpl`）和 B「锁 + 乐观锁」（调用 `@Primary` 装饰器）。
- 先跑一轮预热（JIT、连接池），不计入结果；每轮结束都断言 **最终余额 = 初始余额 − 成功笔数 × 1**，两种模式都不允许算错钱。
- 想要更接近生产，加上 `-Dspring.datasource.url=jdbc:postgresql://...` 等参数换成 Postgres（见类注释）。

### 7.2 参考输出 Sample output（云端 4 核 Linux + H2 + Redis 7，100 线程 × 3 轮）

| 模式 | 成功率均值 | 成功率最低 | P50 ms | P99 ms | 吞吐 ops/s | 失败 |
|---|---|---|---|---|---|---|
| A. 只用乐观锁 | 78.3% | 61.0% | 108.9 | 358.1 | 192 | 65 次乐观锁冲突 |
| B. 锁 + 乐观锁 | 100.0% | 100.0% | 233.2 | 593.7 | 209 | 无 |

> ⚠️ **这组数字只用来确认 benchmark 能跑通，不要写进简历。** 简历上的数字请用你自己机器上跑出来的结果（最好是 Postgres 版），并记下当时的环境。

### 7.3 解读 How to read it

- **成功率**：A 在热点下重试 3 次就放弃，部分请求失败；B 把并发请求排成队，全部成功。
- **延迟是代价**：B 的 P50/P99 更高，因为请求在锁上排队。这正是要讲的 trade-off：**用延迟换成功率**。热点账户上用户更在乎"别失败"，而普通账户冲突很少，锁几乎没有额外开销。
- **吞吐**：A 有大量请求在做无用功（冲突 → 回滚 → 重试），所以加锁后有效吞吐不降反升。这一点因机器而异，要以你自己跑出的结果为准。

### 7.4 面试怎么说 How to say it in an interview

**中：** "这是我本地压测的结果。环境是 ___（机器 / 数据库 / Redis 版本），JUnit 起 100 个线程同时对同一个账户扣款，跑 5 轮取平均。只用乐观锁时，因为重试上限是 3 次，成功率是 __%；加了账户级 Redis 锁以后是 100%，代价是 P99 从 __ms 升到 __ms。每一轮我都校验了余额守恒。这是单机压测，绝对值会随环境变化，有意义的是两种方案的相对差异。"

**EN:** "These are numbers from a local benchmark: ___ (machine / database / Redis version), 100 JUnit threads debiting the same account at once, averaged over 5 rounds. With optimistic locking alone, success was __% because retries are capped at 3. With the per-account Redis lock it was 100%, at the cost of P99 going from __ms to __ms. Each round also asserts that the balance is conserved. It's a single-machine benchmark, so absolute numbers depend on hardware; what matters is the relative difference."

被追问"这些请求从哪来的"：**"是压测线程模拟的并发，不是线上流量。"** 实话实说，这本来就是验证并发方案的标准做法。
*If asked where the load came from: "Simulated concurrency from benchmark threads, not production traffic." That's the standard way to validate a concurrency design.*

建议自己动手改参数（线程数 50/100/200、`maxAttempts`、`bankx.lock.wait-ms`），观察数字怎么变。例如"线程数翻倍后 A 的成功率掉到 __%，而 B 开始出现 `ACCOUNT_BUSY` 超时"，这种亲手得出的观察最能证明你真的理解这套设计。

## 8. 待办 / TODO

- [ ] 在自己机器上用 Postgres 跑 benchmark，把真实数字填进 §7.4
- [x] 冻结用户的 token 即时失效（§3.5）
- [ ] 幂等键校验请求指纹
- [x] 清理：删除测试已移除模块的 `admin/` 测试，修好 `PageTest`，`target/` 移出 git 并加 `.gitignore`
