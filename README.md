# LiteScheduler

LiteScheduler 是一个基于 Java 21 和 Spring Boot 的分布式任务调度系统。你可以用六段 Cron 定时运行 Python 脚本，也可以手动试跑。打开一条执行记录，就能查看消息投递状态、领取任务的节点、每次尝试的日志和生成的文件。

本机控制台默认启动 A、B 两个调度节点。第一次使用时，可以先跑一个模拟任务。执行器只打印任务快照，计划触发、RabbitMQ 投递、任务领取和结果写回都按实际流程运行。

[控制台手册](CONSOLE.md) · [脚本上传 API](CONSOLE.md#本机-admin-api) · [创建与试跑 API](CONSOLE.md#用-admin-api-创建和试跑) · [执行记录与故障恢复](CONSOLE.md#执行记录与故障恢复)

## 启动本机控制台

> [!WARNING]
> Admin 免登录，可以启停本机 Docker 实例。请只在可信的本机环境使用，不要对外转发控制台端口。已有旧版数据时，先阅读[初始化和升级](CONSOLE.md#初始化和升级)。

在 Windows 上准备好以下环境。

- 安装 Git、JDK 21、Node.js 和 npm。仓库推荐 Node.js 24.15 或更新的 24.x 版本。
- 启动 Docker Desktop，使用 Linux 容器和支持 `!override` 的 Docker Compose。
- 确认 Admin 的 `8090`、调度节点的 `8081` 和 `8082`、MySQL 的 `13306` 端口空闲。

在 PowerShell 中克隆仓库并启动控制台。

```powershell
git clone https://github.com/Hitori404/LiteScheduler.git
Set-Location LiteScheduler
.\start.ps1
```

首次启动时，[启动脚本](start.ps1)会调用 [build.ps1](build.ps1) 下载依赖、构建前端、打包 Admin 并构建调度和 Python 运行镜像。看到 `LiteScheduler is ready at http://localhost:8090` 后，打开[本机控制台](http://localhost:8090)。

如果出现 `Object storage unavailable`，仍可运行模拟任务。上传脚本前，先按[运行隔离与排查](CONSOLE.md#运行隔离与排查)检查 `seaweedfs` 和 `program-s3`。Admin 的启动日志在 `.litescheduler/` 下。

## 跟踪第一次定时执行

1. 在「任务管理」打开「Cron 表达式配置」，填入 `0 * * * * *`，点击「带入新建任务」。第一段是秒，这条计划按上海时间在每分钟的第 0 秒触发。
2. 填写任务名称，保留「模拟执行」，点击「保存」。记下任务编号和下次触发时间。
3. 到达触发时间后，点击「查看执行记录」。找到状态为「成功」的记录，打开「详情」查看执行编号、节点和尝试次数。
4. 点击「查看第 1 次消息」。「已确认发布」表示 RabbitMQ 已接收消息。任务是否成功，以执行详情中的结果为准。
5. 回到「任务列表」，点击「暂停」并确认。已生成的执行会继续处理。暂停期间仍可点击「立即执行」单独试跑一次。

## 运行 Python 脚本并下载报表

下面的例子改编自[跨实例测试](frontend/tests/e2e/live.spec.ts)。脚本把收到的参数打印到标准输出，并写入报表。将代码保存为 UTF-8 编码的 `report.py`。

```python
import sys
from pathlib import Path

print(sys.argv[1:])
Path("output/report.csv").write_text(",".join(sys.argv[1:]), encoding="utf-8")
```

1. 在「资源中心」点击「上传脚本」，选择 `report.py` 并确认上传。等状态变为「可用」后，记下资源编号。
2. 在「任务列表」新建任务。填写名称和 `0 0 8 * * *`，即每天上海时间 08:00 触发。选择「Python 脚本」，按资源编号查找并选中脚本。
3. 点击三次「添加参数」。第一项填 `华 东`，第二项留空，第三项填 `--原样`。保存后暂停计划，再点击「立即执行」和「确认执行」。
4. 在执行详情中核对退出码 `0` 和标准输出。文件就绪后下载 `report.csv`，内容应为 `华 东,,--原样`。两个连续的逗号对应第二个空参数。

运行容器使用 Python 3.14，只支持经过审核、仅依赖标准库的单个 `.py` 文件。每次尝试都有独立的 `output/` 目录。默认保留完整日志 7 天、产物 30 天。参数和输出会进入执行记录，请勿写入密钥。

脚本默认尝试 1 次，每次限时 300 秒，包含取件和准备时间。若脚本已发送邮件，但执行器没能确认结果，重试可能导致重复发信。只对能安全重复执行的脚本开启重试。详见 [Python 脚本计划](CONSOLE.md#python-脚本计划)和[日志与产物](CONSOLE.md#按尝试查看日志与下载产物)。

## 一次调度如何完成

[Vue 3 前端](frontend/src/)由 [Admin](admin/) 托管。Admin 用只读账号查询 MySQL，把任务写请求转给就绪的 [core](core/) 节点。调度节点共享 MySQL 和 RabbitMQ，每个节点配有独立的 [Python 运行容器](deploy/runner/)。脚本、日志和产物保存在 SeaweedFS 中。

| 阶段 | 关键行为 |
| --- | --- |
| [选主与分片](core/src/main/java/com/xq/litescheduler/leader/) | 节点通过 MySQL 租约选出 Leader。Leader 按存活节点的容量分配分片，各节点独立续租。 |
| [计划触发](core/src/main/java/com/xq/litescheduler/scheduler/JobClaimTransaction.java) | 持有分片的节点复核租约，在同一事务中推进下次触发时间、写入执行快照和待发消息。任一步失败都会回滚。 |
| [消息分发](core/src/main/java/com/xq/litescheduler/messaging/MessageDispatcher.java) | 分发器从 `job_outbox` 领取已提交的消息，发布到 RabbitMQ 并记录确认结果。 |
| [执行与确认](core/src/main/java/com/xq/litescheduler/executor/RabbitExecutionConsumer.java) | 执行器从共享队列消费消息，在数据库中领取本次尝试，核对处理结果后手动确认消息。 |
| [超时与重试](core/src/main/java/com/xq/litescheduler/controller/RecoveryTransaction.java) | 恢复逻辑复核分片任期、执行状态和尝试编号。重试到期且仍有次数时，在同一事务中递增尝试编号并写入新消息。 |

[表结构](sql/scheduler_job.sql)区分计划、执行和尝试。同一计划每次触发都会生成新的执行编号。重试沿用执行编号和触发时的配置快照，增加尝试编号。排查失败时，可以按执行编号找到这次触发，再逐次对照消息、退出码和日志。

在「集群管理」的「分片分配」页可以查看 16 个分片的归属。要观察分片交接，在空闲的演示集群中保留一个就绪实例，在「调度器节点」页停止另一个实例。原租约到期后，再看哪些分片换了节点。

## 停机与重新构建

在仓库根目录执行 `.\stop.ps1` 关闭 Admin 和控制台容器。停机会保留命名卷中的数据和凭据。更新代码后，先停机，再执行 `.\start.ps1 -Rebuild`。直接运行 Maven 只会打包已有的 `frontend/dist`，不会重新构建页面。

## 开发与验证

在仓库根目录运行以下命令，先测试并构建前端，再验证 `admin` 和 `core` 两个 Maven 模块。

```powershell
Push-Location frontend
npm.cmd ci
npm.cmd test
npm.cmd run build
Pop-Location
.\mvnw.cmd verify
```

依赖真实 MySQL 或 RabbitMQ 的条件测试需要单独启用。浏览器测试与跨实例验证步骤见[控制台手册](CONSOLE.md#开发与验证)。

「压测中心」支持隔离环境和当前集群两种模式。隔离压测需要本机 Python 3.9 或更高版本。当前集群压测会与普通任务共享资源，详见[演示路径](CONSOLE.md#演示路径)。
