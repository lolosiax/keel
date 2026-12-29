package moe.lolosia.keel.orm.annotation

/** 关联级联动作；由 `saveGraph` / `deleteGraph` 解释。 */
enum class CascadeType { INSERT, UPDATE, DELETE }
