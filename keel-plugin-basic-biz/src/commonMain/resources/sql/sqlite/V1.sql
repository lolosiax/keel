-- basic-biz V1（SQLite）：时间列统一存 UTC 文本。
CREATE TABLE IF NOT EXISTS sys_user (
  id TEXT NOT NULL PRIMARY KEY,
  user_name TEXT NOT NULL,
  password TEXT,
  real_name TEXT,
  phone TEXT,
  email TEXT,
  avatar TEXT,
  is_use INTEGER DEFAULT 1,
  created_at TEXT,
  created_by TEXT,
  updated_at TEXT,
  updated_by TEXT,
  deleted INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_sys_user_name ON sys_user(user_name);
CREATE INDEX IF NOT EXISTS idx_sys_user_phone ON sys_user(phone);
CREATE INDEX IF NOT EXISTS idx_sys_user_email ON sys_user(email);

CREATE TABLE IF NOT EXISTS sys_role (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  role_name TEXT,
  type TEXT,
  parent_id INTEGER,
  created_at TEXT,
  created_by TEXT,
  updated_at TEXT,
  updated_by TEXT,
  deleted INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_sys_role_type ON sys_role(type);

INSERT OR IGNORE INTO sys_role (id, role_name, type, parent_id, created_at, deleted)
VALUES (1, '拥有者', 'owner', NULL, datetime('now'), 0),
       (2, '管理员', 'admin', 4, datetime('now'), 0),
       (4, '普通用户', 'user', 5, datetime('now'), 0),
       (5, '访客', 'guest', NULL, datetime('now'), 0);

CREATE TABLE IF NOT EXISTS sys_user_roles (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  user_id TEXT NOT NULL,
  role_id INTEGER NOT NULL,
  created_at TEXT,
  created_by TEXT,
  updated_at TEXT,
  updated_by TEXT,
  deleted INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_sys_user_roles_user ON sys_user_roles(user_id);
CREATE INDEX IF NOT EXISTS idx_sys_user_roles_role ON sys_user_roles(role_id);

CREATE TABLE IF NOT EXISTS sys_sessions (
  id TEXT NOT NULL PRIMARY KEY,
  user_id TEXT,
  data TEXT,
  created_at TEXT,
  updated_at TEXT,
  deleted INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_sys_sessions_user ON sys_sessions(user_id);

CREATE VIEW IF NOT EXISTS view_user_role AS
SELECT sys_user_roles.id         AS id,
       sys_user_roles.user_id    AS user_id,
       sys_user.user_name        AS user_name,
       sys_user.real_name        AS real_name,
       sys_user.phone            AS phone,
       sys_user.email            AS email,
       sys_user.avatar           AS avatar,
       sys_role.id               AS role_id,
       sys_role.role_name        AS role_name,
       sys_role.type             AS type,
       sys_user_roles.created_at AS created_at,
       sys_user_roles.updated_at AS updated_at,
       sys_user_roles.created_by AS created_by,
       sys_user_roles.updated_by AS updated_by,
       sys_user_roles.deleted    AS deleted
FROM sys_user_roles
         JOIN sys_role ON sys_user_roles.role_id = sys_role.id AND sys_role.deleted != 1
         JOIN sys_user ON sys_user_roles.user_id = sys_user.id AND sys_user.deleted != 1;
