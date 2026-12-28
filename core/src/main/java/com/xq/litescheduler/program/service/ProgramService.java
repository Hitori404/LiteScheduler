package com.xq.litescheduler.program.service;

import com.xq.litescheduler.program.ScriptUpload;
import com.xq.litescheduler.program.vo.ProgramResourceVO;

import java.io.IOException;

/** 登记和读取不可变的 Python 脚本，资源编号不暴露实际存储位置。 */
public interface ProgramService {
    /** 按请求编号幂等登记并读回校验。同一编号提交不同内容或文件名时拒绝，临时文件由调用方关闭。 */
    ProgramResourceVO register(ScriptUpload script);

    /** 只取回已就绪且校验通过的脚本。调用方必须关闭返回值，取件失败时清理临时文件。 */
    ScriptUpload fetch(long resourceId) throws IOException;
}
