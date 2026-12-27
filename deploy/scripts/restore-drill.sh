#!/usr/bin/env bash
# CareLink 备份恢复演练：把一份备份恢复到 scratch 库并校验表数/抽样行数，
# 证明备份可用（只备份不演练等于没有备份）。scratch 库名强制含 drill 或
# scratch，且不得与源库同名，脚本绝不写正式库。
#
# 用法示例：
#   # H2 文件库备份（backup-db.sh BACKUP_MODE=h2 产物）：
#   DRILL_MODE=h2 BACKUP_FILE=backups/inpatient_emr-20261227-031700.mv.db.gz \
#     DRILL_DB_FILE=/tmp/inpatient_emr_drill.mv.db \
#     EXPECTED_TABLES=55 SAMPLE_TABLE=patient SAMPLE_EXPECTED_ROWS=3 \
#     ./scripts/restore-drill.sh
#   # MySQL 备份（backup-db.sh compose/mysql 产物，口令经 MYSQL_PWD 传入）：
#   DRILL_MODE=mysql BACKUP_FILE=backups/inpatient_emr-20261227-031700.sql.gz \
#     MYSQL_HOST=127.0.0.1 MYSQL_USER=inpatient MYSQL_PWD='***' \
#     DRILL_DATABASE=inpatient_emr_drill EXPECTED_TABLES=55 ./scripts/restore-drill.sh
#
# 可选变量：
#   EXPECTED_TABLES        期望表数（不设则只报告不校验）
#   SAMPLE_TABLE           抽样表（不设则取字母序第一张表；MySQL/H2 均可）
#   SAMPLE_EXPECTED_ROWS   抽样表期望行数（不设则只报告）
#   DRILL_FORCE=1          H2 scratch 文件已存在时覆盖（仅 drill/scratch 文件）
#   DRILL_KEEP=1           MySQL 演练后保留 scratch 库（默认校验后删除）
#   H2_JAR                 H2 jar 路径（不设则查 ~/.m2，仍无则经 Maven 拉取）
#   H2_VERSION             Maven 拉取的 H2 版本（默认与 Spring Boot 3.3.6 管理版本一致）
#   H2_USER / H2_PASSWORD  H2 账号（默认 sa / 空）
#   JAVA_BIN / MVN_BIN     java / mvn 路径（默认 PATH 中的 java / mvn）
set -euo pipefail

DRILL_MODE="${DRILL_MODE:-h2}"
BACKUP_FILE="${BACKUP_FILE:?必须设置 BACKUP_FILE（backup-db.sh 产物路径）}"
EXPECTED_TABLES="${EXPECTED_TABLES:-}"
SAMPLE_TABLE="${SAMPLE_TABLE:-}"
SAMPLE_EXPECTED_ROWS="${SAMPLE_EXPECTED_ROWS:-}"

fail() { echo "恢复演练失败：$*" >&2; exit 1; }

[ -f "${BACKUP_FILE}" ] || fail "备份文件不存在：${BACKUP_FILE}"

# 有 sha256 校验文件则先验完整性，损坏的备份直接判定演练失败。
if [ -f "${BACKUP_FILE}.sha256" ] && command -v sha256sum >/dev/null 2>&1; then
  (cd "$(dirname "${BACKUP_FILE}")" && sha256sum -c "$(basename "${BACKUP_FILE}").sha256" >/dev/null) \
    || fail "备份 sha256 校验不通过：${BACKUP_FILE}"
  echo "sha256 校验通过：${BACKUP_FILE}"
fi

require_drill_name() {
  # $1=待校验名称 $2=说明；强制含 drill/scratch（大小写不敏感）。
  case "$(printf '%s' "$1" | tr '[:upper:]' '[:lower:]')" in
    *drill*|*scratch*) ;;
    *) fail "$2 必须含 drill 或 scratch（防误写正式库）：$1" ;;
  esac
}

check_expectations() {
  # $1=实际表数 $2=抽样表 $3=抽样行数
  echo "恢复校验：表数=$1，抽样表 $2 行数=$3"
  if [ -n "${EXPECTED_TABLES}" ] && [ "$1" != "${EXPECTED_TABLES}" ]; then
    fail "表数不符：期望 ${EXPECTED_TABLES}，实际 $1"
  fi
  if [ -n "${SAMPLE_EXPECTED_ROWS}" ] && [ "$3" != "${SAMPLE_EXPECTED_ROWS}" ]; then
    fail "抽样表 $2 行数不符：期望 ${SAMPLE_EXPECTED_ROWS}，实际 $3"
  fi
}

case "${DRILL_MODE}" in
  h2)
    DRILL_DB_FILE="${DRILL_DB_FILE:?H2 模式必须设置 DRILL_DB_FILE（scratch .mv.db 路径）}"
    require_drill_name "$(basename "${DRILL_DB_FILE}")" "DRILL_DB_FILE 文件名"
    case "${DRILL_DB_FILE}" in
      *.mv.db) ;;
      *) fail "DRILL_DB_FILE 必须以 .mv.db 结尾：${DRILL_DB_FILE}" ;;
    esac
    if [ -e "${DRILL_DB_FILE}" ]; then
      [ "${DRILL_FORCE:-0}" = "1" ] || fail "scratch 文件已存在（确认可覆盖请设 DRILL_FORCE=1）：${DRILL_DB_FILE}"
      rm -f "${DRILL_DB_FILE}"
    fi
    mkdir -p "$(dirname "${DRILL_DB_FILE}")"
    gunzip -c "${BACKUP_FILE}" > "${DRILL_DB_FILE}.tmp"
    mv "${DRILL_DB_FILE}.tmp" "${DRILL_DB_FILE}"
    chmod 600 "${DRILL_DB_FILE}"
    echo "已恢复到 scratch 文件：${DRILL_DB_FILE}"

    # Maven 本地仓位置随运行用户而异（$HOME/.m2 或 /root/.m2），两处都查。
    find_h2_jar() {
      find "${HOME}/.m2/repository/com/h2database/h2" /root/.m2/repository/com/h2database/h2 \
        -name 'h2-*.jar' 2>/dev/null | sort -V | tail -n 1 || true
    }
    H2_JAR="${H2_JAR:-}"
    if [ -z "${H2_JAR}" ]; then
      H2_JAR="$(find_h2_jar)"
    fi
    if [ -z "${H2_JAR}" ] || [ ! -f "${H2_JAR}" ]; then
      MVN_BIN="${MVN_BIN:-mvn}"
      command -v "${MVN_BIN}" >/dev/null 2>&1 || fail "未找到 H2 jar 且无 mvn 可拉取，请设 H2_JAR"
      H2_VERSION="${H2_VERSION:-2.2.224}"
      echo "经 Maven 拉取 H2 ${H2_VERSION} ..."
      "${MVN_BIN}" -q dependency:get -Dartifact="com.h2database:h2:${H2_VERSION}"
      H2_JAR="$(find_h2_jar)"
      [ -n "${H2_JAR}" ] && [ -f "${H2_JAR}" ] || fail "Maven 拉取后仍未找到 H2 jar，请设 H2_JAR"
    fi
    JAVA_BIN="${JAVA_BIN:-java}"
    DB_PATH="${DRILL_DB_FILE%.mv.db}"
    h2_sql() {
      "${JAVA_BIN}" -cp "${H2_JAR}" org.h2.tools.Shell \
        -url "jdbc:h2:file:${DB_PATH};IFEXISTS=TRUE" \
        -user "${H2_USER:-sa}" -password "${H2_PASSWORD:-}" -sql "$1"
    }
    h2_scalar() { h2_sql "$1" | grep -E '^[0-9]+$' | head -n 1; }

    TABLE_COUNT="$(h2_scalar "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC' AND TABLE_TYPE='BASE TABLE'")"
    [ -n "${TABLE_COUNT}" ] || fail "无法读取 scratch 库表数"
    if [ -z "${SAMPLE_TABLE}" ]; then
      SAMPLE_TABLE="$(h2_sql "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA='PUBLIC' AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME LIMIT 1" \
        | grep -vE '^(TABLE_NAME|\(.*rows?.*\)|Update count:.*)?$' | head -n 1 | tr -d '[:space:]')"
    fi
    [ -n "${SAMPLE_TABLE}" ] || fail "scratch 库无可抽样表"
    printf '%s' "${SAMPLE_TABLE}" | grep -Eq '^[A-Za-z0-9_]+$' || fail "抽样表名不合法：${SAMPLE_TABLE}"
    SAMPLE_ROWS="$(h2_scalar "SELECT COUNT(*) FROM \"${SAMPLE_TABLE}\"")"
    [ -n "${SAMPLE_ROWS}" ] || fail "无法读取抽样表 ${SAMPLE_TABLE} 行数"
    check_expectations "${TABLE_COUNT}" "${SAMPLE_TABLE}" "${SAMPLE_ROWS}"
    echo "恢复演练通过（H2）：${BACKUP_FILE} -> ${DRILL_DB_FILE}"
    ;;
  mysql)
    DRILL_DATABASE="${DRILL_DATABASE:?MySQL 模式必须设置 DRILL_DATABASE（scratch 库名）}"
    require_drill_name "${DRILL_DATABASE}" "DRILL_DATABASE"
    SOURCE_DATABASE="${MYSQL_DATABASE:-inpatient_emr}"
    [ "${DRILL_DATABASE}" != "${SOURCE_DATABASE}" ] \
      || fail "DRILL_DATABASE 不得与源库同名：${DRILL_DATABASE}"
    printf '%s' "${DRILL_DATABASE}" | grep -Eq '^[A-Za-z0-9_]+$' \
      || fail "DRILL_DATABASE 只允许字母/数字/下划线：${DRILL_DATABASE}"
    : "${MYSQL_HOST:?MySQL 模式必须设置 MYSQL_HOST}"
    : "${MYSQL_USER:?MySQL 模式必须设置 MYSQL_USER}"
    : "${MYSQL_PWD:?MySQL 模式必须经 MYSQL_PWD 环境变量提供口令}"
    mysql_drill() {
      mysql -h"${MYSQL_HOST}" -P"${MYSQL_PORT:-3306}" -u"${MYSQL_USER}" -N -B "$@"
    }
    mysql_drill -e "CREATE DATABASE IF NOT EXISTS \`${DRILL_DATABASE}\`"
    gunzip -c "${BACKUP_FILE}" | mysql -h"${MYSQL_HOST}" -P"${MYSQL_PORT:-3306}" \
      -u"${MYSQL_USER}" "${DRILL_DATABASE}"
    echo "已恢复到 scratch 库：${DRILL_DATABASE}"
    TABLE_COUNT="$(mysql_drill -e "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA='${DRILL_DATABASE}' AND TABLE_TYPE='BASE TABLE'")"
    if [ -z "${SAMPLE_TABLE}" ]; then
      SAMPLE_TABLE="$(mysql_drill -e "SELECT TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='${DRILL_DATABASE}' AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME LIMIT 1")"
    fi
    [ -n "${SAMPLE_TABLE}" ] || fail "scratch 库无可抽样表"
    printf '%s' "${SAMPLE_TABLE}" | grep -Eq '^[A-Za-z0-9_]+$' || fail "抽样表名不合法：${SAMPLE_TABLE}"
    SAMPLE_ROWS="$(mysql_drill -e "SELECT COUNT(*) FROM \`${DRILL_DATABASE}\`.\`${SAMPLE_TABLE}\`")"
    check_expectations "${TABLE_COUNT}" "${SAMPLE_TABLE}" "${SAMPLE_ROWS}"
    if [ "${DRILL_KEEP:-0}" = "1" ]; then
      echo "保留 scratch 库（DRILL_KEEP=1）：${DRILL_DATABASE}"
    else
      mysql_drill -e "DROP DATABASE \`${DRILL_DATABASE}\`"
      echo "已删除 scratch 库：${DRILL_DATABASE}（保留请设 DRILL_KEEP=1）"
    fi
    echo "恢复演练通过（MySQL）：${BACKUP_FILE} -> ${DRILL_DATABASE}"
    ;;
  *)
    fail "未知 DRILL_MODE=${DRILL_MODE}，仅支持 h2 / mysql"
    ;;
esac
