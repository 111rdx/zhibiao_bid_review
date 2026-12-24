"""从 Compose 使用的六份 SQL 生成 MySQL 单文件安装包。"""
from pathlib import Path
import re

SQL = Path(__file__).resolve().parents[1] / "sql"
BASE = ("ry_20261117.sql", "quartz.sql")
BID = ("bid/01_core.sql", "bid/02_documents.sql", "bid/03_review.sql", "bid/04_permissions.sql")

NEW = """-- 智标研判 V1 · 全量安装，仅用于新库或空库 zhibiao。
-- 若依、Quartz、投标业务表及菜单权限。已有若依库请改用 zhibiao_bid.sql。
CREATE DATABASE IF NOT EXISTS zhibiao CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
USE zhibiao;"""
UPGRADE = """-- 智标研判 V1 · 在当前若依库首次安装投标模块。先选择目标库。
-- 需已有 sys_user 和 sys_menu。已经安装投标模块的库无需执行。"""
CHECK = """-- 仅用于本次连接的安装前检查。请在同一连接执行整个文件，遇错立即停止。
CREATE TEMPORARY TABLE zhibiao_install_check (
    conflicts BIGINT NOT NULL,
    CONSTRAINT {rule} CHECK (conflicts = 0)
);
INSERT INTO zhibiao_install_check (conflicts)
SELECT COUNT(*) FROM information_schema.tables
WHERE table_schema = DATABASE(){scope};
DROP TEMPORARY TABLE zhibiao_install_check;"""
RESULT = """COMMIT;

-- 安装结果，投标业务表应为 21 张，功能权限应为 27 项。
SELECT DATABASE() AS db_name, COUNT(*) AS total_tables,
       SUM(LEFT(table_name, 4) = 'bid_') AS bid_tables,
       (SELECT COUNT(DISTINCT perms) FROM sys_menu WHERE perms LIKE 'bid:%') AS bid_permissions
FROM information_schema.tables
WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE';"""


def section(name):
    source = (SQL / name).read_text(encoding="utf-8-sig")
    if name in BASE:
        source = re.sub(r"(?im)^drop table if exists \w+;[ \t]*$", "", source)
    if re.search(r"(?im)^\s*(?:DROP|TRUNCATE|DELETE)\b", source):
        raise ValueError(f"请先检查 {name} 中的数据删除语句")
    body = "\n".join(line.rstrip() for line in source.strip().splitlines())
    return f"-- ===== {name} =====\n{body}"


def generate(full):
    if full:
        guard = CHECK.format(rule="zhibiao_database_must_be_empty", scope="")
        sources = BASE + BID
        output = SQL / "zhibiao.sql"
    else:
        guard = CHECK.format(
            rule="zhibiao_bid_already_installed",
            scope=""" AND LEFT(table_name, 4) = 'bid_'
UNION ALL
SELECT COUNT(*) FROM sys_menu WHERE perms LIKE 'bid:%' OR (parent_id = 0 AND path = 'bid')
UNION ALL
SELECT COUNT(user_id) FROM sys_user WHERE 1 = 0""")
        sources = BID
        output = SQL / "zhibiao_bid.sql"
    parts = ["-- 由 scripts/build_sql.py 生成。修改分文件后请重新生成。\nSET NAMES utf8mb4;",
             NEW if full else UPGRADE, guard]
    parts.extend(section(name) for name in sources[:-1])
    parts.extend(["START TRANSACTION;", section(sources[-1]), RESULT])
    output.write_bytes(("\n\n".join(parts) + "\n").encode("utf-8"))


if __name__ == "__main__":
    generate(full=True)
    generate(full=False)
