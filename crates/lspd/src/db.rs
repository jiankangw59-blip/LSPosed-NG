//! SQLite persistence layer 100% schema-compatible with LSPosed v2.2.2's
//! `/data/adb/lspd/config/modules_config.db`:
//!   - `modules (module_pkg_name, apk_path)`
//!   - `modules_state (module_pkg_name, user_id, enabled, scope_request_blocked)`
//!   - `scope (module_pkg_name, app_pkg_name, user_id)`
//!   - `module_configs (module_pkg_name, user_id, group_name, key_name, data)`
//!   - `lspd_configs`, `app_configs`, `lspd_ng_settings`

use lspd_protocol::{DaemonSettings, ScopeTarget};
use rusqlite::{params, Connection, OptionalExtension};
use std::collections::HashMap;
use std::path::Path;

#[derive(Debug, Clone)]
pub struct DbModuleRow {
    pub mid: i64,
    pub module_pkg_name: String,
    pub apk_path: String,
    pub enabled: bool,
}

pub struct ConfigDb {
    conn: Connection,
}

impl ConfigDb {
    pub fn open(path: impl AsRef<Path>) -> rusqlite::Result<Self> {
        if let Some(parent) = path.as_ref().parent() {
            let _ = std::fs::create_dir_all(parent);
        }
        let conn = Connection::open(path)?;
        let db = Self { conn };
        db.init_schema()?;
        Ok(db)
    }

    pub fn open_in_memory() -> rusqlite::Result<Self> {
        let conn = Connection::open_in_memory()?;
        let db = Self { conn };
        db.init_schema()?;
        Ok(db)
    }

    fn init_schema(&self) -> rusqlite::Result<()> {
        self.conn.execute_batch(
            r#"
            PRAGMA foreign_keys = ON;
            PRAGMA journal_mode = WAL;
            PRAGMA synchronous = NORMAL;

            CREATE TABLE IF NOT EXISTS modules (
                module_pkg_name TEXT PRIMARY KEY NOT NULL,
                apk_path TEXT
            );

            CREATE TABLE IF NOT EXISTS modules_state (
                module_pkg_name TEXT NOT NULL,
                user_id INTEGER NOT NULL,
                enabled BOOLEAN DEFAULT 0,
                scope_request_blocked BOOLEAN DEFAULT 0,
                CHECK (enabled IN (0, 1)),
                CHECK (scope_request_blocked IN (0, 1)),
                PRIMARY KEY (module_pkg_name, user_id),
                CONSTRAINT modules_state_constraint
                    FOREIGN KEY (module_pkg_name) REFERENCES modules (module_pkg_name) ON DELETE CASCADE
            );

            CREATE TABLE IF NOT EXISTS scope (
                module_pkg_name TEXT NOT NULL,
                app_pkg_name TEXT NOT NULL,
                user_id INTEGER NOT NULL,
                PRIMARY KEY (module_pkg_name, app_pkg_name, user_id),
                CONSTRAINT scope_module_constraint
                    FOREIGN KEY (module_pkg_name) REFERENCES modules (module_pkg_name) ON DELETE CASCADE
            );

            CREATE TABLE IF NOT EXISTS module_configs (
                module_pkg_name TEXT NOT NULL,
                user_id INTEGER NOT NULL,
                group_name TEXT NOT NULL,
                key_name TEXT NOT NULL,
                data BLOB NOT NULL,
                PRIMARY KEY (module_pkg_name, user_id, group_name, key_name),
                CONSTRAINT config_module_constraint
                    FOREIGN KEY (module_pkg_name) REFERENCES modules (module_pkg_name) ON DELETE CASCADE
            );

            CREATE TABLE IF NOT EXISTS lspd_configs (
                key_name TEXT NOT NULL PRIMARY KEY,
                data BLOB NOT NULL
            );

            CREATE TABLE IF NOT EXISTS app_configs (
                app_pkg_name TEXT NOT NULL PRIMARY KEY,
                data BLOB NOT NULL
            );

            CREATE TABLE IF NOT EXISTS lspd_ng_settings (
                "key" TEXT PRIMARY KEY,
                "value" TEXT NOT NULL
            );

            CREATE INDEX IF NOT EXISTS idx_scope_app_user ON scope (app_pkg_name, user_id);
            "#,
        )?;
        Ok(())
    }

    pub fn upsert_module(
        &self,
        pkg_name: &str,
        apk_path: &str,
        default_enabled: bool,
    ) -> rusqlite::Result<i64> {
        self.conn.execute(
            r#"
            INSERT INTO modules (module_pkg_name, apk_path)
            VALUES (?1, ?2)
            ON CONFLICT(module_pkg_name) DO UPDATE SET apk_path = excluded.apk_path
            "#,
            params![pkg_name, apk_path],
        )?;
        self.conn.execute(
            r#"
            INSERT OR IGNORE INTO modules_state (module_pkg_name, user_id, enabled)
            VALUES (?1, 0, ?2)
            "#,
            params![pkg_name, i32::from(default_enabled)],
        )?;
        self.conn.query_row(
            "SELECT rowid FROM modules WHERE module_pkg_name = ?1",
            params![pkg_name],
            |r| r.get(0),
        )
    }

    pub fn list_modules(&self) -> rusqlite::Result<Vec<DbModuleRow>> {
        let mut stmt = self.conn.prepare(
            r#"
            SELECT m.rowid,
                   m.module_pkg_name,
                   COALESCE(m.apk_path, ''),
                   COALESCE(MAX(ms.enabled), 0)
            FROM modules m
            LEFT JOIN modules_state ms ON ms.module_pkg_name = m.module_pkg_name
            GROUP BY m.module_pkg_name
            ORDER BY m.module_pkg_name ASC
            "#,
        )?;
        let rows = stmt.query_map([], |r| {
            Ok(DbModuleRow {
                mid: r.get(0)?,
                module_pkg_name: r.get(1)?,
                apk_path: r.get(2)?,
                enabled: r.get::<_, i64>(3)? != 0,
            })
        })?;
        rows.collect()
    }

    pub fn get_module(&self, pkg_name: &str) -> rusqlite::Result<Option<DbModuleRow>> {
        self.conn
            .query_row(
                r#"
                SELECT m.rowid,
                       m.module_pkg_name,
                       COALESCE(m.apk_path, ''),
                       COALESCE(MAX(ms.enabled), 0)
                FROM modules m
                LEFT JOIN modules_state ms ON ms.module_pkg_name = m.module_pkg_name
                WHERE m.module_pkg_name = ?1
                GROUP BY m.module_pkg_name
                "#,
                params![pkg_name],
                |r| {
                    Ok(DbModuleRow {
                        mid: r.get(0)?,
                        module_pkg_name: r.get(1)?,
                        apk_path: r.get(2)?,
                        enabled: r.get::<_, i64>(3)? != 0,
                    })
                },
            )
            .optional()
    }

    pub fn set_module_enabled(&self, pkg_name: &str, enabled: bool) -> rusqlite::Result<bool> {
        if self.get_module(pkg_name)?.is_none() {
            return Ok(false);
        }
        self.conn.execute(
            r#"
            INSERT INTO modules_state (module_pkg_name, user_id, enabled)
            VALUES (?1, 0, ?2)
            ON CONFLICT(module_pkg_name, user_id) DO UPDATE SET enabled = excluded.enabled
            "#,
            params![pkg_name, i32::from(enabled)],
        )?;
        Ok(true)
    }

    pub fn disable_all_modules(&self) -> rusqlite::Result<usize> {
        self.conn.execute("UPDATE modules_state SET enabled = 0", [])
    }

    pub fn list_scope(
        &self,
        module_pkg: &str,
        user_id: Option<i32>,
    ) -> rusqlite::Result<Vec<ScopeTarget>> {
        let mut out = Vec::new();
        if let Some(uid) = user_id {
            let mut stmt = self.conn.prepare(
                "SELECT app_pkg_name, user_id FROM scope WHERE module_pkg_name = ?1 AND user_id = ?2 ORDER BY app_pkg_name ASC",
            )?;
            let iter = stmt.query_map(params![module_pkg, uid], |r| {
                Ok(ScopeTarget {
                    app_pkg_name: r.get(0)?,
                    user_id: r.get(1)?,
                })
            })?;
            for item in iter {
                out.push(item?);
            }
        } else {
            let mut stmt = self.conn.prepare(
                "SELECT app_pkg_name, user_id FROM scope WHERE module_pkg_name = ?1 ORDER BY user_id ASC, app_pkg_name ASC",
            )?;
            let iter = stmt.query_map(params![module_pkg], |r| {
                Ok(ScopeTarget {
                    app_pkg_name: r.get(0)?,
                    user_id: r.get(1)?,
                })
            })?;
            for item in iter {
                out.push(item?);
            }
        }
        Ok(out)
    }

    pub fn add_scope(&self, module_pkg: &str, targets: &[ScopeTarget]) -> rusqlite::Result<bool> {
        if self.get_module(module_pkg)?.is_none() {
            return Ok(false);
        }
        let tx = self.conn.unchecked_transaction()?;
        for t in targets {
            tx.execute(
                "INSERT OR IGNORE INTO scope (module_pkg_name, app_pkg_name, user_id) VALUES (?1, ?2, ?3)",
                params![module_pkg, t.app_pkg_name, t.user_id],
            )?;
        }
        tx.commit()?;
        Ok(true)
    }

    pub fn remove_scope(
        &self,
        module_pkg: &str,
        targets: &[ScopeTarget],
    ) -> rusqlite::Result<bool> {
        if self.get_module(module_pkg)?.is_none() {
            return Ok(false);
        }
        let tx = self.conn.unchecked_transaction()?;
        for t in targets {
            tx.execute(
                "DELETE FROM scope WHERE module_pkg_name = ?1 AND app_pkg_name = ?2 AND user_id = ?3",
                params![module_pkg, t.app_pkg_name, t.user_id],
            )?;
        }
        tx.commit()?;
        Ok(true)
    }

    pub fn set_scope(&self, module_pkg: &str, targets: &[ScopeTarget]) -> rusqlite::Result<bool> {
        if self.get_module(module_pkg)?.is_none() {
            return Ok(false);
        }
        let tx = self.conn.unchecked_transaction()?;
        tx.execute(
            "DELETE FROM scope WHERE module_pkg_name = ?1",
            params![module_pkg],
        )?;
        for t in targets {
            tx.execute(
                "INSERT OR IGNORE INTO scope (module_pkg_name, app_pkg_name, user_id) VALUES (?1, ?2, ?3)",
                params![module_pkg, t.app_pkg_name, t.user_id],
            )?;
        }
        tx.commit()?;
        Ok(true)
    }

    pub fn clear_scope(&self, module_pkg: &str) -> rusqlite::Result<bool> {
        if self.get_module(module_pkg)?.is_none() {
            return Ok(false);
        }
        self.conn.execute(
            "DELETE FROM scope WHERE module_pkg_name = ?1",
            params![module_pkg],
        )?;
        Ok(true)
    }

    /// Hot-path query used by `preAppSpecialize` / `preServerSpecialize`.
    pub fn modules_for_target(
        &self,
        app_pkg_name: &str,
        user_id: i32,
        is_system_server: bool,
    ) -> rusqlite::Result<Vec<DbModuleRow>> {
        let mut out = Vec::new();
        if is_system_server {
            let mut stmt = self.conn.prepare(
                r#"
                SELECT DISTINCT m.rowid, m.module_pkg_name, COALESCE(m.apk_path, ''), ms.enabled
                FROM modules m
                JOIN modules_state ms ON ms.module_pkg_name = m.module_pkg_name
                JOIN scope s ON s.module_pkg_name = m.module_pkg_name
                WHERE ms.enabled = 1 AND s.app_pkg_name IN ('system', 'android')
                ORDER BY m.rowid ASC
                "#,
            )?;
            let iter = stmt.query_map([], |r| {
                Ok(DbModuleRow {
                    mid: r.get(0)?,
                    module_pkg_name: r.get(1)?,
                    apk_path: r.get(2)?,
                    enabled: r.get::<_, i64>(3)? != 0,
                })
            })?;
            for item in iter {
                out.push(item?);
            }
        } else {
            let mut stmt = self.conn.prepare(
                r#"
                SELECT DISTINCT m.rowid, m.module_pkg_name, COALESCE(m.apk_path, ''), ms.enabled
                FROM modules m
                JOIN modules_state ms ON ms.module_pkg_name = m.module_pkg_name
                JOIN scope s ON s.module_pkg_name = m.module_pkg_name
                WHERE ms.enabled = 1
                  AND (ms.user_id = ?2 OR ms.user_id = 0)
                  AND s.app_pkg_name = ?1
                  AND s.user_id = ?2
                ORDER BY m.rowid ASC
                "#,
            )?;
            let iter = stmt.query_map(params![app_pkg_name, user_id], |r| {
                Ok(DbModuleRow {
                    mid: r.get(0)?,
                    module_pkg_name: r.get(1)?,
                    apk_path: r.get(2)?,
                    enabled: r.get::<_, i64>(3)? != 0,
                })
            })?;
            for item in iter {
                out.push(item?);
            }
        }
        Ok(out)
    }

    pub fn scope_count_by_pkg(&self, module_pkg: &str) -> rusqlite::Result<usize> {
        let c: i64 = self.conn.query_row(
            "SELECT COUNT(*) FROM scope WHERE module_pkg_name = ?1",
            params![module_pkg],
            |r| r.get(0),
        )?;
        Ok(c.max(0) as usize)
    }

    pub fn list_remote_pref_groups(
        &self,
        module_pkg: &str,
        user_id: i32,
    ) -> rusqlite::Result<Vec<String>> {
        let mut stmt = self.conn.prepare(
            "SELECT DISTINCT group_name FROM module_configs WHERE module_pkg_name = ?1 AND user_id = ?2",
        )?;
        let rows = stmt.query_map(params![module_pkg, user_id], |r| r.get::<_, String>(0))?;
        rows.collect()
    }

    /// Reads LSPosed v2.x `misc_path` (e.g. `/data/misc/apexdata/<uuid>`) from `lspd_configs`.
    /// Original LSPosed stores it as a Java `ObjectOutputStream` `TC_STRING` (`\xac\xed\x00\x05\x74<u16_be_len><utf8>`).
    pub fn get_misc_path(&self) -> Option<String> {
        let blob: Vec<u8> = self
            .conn
            .query_row(
                "SELECT data FROM lspd_configs WHERE key_name = 'misc_path'",
                [],
                |r| r.get(0),
            )
            .optional()
            .ok()??;
        if blob.len() >= 7
            && blob[0] == 0xAC
            && blob[1] == 0xED
            && blob[2] == 0x00
            && blob[3] == 0x05
            && blob[4] == 0x74
        {
            let slen = u16::from_be_bytes([blob[5], blob[6]]) as usize;
            if 7 + slen <= blob.len() {
                if let Ok(s) = std::str::from_utf8(&blob[7..7 + slen]) {
                    let t = s.trim();
                    if !t.is_empty() {
                        return Some(t.to_string());
                    }
                }
            }
        }
        let s = String::from_utf8_lossy(&blob).trim().to_string();
        if s.starts_with('/') {
            Some(s)
        } else {
            None
        }
    }

    pub fn get_remote_prefs(
        &self,
        module_pkg: &str,
        user_id: i32,
        group: &str,
    ) -> rusqlite::Result<HashMap<String, Vec<u8>>> {
        let mut stmt = self.conn.prepare(
            "SELECT key_name, data FROM module_configs WHERE module_pkg_name = ?1 AND user_id = ?2 AND group_name = ?3",
        )?;
        let rows = stmt.query_map(params![module_pkg, user_id, group], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?))
        })?;
        let mut map = HashMap::new();
        for r in rows {
            let (k, v) = r?;
            map.insert(k, v);
        }
        Ok(map)
    }

    pub fn load_settings(&self) -> DaemonSettings {
        let mut s = DaemonSettings::default();
        let Ok(mut stmt) = self
            .conn
            .prepare(r#"SELECT "key", "value" FROM lspd_ng_settings"#)
        else {
            return s;
        };
        let Ok(rows) = stmt.query_map([], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        }) else {
            return s;
        };
        for row in rows.flatten() {
            let val = row.1 == "1" || row.1.eq_ignore_ascii_case("true");
            match row.0.as_str() {
                "verbose_log" => s.verbose_log = val,
                "dex2oat_wrapper" => s.dex2oat_wrapper = val,
                "enable_resources_hook" => s.enable_resources_hook = val,
                "hide_from_non_scoped" => s.hide_from_non_scoped = val,
                "hook_debug_enabled" => s.hook_debug_enabled = val,
                _ => {}
            }
        }
        s
    }

    pub fn save_settings(&self, s: &DaemonSettings) -> rusqlite::Result<()> {
        let pairs = [
            ("verbose_log", s.verbose_log),
            ("dex2oat_wrapper", s.dex2oat_wrapper),
            ("enable_resources_hook", s.enable_resources_hook),
            ("hide_from_non_scoped", s.hide_from_non_scoped),
            ("hook_debug_enabled", s.hook_debug_enabled),
        ];
        let tx = self.conn.unchecked_transaction()?;
        for (k, v) in pairs {
            tx.execute(
                r#"
                INSERT INTO lspd_ng_settings ("key", "value") VALUES (?1, ?2)
                ON CONFLICT("key") DO UPDATE SET "value" = excluded."value"
                "#,
                params![k, if v { "1" } else { "0" }],
            )?;
        }
        tx.commit()?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn db_v2_schema_scope_and_module_lifecycle() {
        let db = ConfigDb::open_in_memory().unwrap();
        let mid = db
            .upsert_module("io.test.mod102", "/data/app/base.apk", false)
            .unwrap();
        assert!(mid > 0);
        assert!(db.set_module_enabled("io.test.mod102", true).unwrap());

        db.add_scope(
            "io.test.mod102",
            &[
                ScopeTarget {
                    app_pkg_name: "com.target.app".into(),
                    user_id: 0,
                },
                ScopeTarget {
                    app_pkg_name: "system".into(),
                    user_id: 0,
                },
            ],
        )
        .unwrap();

        let matched = db.modules_for_target("com.target.app", 0, false).unwrap();
        assert_eq!(matched.len(), 1);
        assert_eq!(matched[0].module_pkg_name, "io.test.mod102");

        let non_scoped = db.modules_for_target("com.bank.sensitive", 0, false).unwrap();
        assert!(non_scoped.is_empty());

        let sys = db.modules_for_target("android", 0, true).unwrap();
        assert_eq!(sys.len(), 1);
    }
}
