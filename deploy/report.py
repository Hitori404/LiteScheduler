"""把每轮清单、结果和采样汇总成 Markdown。保留每秒计数和各轮原始值。"""

import argparse
import json
import statistics
from collections import Counter, defaultdict
from pathlib import Path

shapes = ("uniform", "burst")


def RoundName(iteration, shape, nodes):
    """根据轮次、到期模式和实例数生成采集与报告共用的目录名。"""
    return f"{iteration}-{shape}-{nodes}"


def Read(path):
    """按指定路径读取 UTF-8 JSON。"""
    return json.loads(path.read_text(encoding="utf-8"))


def WindowCounts(rows):
    """从首个原定时间按秒分桶，分别按执行、消息、执行和执行编号去重。"""
    first = min(row["due"] for row in rows)
    byStage = {}
    # 一秒窗口从首个计划时刻开始。秒数超出到期阶段的桶表示排空阶段。
    for stage in ("observed", "sent", "start", "finish"):
        seen = set()
        seconds = Counter()
        # 同一编号首次出现时计入该阶段的一秒窗口。
        for row in rows:
            key = row["message"] if stage == "sent" else row["id"]
            if key not in seen and row[stage] is not None:
                seen.add(key)
                seconds[int((row[stage] - first) // 1000)] += 1
        byStage[stage] = seconds
    return byStage


def Median(rows, field):
    """返回一组实验中指定指标的中位数。"""
    return statistics.median(row[field] for row in rows)


def Range(rows, field):
    """格式化指定指标的中位数及最小到最大范围。"""
    values = [row[field] for row in rows]
    return f"{statistics.median(values):.1f} ({min(values):.1f}–{max(values):.1f})"


def WriteReport(inputs, destination):
    """读取同负载、同镜像的测量目录。任一轮不完整或对账失败时拒绝生成成功报告。"""
    groups = defaultdict(list)
    windows = {}
    details = []
    first = Read(inputs[0] / "environment.json")
    # 每个输入目录都需显式列出分发间隔和轮数，不因目录缺失而漏算失败轮次。
    for directory in inputs:
        env = Read(directory / "environment.json")
        # 拒绝混入其他镜像或负载规模的结果。
        for key in ("count", "rounds", "seconds", "image", "docker", "java", "samplingDelayMs"):
            if env[key] != first[key]:
                raise ValueError(f"环境不同，不能合并 {key}")
        # 按声明的分发间隔逐档收集。
        for delay in env["intervals"]:
            # 预热目录不参与正式统计。
            for iteration in range(1, env["rounds"] + 1):
                # 每一轮都要覆盖均匀到期和同秒突发。
                for shape in shapes:
                    # 确认同一负载具有单、双实例两份结果。
                    for nodes in (1, 2):
                        name = RoundName(iteration, shape, nodes)
                        folder = directory / str(delay) / name
                        summary = Read(folder / "summary.json")
                        if not summary["ok"] or summary["completed"] != first["count"]:
                            raise ValueError(f"对账失败 {folder}")
                        label = f"{delay}/{name}"
                        if label in windows:
                            raise ValueError(f"重复的实验 {label}")
                        windows[label] = WindowCounts(Read(folder / "rows.json"))
                        groups[(delay, shape, nodes)].append(summary)
                        details.append((delay, iteration, shape, nodes, summary))
    lines = [
        "# LiteScheduler 单机压测实测", "",
        f"共 {len(details)} 轮，每轮 {first['count']} 条。均匀组分 {first['seconds']} 秒到期，"
        "突发组同一秒到期。预热、故障和对照组不参与统计。",
        "", f"镜像编号 `{first['image']}`，Docker 版本、逻辑 CPU 数和可用内存字节数为 `{first['docker']}`。"
        f"运行环境为 {first['java'].splitlines()[0]}。",
        "", f"各列给出 {first['rounds']} 轮的中位数，括号内为最小值到最大值。时间单位为毫秒。"
        "每轮按最近秩计算启动延迟分位数。完成速率用成功数除以首个到期至最后完成的秒数，只描述此批任务。",
        "", "| 间隔 | 到期方式 | 实例 | 完成数/秒 | 调度 P99 | 确认 P99 | 启动 P50 | 启动 P95 | 启动 P99 | 排空 |",
        "|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|"
    ]
    # 各组保留范围，防止只报告效果最好的一轮。
    for (delay, shape, nodes), rows in groups.items():
        lines.append(f"| {delay} | {shape} | {nodes} | {Range(rows,'completedPerSecond')} | "
                     f"{Median(rows,'scheduleP99'):.1f} | {Median(rows,'confirmP99'):.1f} | "
                     f"{Median(rows,'startP50'):.1f} | {Median(rows,'startP95'):.1f} | "
                     f"{Range(rows,'startP99')} | {Range(rows,'drainMs')} |")
    lines.extend(["", "## 每轮结果", "",
                  "首条和末条从第一个原定时间算起。排空从最后一批到期时间算起。峰值积压按采样点统计，"
                  "包含已到期但尚未调度的计划。采样连接独立于应用，查询结束后等待 100 毫秒再读。"
                  "实际采样间距包含查询开销。分秒统计见同名 JSON，分别记录首次观察到调度提交、发布确认、首次业务启动和完成数。",
                  "", "| 间隔 | 轮 | 方式 | 实例 | 成功 | 重发 | 重试 | 完成数/秒 | 首条 | 末条 | 启动 P50 | 启动 P95 | 启动 P99 | 峰值积压 | 排空 | 查询 P95 | 采样间距 P95 |",
                  "|---:|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|"])
    # 各轮的输入清单和异常编号保存在原始目录中。
    for delay, iteration, shape, nodes, row in details:
        lines.append(f"| {delay} | {iteration} | {shape} | {nodes} | {row['completed']} | {row['republished']} | "
                     f"{row['retries']} | {row['completedPerSecond']} | {row['firstStartMs']:.1f} | "
                     f"{row['lastStartMs']:.1f} | {row['startP50']:.1f} | {row['startP95']:.1f} | "
                     f"{row['startP99']:.1f} | {row['peakBacklog']} | {row['drainMs']:.1f} | "
                     f"{row['queryP95']:.2f} | {row['sampleGapP95']:.2f} |")
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text("\n".join(lines) + "\n", encoding="utf-8")
    destination.with_suffix(".json").write_text(json.dumps(windows, indent=2), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("inputs", type=Path, nargs="+")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    WriteReport(args.inputs, args.output)
