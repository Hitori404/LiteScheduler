#!/bin/bash
set -euo pipefail
umask 077
# 每个持久卷只保存对应服务需要的凭据。重启时继续使用同一密码。
files=(/run/db-admin/password /run/db-client/spring.datasource.password /run/mq-client/spring.rabbitmq.password)
if [[ "${LITE_CONSOLE:-false}" == true ]]; then
  files+=(/run/db-client/console.token /run/admin-client/password)
  files+=(/run/program-client/litescheduler.programs.access-key /run/program-client/litescheduler.programs.secret-key)
fi
for file in "${files[@]}"; do
  if [[ ! -s "$file" ]]; then
    openssl rand -hex 24 | tr -d '\n' > "$file.tmp"
    chmod 0444 "$file.tmp"
    mv "$file.tmp" "$file"
  fi
  grep -Eq '^[a-f0-9]{48}$' "$file" || { echo "Credential volume has an invalid file: $file" >&2; exit 1; }
done

if [[ "${LITE_CONSOLE:-false}" == true ]]; then
  access=$(cat /run/program-client/litescheduler.programs.access-key)
  secret=$(cat /run/program-client/litescheduler.programs.secret-key)
  cat > /run/program-store/s3.json.tmp <<JSON
{"identities":[{"name":"programs","credentials":[{"accessKey":"$access","secretKey":"$secret"}],
 "actions":["Read:lite-programs","Write:lite-programs","Read:lite-logs","Write:lite-logs","Read:lite-artifacts","Write:lite-artifacts"]}]}
JSON
  chmod 0400 /run/program-store/s3.json.tmp
  mv /run/program-store/s3.json.tmp /run/program-store/s3.json
fi
