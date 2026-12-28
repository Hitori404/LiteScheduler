package com.xq.litescheduler.execution.service;

import com.xq.litescheduler.api.AttemptOutput;

import java.util.List;

/** 在调用方完成授权后读取已登记的程序日志和产物。 */
public interface AttemptOutputService {
    /** 按尝试号返回指定执行的输出，保留仍在收集、没有文件的尝试。 */
    List<AttemptOutput> listOutputs(long executionId);
}
