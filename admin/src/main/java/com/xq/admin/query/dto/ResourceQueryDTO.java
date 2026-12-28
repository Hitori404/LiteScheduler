package com.xq.admin.query.dto;

import java.util.UUID;

/**
 * 程序资源分页条件。
 *
 * @param resourceId 正整数资源编号，可空
 * @param fileName 按字面量匹配的文件名片段，可空
 * @param requestId 上传使用的幂等请求编号，可空
 * @param readyOnly 是否仅查询准备完成的脚本，默认否
 * @param page 页码从 1 开始，默认 1
 * @param size 页长 1 至 100，默认 20
 */
public record ResourceQueryDTO(Long resourceId, String fileName, UUID requestId, Boolean readyOnly,
                               Integer page, Integer size) {
    /** 未传筛选与分页参数时恢复原接口的默认值。 */
    public ResourceQueryDTO {
        if (readyOnly == null) {
            readyOnly = false;
        }
        if (page == null) {
            page = 1;
        }
        if (size == null) {
            size = 20;
        }
    }
}
