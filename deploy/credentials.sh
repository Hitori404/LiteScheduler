#!/bin/bash
set -euo pipefail
umask 077
# 每个持久卷只保存对应服务需要的凭据。重启时继续使用同一密码。
for file in /run/db-admin/password /run/db-client/spring.datasource.password /run/mq-client/spring.rabbitmq.password; do
  if [[ ! -s "$file" ]]; then
    openssl rand -hex 24 | tr -d '\n' > "$file.tmp"
    chmod 0444 "$file.tmp"
    mv "$file.tmp" "$file"
  fi
  grep -Eq '^[a-f0-9]{48}$' "$file" || { echo "Credential volume has an invalid file: $file" >&2; exit 1; }
done
