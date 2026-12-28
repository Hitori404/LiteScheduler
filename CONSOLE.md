# LiteScheduler 本机控制台

在 Windows PowerShell 中从仓库根目录运行。准备 JDK 21、Node.js（推荐 24.15 或更高的 24.x）、npm、Docker Desktop 的 Linux 容器和支持 `!override` 的 Compose v2。隔离压测需要 Python 3.9 或更高版本。Windows 上依次检查 `py -3` 和 `python`，使用首个满足版本要求的解释器。首次构建需要下载依赖和镜像。

## 启动与停机

```powershell
.\build.ps1
.\start.ps1
# 浏览器打开 http://localhost:8090
.\stop.ps1
```

构建将前端打入独立的 Admin JAR，并生成调度镜像和 Python 运行镜像。缺少产物时启动脚本会构建。代码更新后用 `.\stop.ps1` 再运行 `.\start.ps1 -Rebuild`。启动时需要本机 8090、13306、8081 和 8082 端口，增加 C、D、E 时还需 8083 至 8085。Admin 免登录，能管理 Docker 实例，限可信本机使用，勿对外转发。启动失败可检查 `.litescheduler` 下的日志。

默认项目 `litescheduler-console` 使用独立的 Compose 卷，保留基础项目 `litescheduler` 原有数据且不会自动导入。两个项目默认共用 8081、8082 端口，请勿同时启动。控制台叠加配置 `compose.console.yaml` 让 MySQL 监听本机回环地址，初始化时通过 `deploy/batches.sql` 增加批次、任务归属、投递记录表和登记、清理存储过程，创建只读管理账号并调整调度账号授权。计划、历史、队列和凭据保留在命名卷中，报告保存在 `.litescheduler/<项目名>/reports`。停机脚本关闭 Admin 和本项目容器，保留这些数据。勿删除卷或单独重置凭据。

## 资源中心

在「任务管理」和「调度记录」之间打开「资源中心」，选择「上传脚本」。请提交已审核、只用标准库的单个非空 `.py` 文件。文件本身是唯一入口。准备阶段只保存和校验文件。这里的「可用」表示已核对存储内容，执行时才检查语法。当前没有源码下载、覆盖或删除入口。

### 初始化和升级

- 新库使用 [scheduler_job.sql](sql/scheduler_job.sql)。已有分片库先停掉**所有共用队列的实例**，核对未完成的尝试，备份数据库、消息队列、凭据、对象卷和报告。保留项目名和原凭据，统一升级 Admin、core 和运行镜像，再执行 `.\start.ps1 -Rebuild`。启用程序前确认队列中没有旧消费者。
- `db-init` 发现结构差异时，先复制空表结构试跑 [upgrade-execution.sql](deploy/upgrade-execution.sql) 和适用的控制台脚本。列、索引和执行约束与新库一致才升级原库，完成后再次核对并按 [init.sh](deploy/init.sh) 授权。旧记录保留模拟执行和 3 次上限。每张表的 DDL 单独提交，中断后可重跑。若遇到 `schema mismatch`，先核对备份和实际结构，勿删卷重建。
- 核对历史计划、尝试、压测报告和原资源后，先用无副作用脚本试跑。需要回退时停止全部实例，先保存升级后新增数据，由维护者从同一时间点的备份恢复全套数据和对应旧镜像。旧版不能安全解释手动触发及程序快照，禁止混跑或直接用旧版消费升级后积压的消息。
- MySQL 保存服务端分配的编号、入口、对象位置、字节数、SHA-256 和准备结果。Admin 只读查询列，无法读取对象键和校验值。core 核验管理凭据，能插入登记和更新准备结果及校验版本。普通调度与压测配置不启用资源接口。
- 控制台通过内网访问单节点 SeaweedFS。程序与依赖、日志、产物分别使用 `lite-programs`、`lite-logs`、`lite-artifacts`。core 只获这三个桶的读写权限。备份时连同数据库保留 `program-data`、`program-store`、`program-client` 和使用中的 `stage-a` 至 `stage-e` 卷。不要公开 S3 或 Filer 端口。
- 默认上限为 100 MiB（104857600 字节），按实际读取的字节数判断。在启动前可用 `$env:LITE_PROGRAM_MAX_BYTES = '52428800'` 将每次上传限制为 50 MiB。各节点使用同一设置。core 流式写入临时文件，上传结束后清理，请为并发上传预留临时磁盘空间。

### 本机 Admin API

下例从当前目录读取 `report.py`。每次主动上传生成新的请求编号，同名文件可分别登记。请保留编号，直至确认准备结果。

```powershell
$api = 'http://127.0.0.1:8090/api/resources'
$requestId = [guid]::NewGuid().ToString()
$file = Get-Item -LiteralPath .\report.py
$name = [uri]::EscapeDataString($file.Name)
$url = "${api}?requestId=$requestId&fileName=$name"
$saved = Invoke-RestMethod -Method Post -Uri $url -ContentType 'application/octet-stream' -InFile $file.FullName
$saved
Invoke-RestMethod "${api}?resourceId=$($saved.resourceId)"
Invoke-RestMethod "${api}?fileName=$name&page=1&size=20"
```

查询支持文件名包含匹配、资源编号或请求编号精确匹配，返回 `items`、`total`、`page`、`size`。资源编号 `resourceId` 为十进制字符串，客户端请原样传递。HTTP 200 时仍需查看 `status`。只有 `READY` 可用，`PREPARING` 表示正在准备，`FAILED` 的原因见 `failureReason`。无效文件返回 400，超限返回 413，同一请求编号换用其他文件返回 409，没有就绪实例时写入返回 503。

响应丢失时先用 `Invoke-RestMethod "${api}?requestId=$requestId"` 核对登记。未找到、准备中断或存储故障恢复后，可沿用原 `$url` 和原文件重发 POST。core 检查登记和原对象，缺失时才尝试条件写入。页面在同一标签页保存待核对的请求编号，可用「核对上次上传」重新选择原文件。「改为新提交」将申请独立资源。

## Python 脚本计划

在「任务管理」新建或编辑普通任务，选「Python 脚本」，按文件名或编号查找已核验的资源。在「资源中心」点「查看引用计划」可同时看到启用和暂停的计划。同名上传产生新编号，需要在计划里显式切换。只改名称、资源、参数或策略会保留下次触发时间。改动不会替换已排队执行和后续重试中的快照。

- 上海时间的六段 Cron `0 0 8 * * *` 表示每天 08:00。暂停后已生成的执行继续处理，恢复从未来首个触发点开始。
- 普通计划暂停期间也可「立即执行」。执行单独排队，不改变计划。相同计划和请求编号返回同一次执行。响应未知时在同一标签页选择「用原请求重试」。新编号会另起一次执行。
- 参数逐项传入 `sys.argv[1:]`，支持空字符串和中文，保留空格与顺序。字符串数组的 JSON 编码上限为 64 KiB，不能含 NUL。参数能在详情中看到，勿填密钥。平台不展开变量，不传入平台环境、执行编号或时间。
- 从领取起默认最多 300 秒，包含取件、校验、准备和脚本运行。每次尝试结束后清理进程树及私有目录。可用相对路径读写临时文件。原文件名超过 Linux 单个文件名的字节限制时，运行目录使用 `entry.py`，登记名和脚本内容保持不变。程序可向 `output` 子目录写入报表。不安装依赖或接收 ZIP。
- 默认尝试 1 次。可选择共 2 或 3 次，含首次。仅为能安全重复执行的脚本开启重试。退出码非零、超时、临时取件故障按快照重试。文件明确缺失、校验失败或入口无效时不会运行脚本。脚本已发信但结果未确认时，下一次尝试可能重复发信。
- 在执行详情核对触发来源、脚本编号、参数、节点、执行器、起止时间和退出码。尝试总耗时从领取算到写回结果，运行耗时只计 Python 进程。退出码 0 表示成功。无法确认进程结果时保留空值，可核对领取时间、结束时间与错误。立即重试只提前下次允许重试的时间。只有排队和等待重试时可取消。

### 用 Admin API 创建和试跑

以下示例使用上一步已登记的 `$saved.resourceId`，只对经过审核且可以安全试跑的脚本执行。可先上传一个只检查参数的示例脚本。

```python
import sys

if sys.argv[1:] != ["华 东", "", "--日报"]:
    raise SystemExit(2)
```

```powershell
$admin = 'http://127.0.0.1:8090/api'
$plan = @{
    jobName = '日报'
    cronExpression = '0 0 8 * * *'
    executionMode = 'PYTHON'
    resourceId = [string]$saved.resourceId
    arguments = @('华 东', '', '--日报')
    timeoutSeconds = 300
    maxAttempts = 1
}
$json = [Text.Encoding]::UTF8.GetBytes(($plan | ConvertTo-Json -Compress))
$job = Invoke-RestMethod -Method Post -Uri "$admin/scheduler/jobs" -ContentType application/json -Body $json
$request = @{ requestId = [guid]::NewGuid().ToString(); version = $job.version } | ConvertTo-Json
$run = Invoke-RestMethod -Method Post -Uri "$admin/scheduler/jobs/$($job.jobId)/run-now" -ContentType application/json -Body $request
Invoke-RestMethod "$admin/executions/$($run.executionId)"
Invoke-RestMethod "$admin/jobs?resourceId=$($saved.resourceId)"
```

| 路径（均以 `/api` 开头） | 规则 |
| --- | --- |
| `GET /resources?readyOnly=true`、`GET /jobs?resourceId=…` | 分页查询可用脚本或引用计划。编号用十进制字符串传递，前端无损解析大整数 |
| `POST /scheduler/jobs`、`PUT /scheduler/jobs/{id}` | 创建时省略执行方式使用模拟。更新带 `version`、名称和 Cron，省略的程序配置保持不变。显式改为 `SIMULATED` 可解除绑定 |
| `POST /scheduler/jobs/{id}/pause`、`/resume` | 传入当前 `version`。状态或版本冲突返回 409，需重新核对 |
| `POST /scheduler/jobs/{id}/run-now` | `requestId` 使用 UUID，首次请求可带所见版本。传输中断用原请求重发。返回 `executionId`。压测计划拒绝立即执行 |
| `GET /executions/{id}`、`GET /scheduler/executions/{id}` | 分别读取数据库和调度实例。时间为 UTC，界面按上海时间显示。`MANUAL` 使用受理时间 `triggeredAt`，`scheduledTime` 为空，不计调度延迟 |
| `POST /executions/{id}/retry-now`、`POST /scheduler/executions/{id}/cancel` | 重试传 `expectedAttempt`，取消无需请求体。冲突时刷新状态 |

### 运行隔离与排查

控制台每个实例配一个 Linux 运行容器，单容器一次只处理一个脚本。多个空闲节点可并行。core 取回私有对象，按登记大小和 SHA-256 核对后通过本机专用 Unix 套接字提交。脚本使用 Python 3.14 隔离模式，以非特权用户运行。容器限 1 CPU、512 MiB 内存、64 个进程，`/work` 是 256 MiB 临时文件系统。请对脚本做人工审核，仅在可信本机使用。

容器启动时在自身网络命名空间配置 nftables，随后移除网络管理能力。只接入独立出站网络，不挂载 Docker 套接字或平台凭据。允许 Docker 内置 DNS 和公网 IPv4，禁止回环、私网、链路本地和 IPv6 等目标。若域名被本机代理解析成 `198.18.0.0/15` 等保留地址，也会被拒绝。部署前核对 DNS、网络策略和容器内核支持。

没有已就绪的运行容器时，程序消息保留原编号延后投递，不消耗尝试。检查对应 `runner-a` 至 `runner-e`、通信卷及 `program-s3` 的状态。模拟任务不依赖脚本取件。执行器失联或超过最后确认的租约期限，运行容器回收进程树。分片交接只影响后续调度，已有执行租约仍然有效。

启动脚本会单独尝试启动对象存储。如果出现 `Object storage unavailable`，仍可使用模拟任务和压测。此时上传可能失败，已领取程序的临时取件故障会消耗本次尝试。检查 `seaweedfs` 和 `program-s3` 后，可只恢复存储。使用 `-TestProject` 时把项目名换成 `litescheduler-it`。

```powershell
docker compose -p litescheduler-console -f compose.yaml -f compose.console.yaml up -d --wait program-s3
```

## 按尝试查看日志与下载产物

在「调度记录」打开执行详情，按尝试查看标准输出、标准错误与运行产物。两路日志分别预览末尾 64 KiB，UTF-8 字符跨越窗口起点时略去开头的残缺字符。页面按纯文本展示，完整日志下载保留原始字节。脚本参数、输出和文件名会进入历史记录，请勿写入密钥。

每次尝试使用空的 `output`。仅收集进程退出后留在原目录及其子目录中的普通文件。源码、目录外的临时文件、链接和特殊文件不收集。失败尝试的报表标为「不完整」。以下变量在启动前设置，均为正整数，各节点使用相同设置。

| 变量 | 默认值 | 作用 |
| --- | ---: | --- |
| `LITE_ARTIFACT_BYTES` | 104857600 | 本次尝试所有产物的总字节上限，不含两路日志 |
| `LITE_ARTIFACT_FILES` | 1000 | 产物个数上限。总量或数量超限时不发布这一批产物，仍尝试保存日志 |
| `LITE_LOG_DAYS` | 7 | 从尝试结束起保留完整日志的天数 |
| `LITE_ARTIFACT_DAYS` | 30 | 从尝试结束起保留产物的天数 |

工作区仍受 256 MiB 临时文件系统和容器内存限制，源码、临时文件、日志和产物共同占用。调高产物限额前先评估容量。下载时 core 在临时盘逐字节校验长度和 SHA-256，再通过 Admin 流式返回。为同时下载的原件预留空间。

### Admin 文件接口

`GET /api/scheduler/executions/{id}` 经管理凭据查询实例，`GET /api/executions/{id}` 由 Admin 只读查询数据库。按 `outputs[].attemptNo` 对应 `attempts[]`。旧记录可无清单。实例离线时仍能查看结果、清单和预览，下载需至少一个可用实例及可读的私有存储。

仅用清单内的编号下载。以下示例在本机 PowerShell 读取指定尝试，按文件编号保存，避免同名报表互相覆盖。

```powershell
$id = Read-Host '执行编号'
$attempt = [int](Read-Host '尝试编号')
$api = "http://127.0.0.1:8090/api/executions/$id"
$output = (Invoke-RestMethod $api).outputs | Where-Object attemptNo -eq $attempt
foreach ($file in $output.files) {
    if ($file.status -eq 'READY') {
        $fileId = $file.fileId
        Invoke-WebRequest "$api/attempts/$attempt/files/$fileId" -OutFile "$id-$attempt-$fileId.bin"
    }
}
```

core 拒绝无管理凭据的下载。接口不接受对象键等附加参数。归属不符返回 404，未就绪或校验失败返回 409，过期返回 410。存储暂时不可读时稍后再试。不要把浏览器、脚本接入存储网络或为其配置凭据。

### 故障恢复与清理

- 新库和升级均由 `db-init` 执行 [programs.sql](deploy/programs.sql)，新增 `attempt_output` 和 `attempt_file`。按上文统一停机、备份和升级。保留项目名和节点对应关系。每个 runner 与配对 core 独占一个 `stage-<字母>` 持久卷。脚本无权进入卷目录。
- `collecting` 表示尚在等待收集完成。程序结束后若显示 `PENDING`，详情页会继续刷新。检查原卷挂载、剩余空间、`seaweedfs` 和 `program-s3`。原节点恢复并挂回原卷后，core 先核对登记及原对象，只对缺失对象尝试条件上传，读回校验匹配才改为 `READY`。补传不重新执行程序，不改变重试次数。
- 暂存空间不足时先释放无关占用，保留已登记的原件。未能写入暂存卷的内容在工作目录清理后无法自动重建。校验失败显示 `DAMAGED`，请核对备份与登记，避免用同名文件覆盖。
- 原卷暂时离线时保持待传，其他节点不读取它的文件。若确认整卷及其备份均已永久丢失，由维护者核对原卷标识、执行及尝试，备份数据库后仅对这些 `attempt_output` 行将 `volume_lost` 设为 1。调度账号无此更新权限。已登记的文件仍会逐一核对 OSS，可用的原件会恢复下载。仅在确认原卷无原件且对象不存在时标为 `LOST`。存储不可达时继续等待。
- 到期即不可下载。后台清理对象和原卷副本，离线期间的清理在恢复后继续。重启、补传和后续尝试不延长既有期限。脚本、结果、两路预览、文件名、大小和 `EXPIRED` 标记仍保留。

## 演示路径

- 在「Cron 表达式配置」填入 `0 * * * * *`，带入新建任务，填写名称并保存。按上海时间核对下次整分钟。查看执行记录，从详情按尝试编号进入消息页。已确认发布仅表示消息系统已接收，执行结果看尝试详情。演示完暂停计划，已有执行仍可继续。写入超时先刷新核实。
- 默认启动 A、B。节点页可启停预配置实例，观察 Leader、租约及 16 个分片交接。保留最后一个可用实例。重启会生成新的节点编号。
- 隔离压测单独创建集群，仍会占用宿主机资源。超时至少比到期窗口多 2 秒。当前集群压测与普通任务共享资源，每批最多 500 个计划，建议小规模起步。结束后等待已生成的执行完成并核对报告。保存报告且投递等条件通过后才可手动清理本批明细，清理不可撤销，报告保留。缺测指标不能按零解读。

## 执行记录与故障恢复

- **单计划翻页。** 只按计划编号查询并包含全部执行时，控制台优先请求 `GET /api/scheduler/jobs/{jobId}/executions`。实例不可用时，控制台改用 `GET /api/jobs/{jobId}/executions`，由 Admin 通过只读账号续查。两者都按执行编号倒序，使用 `limit` 和上一页末项 `beforeExecutionId`。例如末项是 81，即使新增了执行 101，下一页仍从小于 81 的记录开始。带状态、时间等筛选的列表继续由 `GET /api/executions` 分页。
- **可写状态。** 任务页和执行记录页通过 `GET /api/cluster/writable` 查询是否有就绪实例。Admin 找到首个就绪实例便停止探测，无需调用 Docker 或汇总执行器历史。提交前网关重新选点，写请求响应丢失时不自动重发。停止实例仍需单独核对节点身份和其他可用实例。
- **业务重试。** [BusinessRetry](core/src/main/java/com/xq/litescheduler/execution/BusinessRetry.java) 统一判断失败后是否仍有尝试机会。立即重试校验用户看到的尝试编号，只提前下次重试时间。[恢复控制器](core/src/main/java/com/xq/litescheduler/controller/RecoveryTransaction.java) 在事务中复核分片任期、当前尝试与到期时间，再一起提交递增的尝试编号和新的待发消息。

## 开发与验证

根目录的 [父 POM](pom.xml) 统一管理 Java 21、Spring Boot 和依赖版本。两个模块分别打包为可独立启动的 Spring Boot 应用。

| 模块 | 职责 | 构建产物 |
| --- | --- | --- |
| [admin](admin/pom.xml) | 托管前端、查询数据库、通过 HTTP 调用调度节点 | `admin/target/admin.jar` |
| [core](core/pom.xml) | 提供任务 API，负责调度、消息分发、执行和恢复 | `core/target/core.jar` |

在根目录运行 Maven 可同时验证两个模块，也可用 `-pl` 选择一个模块。Maven 直接使用已有的 `frontend/dist`，不会执行 npm。首次构建控制台或更新页面后，请运行 `.\build.ps1` 生成最新前端资源并打包。

```powershell
.\mvnw.cmd verify
.\mvnw.cmd -pl admin test
.\mvnw.cmd -pl core test
```

单独开发和测试前端时，在根目录执行以下命令。

```powershell
Push-Location frontend
npm.cmd ci
npm.cmd test
npm.cmd run build
npx.cmd playwright install chromium
npm.cmd run test:e2e
npm.cmd run dev -- --port 5173 --strictPort
# Ctrl+C 结束开发服务
Pop-Location
```

开发服务将 HTTP 和 SSE 代理到已启动的本机 Admin，页面操作会修改当前数据。常规 Playwright 测试启动临时 Vite，默认跳过真实冒烟。也可用 `PLAYWRIGHT_CHROMIUM_PATH` 指定已安装的 Chromium 可执行文件。

### 真实跨实例冒烟

可先用独立临时卷验证升级、重复启动和列级权限。测试占用本机 13306，结束后清理本次测试项目。

```powershell
$env:LITE_COMPOSE_IT = '1'
try {
    py -3 -m unittest discover -s deploy -p test_console.py -v
} finally {
    Remove-Item Env:LITE_COMPOSE_IT
}
```

先确保上述端口空闲。专用项目 `litescheduler-it` 有独立的卷和报告目录，与演示项目占用相同端口，不能同时运行。在已安装 Chromium 的环境中执行以下命令。等待启动成功后再运行测试。

```powershell
.\start.ps1 -TestProject -Rebuild
Push-Location frontend
try {
    $env:PLAYWRIGHT_BASE_URL = 'http://127.0.0.1:8090'
    $env:LITESCHEDULER_LIVE = 'litescheduler-it'
    npm.cmd run test:e2e -- live.spec.ts
    py -3 -m unittest discover -s ../deploy -p test_programs.py -v
} finally {
    Remove-Item Env:PLAYWRIGHT_BASE_URL, Env:LITESCHEDULER_LIVE
    Pop-Location
}
.\stop.ps1 -TestProject
```

Playwright 核对服务端项目标记和 A、B 身份，使用 Admin 托管的页面登记脚本、按编号查找、重发请求并验证绕过 Admin 会被拒绝。Python 测试要求默认上传上限，检查无效文件、并发重发、同名独立登记、私有对象内容、匿名访问以及分块上传恰好 100 MiB 和多 1 字节的边界。测试资源保留在专用卷中，每次运行会增加约 100 MiB 数据。

脚本冒烟用已登记的编号创建日报，暂停后手动执行，核对参数、退出码、两个实例和只读查询，验证两路预览、完整日志、报表下载和错误归属。原有模拟任务冒烟从 B 观察首次成功，最长等待 95 秒，再经浏览器核对尝试和消息。结束时按返回编号暂停该计划，保留记录。若测试异常中断，请检查 `AC05-` 和 `试跑-` 开头的计划。

### 文件故障回归

在仓库根目录用临时 Linux 容器运行收集测试。测试覆盖同名目录替换、预置文件与链接、两路日志、产物边界和模拟空间不足。

```powershell
docker run --rm --network none --read-only --tmpfs /tmp:rw,size=200m --mount "type=bind,src=$PWD/deploy,dst=/tests,readonly" -w /tests python:3.14-slim-bookworm python -B -m unittest test_output -v
```

`FileDeliveryTests` 需要显式启用 `-Dcluster.test.mysql=true` 并事先配置独立的空 MySQL 测试库，包含控制台表。用例通过本地 HTTP 服务模拟对象存储中断、上传响应丢失和内容损坏，检查晚到的失败尝试、卷标识变化和到期清理。勿对演示或生产数据运行条件测试。

### 验证脚本隔离

在上述专用项目启动后、停机前，从仓库根目录运行。用独立容器和临时套接字执行 [test_runner.py](deploy/test_runner.py)，不向在线运行容器提交测试。DNS 用例只解析同网络的 `runner-a`。脚本用例检查参数、目录、权限、不可用入口、截止时间和子进程回收。

```powershell
$probe = docker run --rm -d --network litescheduler-it_egress --read-only `
    --tmpfs /run/lite:rw,size=1m --tmpfs /stage:rw,size=2m --tmpfs /work:rw,nosuid,nodev,noexec,size=256m `
    --cap-drop ALL --cap-add NET_ADMIN --cap-add SETPCAP --cap-add KILL --cap-add SETUID `
    --cap-add SETGID --cap-add CHOWN --cap-add DAC_OVERRIDE --security-opt no-new-privileges `
    --ipc none --memory 512m --cpus 1 --pids-limit 64 litescheduler-it:runner
if ($LASTEXITCODE) { throw 'Runner startup failed' }
$oldEncoding = $OutputEncoding
try {
    docker exec $probe sh -ec 'for i in 1 2 3 4 5; do test -S /run/lite/runner.sock && exit 0; sleep 1; done; exit 1'
    if ($LASTEXITCODE) { throw 'Runner socket not ready' }
    $OutputEncoding = [Text.UTF8Encoding]::new($false)
    Get-Content deploy/test_runner.py -Encoding UTF8 -Raw | docker exec -i --user 10001:10001 `
        -e LITE_RUNNER_IT=1 -e LITE_RUNNER_SMALL_STAGE=1 -e LITE_RUNNER_DNS_NAME=runner-a $probe python - -v
    if ($LASTEXITCODE) { throw 'Runner tests failed' }
} finally {
    $OutputEncoding = $oldEncoding
    docker stop --timeout 3 $probe
}
```

跨主机验收还需两个独立启动的 Linux 主机，共用隔离数据库、队列与私有对象存储。由 A 上传脚本并确认可用，关闭 A。B 不共享工作目录，在 B 启动消费者并触发该资源。对同一消息重发并中断消费连接，核对测试计数服务的唯一启动标记、实际运行容器、执行器编号、消息与尝试记录。切勿对生产队列执行这些故障测试。
