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
npx.cmd playwright install chromium
npm.cmd run test:e2e
npm.cmd run dev -- --port 5173 --strictPort
# Ctrl+C 结束开发服务
Pop-Location
```

开发服务将 HTTP 和 SSE 代理到已启动的本机 Admin，页面操作会修改当前数据。常规 Playwright 测试启动临时 Vite，默认跳过真实冒烟。也可用 `PLAYWRIGHT_CHROMIUM_PATH` 指定已安装的 Chromium 可执行文件。

### 真实跨实例冒烟

先确保上述端口空闲。专用项目 `litescheduler-it` 有独立的卷和报告目录，与演示项目占用相同端口，不能同时运行。在已安装 Chromium 的环境中执行以下命令。等待启动成功后再运行测试。

```powershell
.\start.ps1 -TestProject -Rebuild
Push-Location frontend
try {
    $env:PLAYWRIGHT_BASE_URL = 'http://127.0.0.1:8090'
    $env:LITESCHEDULER_LIVE = 'litescheduler-it'
    npm.cmd run test:e2e -- live.spec.ts
} finally {
    Remove-Item Env:PLAYWRIGHT_BASE_URL, Env:LITESCHEDULER_LIVE
    Pop-Location
}
.\stop.ps1 -TestProject
```

测试核对服务端项目标记和 A、B 身份，使用 Admin 托管的页面创建真实模拟任务。正常双实例下管理服务优先转发到 A。测试从 B 观察首次成功，最长等待 95 秒，再经浏览器核对尝试和消息。结束时按返回编号暂停该计划，保留记录。若测试异常中断，请核对 `AC05-` 开头的计划是否已暂停。
