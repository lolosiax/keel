# ORM 时间列类型（timestamp）支持需求

> 提出方：lolosia-keel-plugins
> 关联：`keel-orm`、`keel-orm-ksp`、`keel-database-api`（`Row` / `DbValue`）、MariaDB 驱动
> 状态：待实施
> 目标：keel 下一版让 ORM 能直接映射 **SQL `timestamp` / `datetime` 列**，重新发布 `mavenLocal` 后由业务插件接入

---

## 1. 背景

`keel-orm` 目前只提供一种时间映射：`OrmTypes.INSTANT`，其 `encode` 写入 **epoch 毫秒的 INT**：

```kotlin
// keel-orm/.../OrmTypes.kt
val INSTANT: OrmType<Instant> = object : OrmType<Instant> {
    override fun encode(value: Instant): DbValue = DbValue.Integer(value.toEpochMilliseconds())
    override fun decode(row: Row, index: Int): Instant { /* 接受 TIMESTAMP(微秒) 或 INT(毫秒) */ }
}
```

这套约定对应**建表用 `bigint` 存毫秒**（`keel-example-hello` 的 `hell_user.created_at bigint` 即是）。

但 lolosia-backend 的既有表结构用的是 SQL 时间类型，例如：

```sql
-- lolosia-backend/sql/media_asset.sql / oss_user_file.sql / anime_series.sql ...
`created_at` timestamp NULL DEFAULT NULL,
`updated_at` timestamp NULL DEFAULT NULL,
`taken_at`   timestamp NULL DEFAULT NULL,
```

两者的**写入**侧根本不兼容，导致这批表无法迁到 ORM。

---

## 2. 现状核对（证据）

### 2.1 写入：毫秒 INT 会被绑成 LONGLONG

MariaDB 驱动按 `KeelDbValue.type` 选绑定类型
（`keel-database-mariadb/src/nativeCpp/keel_database_mariadb.c`）：

| `DbValue` | 绑定类型 | 说明 |
| --- | --- | --- |
| `Integer` | `MYSQL_TYPE_LONGLONG` | 毫秒（1.7e12）塞进 `timestamp` 列会被当作「秒」→ 越界 / 写错 |
| `Timestamp` | `MYSQL_TYPE_DATETIME` | **这才是 `timestamp` 列需要的** |

即：写 `timestamp` 列必须绑 `DbValue.Timestamp(micros)`，而 `OrmTypes.INSTANT.encode` 给的是 `DbValue.Integer(millis)`。

### 2.2 读取：`timestamp` 列读回来是 `DbValue.Timestamp`

`column_type()` 把 `MYSQL_TYPE_DATE/DATETIME/TIMESTAMP` 统一读成 `KEEL_DB_TIMESTAMP`（微秒）。
因此：

- `OrmTypes.INSTANT.decode` **可以**读回（它同时接受微秒与毫秒）；
- 但按 `Long` 映射**读不到**——`Row.longOrNull` 只认 `DbValue.Integer`：
  ```kotlin
  fun longOrNull(index: Int): Long? = (values[index] as? DbValue.Integer)?.value
  ```

结论：**读**这侧 `OrmTypes.INSTANT` 已可用，**写**这侧是硬阻塞。

### 2.3 审计注解同样受影响

`@WhenCreated` / `@WhenModified` 在 `insert` / `update` 前用 `Instant` 赋值，随后按同一套
`OrmTypes.*` 渲染，因此也走「毫秒 INT」——映射到 `timestamp` 列一样写不进去。

### 2.4 目前没有「每个属性换映射」的口子

`keel-orm-ksp` 生成 `<Entity>Meta` 时按 **Kotlin 属性类型**固定选 `OrmTypes.XXX`，
注解集只有 `@Table/@Id/@Generated/@Column/@Transient/@SoftDelete/@Version/
@WhenCreated/@WhenModified` + 关联，**没有** `@Convert` 之类的按列覆盖手段；
`OrmTypes` 的文档也写明「业务代码不要手写新的映射」。

---

## 3. 需求

### 3.1 新增「timestamp 列」的 `OrmType`

```kotlin
// keel-orm：与 OrmTypes.INSTANT 并列
val OrmTypes.TIMESTAMP: OrmType<Instant> = object : OrmType<Instant> {
    /** 写 SQL 时间类型：epoch 微秒 → DbValue.Timestamp（驱动绑 MYSQL_TYPE_DATETIME）。 */
    override fun encode(value: Instant): DbValue = DbValue.Timestamp(value.toEpochMilliseconds() * 1000L)

    /** 读：同时接受 TIMESTAMP(微秒) 与 INT(毫秒)，与 INSTANT.decode 一致。 */
    override fun decode(row: Row, index: Int): Instant { /* 同 INSTANT */ }
}
```

（SQLite 侧可继续落文本 / INT 毫秒；方言差异由 `SqlDialect` / 驱动处理，ORM 不出现 `if (dialect)`。）

### 3.2 允许按属性选择映射

KSP 生成器要能把某个属性渲染成 `OrmTypes.TIMESTAMP` 而不是 `OrmTypes.INSTANT`。建议二选一：

- **方案 A（推荐）**：`@Column` 增加类型提示，如
  ```kotlin
  @Column(type = ColumnType.TIMESTAMP)
  var createdAt: Instant? = null
  ```
  或独立注解 `@Timestamp`；
- **方案 B**：`@Convert(OrmTypes.TIMESTAMP)` 显式指定 `OrmType` 实例。

不论哪种，`@WhenCreated` / `@WhenModified` 都必须**尊重**该选择（写 DATETIME 而不是毫秒 INT）。

### 3.3 生成物与文档同步

- `<Entity>Meta` 的 `writeInsert` / `writeUpdate` / `read` 对该列使用 `OrmTypes.TIMESTAMP`；
- `keel-orm` 的 `OrmTypes` 文档与 `doc/database-orm-plan.md` 补「bigint 毫秒 vs SQL 时间类型」两种口径。

---

## 4. 验收

1. 在 MariaDB 上，实体映射既有 `timestamp` 列（不改建表 SQL）：
   ```kotlin
   @Table("oss_user_file")
   class OssFile {
       @Id var id: String = ""
       @Column("file_name") var fileName: String = ""
       @WhenCreated @Column(type = ColumnType.TIMESTAMP) var createdAt: Instant? = null
       @WhenModified @Column(type = ColumnType.TIMESTAMP) var updatedAt: Instant? = null
       var deleted: Boolean = false
   }
   ```
   执行 `db.insert(entity)` / `db.update(entity)` 后，`created_at` / `updated_at` 是**正确的 DATETIME**，
   `timestampOrNull` 读回与写入一致；`@WhenCreated` / `@WhenModified` 自动赋值生效。
2. `bigint` 毫秒列（`OrmTypes.INSTANT`）行为不变，`keel-example-hello` 的 ORM 切片继续通过。
3. 现有 `timestamp` 列的表**无需改动 schema** 即可被 ORM 读写。

## 5. 影响面

- 只加映射 + 注解提示，不改 ABI、不改已有 `OrmTypes.INSTANT` 语义，向后兼容；
- 落地后 `lolosia-keel-plugins` 的 media / anime / oss / share / footprint / dashboard
  可逐步把手写 SQL 仓库迁到 ORM（当前全部被 §2.1 阻塞）。
