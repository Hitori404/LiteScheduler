package com.xq.litescheduler;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;

/** 启动调度器上下文，避免后台分发器领取其他测试准备的消息。 */
@SpringBootTest(properties = "litescheduler.dispatch.enabled=false")
class LiteSchedulerApplicationTests {

    /** 仅验证上下文装配，避免默认测试依赖开发机的数据库地址和凭据。 */
    @MockitoBean
    private DataSource dataSource;

    /** 检查现有应用配置能否启动。无入参，无返回值。 */
    @Test
    @DisplayName("替换真实数据源并关闭消息分发后，应用上下文可正常启动")
    void contextLoads() {
    }

}
