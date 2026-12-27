#!/usr/bin/env bash
# CareLink 住院域数据库备份：MySQL（mysqldump）或本地 H2 文件，二选一。
#
# 用法示例（密钥只经环境变量传入，禁止写进脚本/仓库）：
#   # Docker Compose 部署（在 deploy/ 目录，.env 已配置）：
#   BACKUP_MODE=compose ./scripts/backup-db.sh
#   # 直连 MySQL：
#   BACKUP_MODE=mysql MYSQL_HOST=127.0.0.1 MYSQL_PORT=3306 \
#     MYSQL_USER=inpatient MYSQL_PWD='***' MYSQL_DATABASE=inpatient_emr ./scripts/backup-db.sh
#   # 本地 H2 文件库（演示/单机文件模式）：
#   BACKUP_MODE=h2 H2_DB_FILE=/path/to/inpatient_emr.mv.db ./scripts/backup-db.sh
#
# 可选变量：BACKUP_DIR（默认 deploy/backups）、RETENTION_DAYS（默认 14，超期备份自动删除）、
#           COMPOSE_FILE（默认 deploy/docker-compose.yml）、MYSQL_SERVICE（默认 mysql）。
# 定时执行示例（crontab，每天 03:17）：
#   17 3 * * * cd /opt/carelink/deploy && BACKUP_MODE=compose ./scripts/backup-db.sh >> backups/backup.log 2>&1
# 恢复示例（MySQL）：gunzip -c backups/inpatient_emr-YYYYMMDD-HHMMSS.sql.gz | mysql -h127.0.0.1 -uinpatient -p inpatient_emr
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
BACKUP_DIR="${BACKUP_DIR:-${DEPLOY_DIR}/backups}"
RETENTION_DAYS="${RETENTION_DAYS:-14}"
BACKUP_MODE="${BACKUP_MODE:-compose}"
MYSQL_DATABASE="${MYSQL_DATABASE:-inpatient_emr}"
TIMESTAMP="$(date +%Y%m%d-%H%M%S)"

mkdir -p "${BACKUP_DIR}"
chmod 700 "${BACKUP_DIR}" 2>/dev/null || true

case "${BACKUP_MODE}" in
  compose)
    COMPOSE_FILE="${COMPOSE_FILE:-${DEPLOY_DIR}/docker-compose.yml}"
    MYSQL_SERVICE="${MYSQL_SERVICE:-mysql}"
    OUT="${BACKUP_DIR}/${MYSQL_DATABASE}-${TIMESTAMP}.sql.gz"
    # 容器内以 root 执行 mysqldump，口令取容器环境变量，不出现在宿主机命令行。
    docker compose -f "${COMPOSE_FILE}" exec -T "${MYSQL_SERVICE}" sh -c \
      'exec mysqldump -uroot -p"$MYSQL_ROOT_PASSWORD" --single-transaction --routines --triggers "$1"' \
      sh "${MYSQL_DATABASE}" | gzip > "${OUT}.tmp"
    mv "${OUT}.tmp" "${OUT}"
    ;;
  mysql)
    : "${MYSQL_HOST:?直连模式必须设置 MYSQL_HOST}"
    : "${MYSQL_USER:?直连模式必须设置 MYSQL_USER}"
    : "${MYSQL_PWD:?直连模式必须经 MYSQL_PWD 环境变量提供口令}"
    OUT="${BACKUP_DIR}/${MYSQL_DATABASE}-${TIMESTAMP}.sql.gz"
    mysqldump -h"${MYSQL_HOST}" -P"${MYSQL_PORT:-3306}" -u"${MYSQL_USER}" \
      --single-transaction --routines --triggers "${MYSQL_DATABASE}" | gzip > "${OUT}.tmp"
    mv "${OUT}.tmp" "${OUT}"
    ;;
  h2)
    : "${H2_DB_FILE:?H2 模式必须设置 H2_DB_FILE（.mv.db 文件路径）}"
    if [ ! -f "${H2_DB_FILE}" ]; then
      echo "H2 数据库文件不存在：${H2_DB_FILE}" >&2
      exit 1
    fi
    OUT="${BACKUP_DIR}/$(basename "${H2_DB_FILE}" .mv.db)-${TIMESTAMP}.mv.db.gz"
    # 停服或无写入时拷贝最稳妥；运行中拷贝请先确认无活跃写事务。
    gzip -c "${H2_DB_FILE}" > "${OUT}.tmp"
    mv "${OUT}.tmp" "${OUT}"
    ;;
  *)
    echo "未知 BACKUP_MODE=${BACKUP_MODE}，仅支持 compose / mysql / h2" >&2
    exit 2
    ;;
esac

chmod 600 "${OUT}"
if command -v sha256sum >/dev/null 2>&1; then
  (cd "${BACKUP_DIR}" && sha256sum "$(basename "${OUT}")" > "$(basename "${OUT}").sha256")
  chmod 600 "${OUT}.sha256"
fi
echo "备份完成：${OUT}（$(du -h "${OUT}" | cut -f1)）"

# 保留策略：删除超过 RETENTION_DAYS 天的本脚本备份及其校验文件。
find "${BACKUP_DIR}" -maxdepth 1 -type f \
  \( -name '*.sql.gz' -o -name '*.mv.db.gz' -o -name '*.sql.gz.sha256' -o -name '*.mv.db.gz.sha256' \) \
  -mtime "+${RETENTION_DAYS}" -print -delete
echo "保留策略：已清理 ${RETENTION_DAYS} 天前的旧备份（目录 ${BACKUP_DIR}）"
