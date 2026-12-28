package com.xq.admin.cluster.service;

import com.xq.admin.cluster.Compose.Action;
import com.xq.admin.cluster.Compose.Instance;
import com.xq.admin.cluster.vo.Backlog;
import com.xq.admin.cluster.vo.Cluster;
import com.xq.admin.cluster.vo.Operation;

/** 控制台查询集群或请求实例操作的唯一业务入口。 */
public interface ClusterService {
    /** 独立获取队列和发件箱计数，离线时保留未知值。 */
    Backlog queue();

    /** 首个调度器就绪即返回，不查询 Docker 和数据库。 */
    boolean isWritable();

    /** 汇总本次实例、租约和执行器快照，不可用来源以标记区分。 */
    Cluster cluster();

    /** 接收预配置实例的异步操作。停机和重启必须匹配当前节点，且有其他活跃节点。 */
    Operation submit(Instance target, Action action, String nodeId);
}
