package com.xq.litescheduler.leader;

/** 扫描时保留的分片编号、分片任期和进程编号。续租和提交时必须全部匹配。 */
public record ShardLease(int shardId, long epoch, String ownerId) {
}
