package com.xq.litescheduler.program.vo;

/**
 * 脚本登记接口原有的响应字段，不包含存储凭据、对象键或摘要。
 * @param resourceId 十进制字符串，防止前端丢失长整型精度
 * @param fileName 用户提交的单个脚本名
 * @param entryPoint 运行入口，与脚本名一致
 * @param sizeBytes 文件字节数
 * @param status 准备状态
 * @param failureReason 校验失败提示，成功时为空
 */
public record ProgramResourceVO(String resourceId, String fileName, String entryPoint, long sizeBytes,
                                String status, String failureReason) {
}
