#!/bin/bash
set -euo pipefail
database=$MYSQL_DATABASE
[[ "$database" =~ ^[a-z][a-z0-9_]{0,47}$ ]] || { echo "Invalid database name" >&2; exit 1; }
export MYSQL_PWD=$(cat /run/db-admin/password)
client=(mysql --protocol=TCP -hmysql -uroot --default-character-set=utf8mb4 --batch --skip-column-names)
password=$(cat /run/db-client/spring.datasource.password)
[[ "$password" =~ ^[a-f0-9]{48}$ ]] || exit 1

# 用同一份建表脚本生成参照结构。忽略自增水位、注释、列位置及运行时行数。
reference=lite_reference_$(openssl rand -hex 10)
probe=lite_probe_$(openssl rand -hex 10)
"${client[@]}" -e "CREATE DATABASE $reference"
trap '"${client[@]}" -e "DROP DATABASE $reference; DROP DATABASE IF EXISTS $probe"' EXIT
"${client[@]}" "$reference" < /schema.sql
if [[ "$LITE_MEASURE" == true ]]; then
  [[ "$database" == lite_bench ]] || { echo "Benchmark requires lite_bench" >&2; exit 1; }
  "${client[@]}" "$reference" < /deploy/measure.sql
fi
if [[ "${LITE_CONSOLE:-false}" == true ]]; then
  [[ "$database" == lite_scheduler && "$LITE_MEASURE" != true ]] || exit 1
  "${client[@]}" "$reference" < /deploy/batches.sql
  "${client[@]}" "$reference" < /deploy/programs.sql
fi

# 入参为库名。比较表、列、索引以及执行来源与领取约束的完整定义。
SchemaSignature() {
  "${client[@]}" "$1" -e "
    SELECT table_name,engine FROM information_schema.tables
      WHERE table_schema=DATABASE() ORDER BY table_name;
    SELECT table_name,column_name,column_type,is_nullable,column_default,extra,generation_expression,collation_name
      FROM information_schema.columns WHERE table_schema=DATABASE() ORDER BY table_name,column_name;
    SELECT table_name,index_name,non_unique,seq_in_index,column_name,sub_part,collation,index_type,is_visible,expression
      FROM information_schema.statistics WHERE table_schema=DATABASE() ORDER BY table_name,index_name,seq_in_index;
    SELECT t.enforced,c.check_clause
      FROM information_schema.table_constraints t JOIN information_schema.check_constraints c
        USING (constraint_schema,constraint_name)
      WHERE t.table_schema=DATABASE() AND t.table_name='job_execution' AND t.constraint_type='CHECK'
      ORDER BY c.check_clause,t.enforced;
  " | sha256sum
}

# 先在仅有表结构的副本试跑。MySQL 的 ALTER TABLE 会隐式提交，不能靠回滚保护异常旧库。
UpgradeDatabase() {
  "${client[@]}" "$1" < /deploy/upgrade-execution.sql || return 1
  if [[ "${LITE_CONSOLE:-false}" == true ]]; then
    "${client[@]}" "$1" < /deploy/batches.sql || return 1
    "${client[@]}" "$1" < /deploy/programs.sql || return 1
  fi
}

SchemaMismatch() {
  echo "schema mismatch: back up the database and follow docs/启动与建表.md. Check upgrade_scheduler_shards.sql and required indexes." >&2
  exit 1
}

expected=$(SchemaSignature "$reference")
tables=$("${client[@]}" "$database" -e "SHOW TABLES")
if [[ -z "$tables" ]]; then
  "${client[@]}" "$database" < /schema.sql
  if [[ "$LITE_MEASURE" == true ]]; then
    "${client[@]}" "$database" < /deploy/measure.sql
  fi
elif [[ "$(SchemaSignature "$database")" != "$expected" ]]; then
  "${client[@]}" -e "CREATE DATABASE $probe"
  while IFS= read -r table; do
    [[ "$table" =~ ^[a-z][a-z0-9_]*$ ]] || SchemaMismatch
    "${client[@]}" -e "CREATE TABLE $probe.$table LIKE $database.$table" || SchemaMismatch
  done <<< "$tables"
  UpgradeDatabase "$probe" || SchemaMismatch
  [[ "$(SchemaSignature "$probe")" == "$expected" ]] || SchemaMismatch
fi
UpgradeDatabase "$database"
[[ "$(SchemaSignature "$database")" == "$expected" ]] || SchemaMismatch
ready=$("${client[@]}" "$database" -e "
  SELECT (SELECT COUNT(*)=1 AND MIN(lease_id)=1 FROM leader_lease)
     AND (SELECT COUNT(*)=16 AND MIN(shard_id)=0 AND MAX(shard_id)=15 FROM scheduler_shard)
     AND NOT EXISTS (SELECT 1 FROM scheduler_job WHERE shard_id<>MOD(CRC32(CAST(job_id AS CHAR)),16))
     AND NOT EXISTS (SELECT 1 FROM job_execution WHERE shard_id<>MOD(CRC32(CAST(job_id AS CHAR)),16))
     AND NOT EXISTS (SELECT 1 FROM job_attempt a LEFT JOIN job_execution e USING(execution_id)
                     WHERE e.execution_id IS NULL OR a.shard_id<>e.shard_id);")
[[ "$ready" == 1 ]] || { echo "Invalid leader or shard data. Check docs/启动与建表.md" >&2; exit 1; }

# 应用只能修改业务数据和租约，建表、删除和维护权限保留给初始化账号。
"${client[@]}" "$database" <<SQL
CREATE USER IF NOT EXISTS 'scheduler'@'%' IDENTIFIED BY '$password';
GRANT SELECT,UPDATE ON $database.leader_lease TO 'scheduler'@'%';
GRANT SELECT,UPDATE ON $database.scheduler_shard TO 'scheduler'@'%';
GRANT SELECT,UPDATE,INSERT ON $database.scheduler_node TO 'scheduler'@'%';
GRANT SELECT,UPDATE,INSERT ON $database.scheduler_job TO 'scheduler'@'%';
GRANT SELECT,UPDATE,INSERT ON $database.job_execution TO 'scheduler'@'%';
GRANT SELECT,UPDATE,INSERT ON $database.job_attempt TO 'scheduler'@'%';
GRANT SELECT,UPDATE,INSERT ON $database.job_outbox TO 'scheduler'@'%';
SQL
if [[ "$LITE_MEASURE" == true ]]; then
  "${client[@]}" "$database" -e "GRANT SELECT,INSERT ON $database.benchmark_event TO 'scheduler'@'%'"
fi
if [[ "${LITE_CONSOLE:-false}" == true ]]; then
  reader=$(cat /run/admin-client/password)
  [[ "$reader" =~ ^[a-f0-9]{48}$ ]] || exit 1
  "${client[@]}" "$database" <<SQL
CREATE USER IF NOT EXISTS 'console_reader'@'%' IDENTIFIED BY '$reader';
GRANT SELECT,UPDATE(stopped_at) ON $database.benchmark_batch TO 'scheduler'@'%';
GRANT SELECT ON $database.benchmark_job TO 'scheduler'@'%';
GRANT SELECT,INSERT,UPDATE(acked_at) ON $database.benchmark_delivery TO 'scheduler'@'%';
GRANT EXECUTE ON PROCEDURE $database.register_benchmark TO 'scheduler'@'%';
GRANT EXECUTE ON PROCEDURE $database.clean_benchmark TO 'scheduler'@'%';
GRANT SELECT, INSERT(request_id,file_name,entry_point,size_bytes,sha256,bucket,object_key,created_at),
      UPDATE(status,failure_reason,verification_version) ON $database.program_resource TO 'scheduler'@'%';
GRANT SELECT(resource_id,request_id,file_name,entry_point,size_bytes,status,failure_reason,created_at)
      ON $database.program_resource TO 'console_reader'@'%';
GRANT SELECT,INSERT,UPDATE(collecting,reason) ON $database.attempt_output TO 'scheduler'@'%';
GRANT SELECT,INSERT,UPDATE(status,local_clean,object_clean) ON $database.attempt_file TO 'scheduler'@'%';
GRANT SELECT(execution_id,attempt_no,collecting,reason) ON $database.attempt_output TO 'console_reader'@'%';
GRANT SELECT(execution_id,attempt_no,file_id,kind,file_name,size_bytes,preview,truncated,status,expires_at)
      ON $database.attempt_file TO 'console_reader'@'%';
SQL
  # 按通过结构校验的表逐一授权，避开 MySQL 库级授权中的下划线通配符。
  for table in $("${client[@]}" "$reference" -e 'SHOW TABLES'); do
    [[ "$table" == program_resource || "$table" == attempt_output || "$table" == attempt_file ]] && continue
    "${client[@]}" "$database" -e "GRANT SELECT ON $database.$table TO 'console_reader'@'%'"
  done
  MYSQL_PWD=$reader mysql -hmysql -uconsole_reader "$database" -e 'SELECT COUNT(*) FROM benchmark_batch'
fi
MYSQL_PWD=$password mysql -hmysql -uscheduler "$database" -e 'SELECT COUNT(*) AS shard_count FROM scheduler_shard'
echo "LiteScheduler schema ready"
