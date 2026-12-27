# LiteScheduler 本机控制台

在 Windows PowerShell 中从仓库根目录运行。准备 JDK 21、Node.js（推荐 24.15 或更高的 24.x）、npm、Docker Desktop 的 Linux 容器和支持 `!override` 的 Compose v2。隔离压测需要 Python 3.9 或更高版本。Windows 上依次检查 `py -3` 和 `python`，使用首个满足版本要求的解释器。首次构建需要下载依赖和镜像。

## 启动与停机

```powershell
.\build.ps1
.\start.ps1
# 浏览器打开 http://localhost:8090
.\stop.ps1
```

构建将前端打入独立的 Admin JAR，并生成调度镜像。缺少产物时启动脚本会构建。代码更新后用 `.\stop.ps1` 再运行 `.\start.ps1 -Rebuild`。启动时需要本机 8090、13306、8081 和 8082 端口，增加 C、D、E 时还需 8083 至 8085。Admin 免登录，能管理 Docker 实例，限可信本机使用，勿对外转发。启动失败可检查 `.litescheduler` 下的日志。

默认项目 `litescheduler-console` 使用独立的 Compose 卷，保留基础项目 `litescheduler` 原有数据且不会自动导入。两个项目默认共用 8081、8082 端口，请勿同时启动。控制台叠加配置 `compose.console.yaml` 让 MySQL 监听本机回环地址，初始化时通过 `deploy/batches.sql` 增加批次、任务归属、投递记录表和登记、清理存储过程，创建只读管理账号并调整调度账号授权。计划、历史、队列和凭据保留在命名卷中，报告保存在 `.litescheduler/<项目名>/reports`。停机脚本关闭 Admin 和本项目容器，保留这些数据。勿删除卷或单独重置凭据。

## 资源中心

在「任务管理」和「调度记录」之间打开「资源中心」，选择「上传脚本」。请提交已审核、只用标准库的单个非空 `.py` 文件。文件本身是唯一入口。准备阶段只保存和校验文件，不启动 Python，不解析依赖或检查语法。这里的「可用」表示已核对存储内容。当前没有调度脚本、源码下载、覆盖或删除入口。

### 初始化和升级

- 新库按上面的启动步骤初始化。已有控制台请先停机并备份项目卷，保留项目名和已有凭据，更新代码后执行 `.\start.ps1 -Rebuild`。控制台的 `db-init` 会运行 [programs.sql](deploy/programs.sql)，在现有分片库增建 `program_resource`，检查结构后按 [init.sh](deploy/init.sh) 授权。可重复启动。若遇到 `schema mismatch`，先核对备份、分片结构和索引，勿删卷重建。
- MySQL 保存服务端分配的编号、入口、对象位置、字节数、SHA-256 和准备结果。Admin 只读查询列，无法读取对象键和校验值。core 核验管理凭据，能插入登记和更新准备结果及校验版本。普通调度与压测配置不启用资源接口。
- 控制台通过内网访问单节点 SeaweedFS。程序与依赖、日志、产物分别使用 `lite-programs`、`lite-logs`、`lite-artifacts`。目前 core 只取得程序桶读写凭据。备份时连同数据库保留 `program-data`、`program-store`、`program-client` 卷。不要公开 S3 或 Filer 端口。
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

## 演示路径

- 在「Cron 表达式配置」填入 `0 * * * * *`，带入新建任务，填写名称并保存。按上海时间核对下次整分钟。查看执行记录，从详情按尝试编号进入消息页。已确认发布仅表示消息系统已接收，执行结果看尝试详情。演示完暂停计划，已有执行仍可继续。写入超时先刷新核实。
- 默认启动 A、B。节点页可启停预配置实例，观察 Leader、租约及 16 个分片交接。保留最后一个可用实例。重启会生成新的节点编号。
- 隔离压测单独创建集群，仍会占用宿主机资源。超时至少比到期窗口多 2 秒。当前集群压测与普通任务共享资源，每批最多 500 个计划，建议小规模起步。结束后等待已生成的执行完成并核对报告。保存报告且投递等条件通过后才可手动清理本批明细，清理不可撤销，报告保留。缺测指标不能按零解读。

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

原有模拟任务冒烟从 B 观察首次成功，最长等待 95 秒，再经浏览器核对尝试和消息。结束时按返回编号暂停该计划，保留记录。若测试异常中断，请核对 `AC05-` 开头的计划是否已暂停。
