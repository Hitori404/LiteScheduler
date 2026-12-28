package com.xq.litescheduler.common;

import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import javax.sql.DataSource;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import static org.assertj.core.api.Assertions.assertThat;

/** 用应用实际加载的 XML 检查映射是否完整，默认测试无需连接数据库。 */
@SpringBootTest(properties = "litescheduler.dispatch.enabled=false")
class MapperBindingTest {
    @MockitoBean
    private DataSource dataSource;

    @Test
    @DisplayName("每个自定义 Mapper 方法都有已加载的映射，锁定读和数据库时钟不能被会话缓存")
    void mapsAllStatements(@Autowired SqlSessionFactory factory) {
        Configuration configuration = factory.getConfiguration();
        assertThat(configuration.getLocalCacheScope()).isEqualTo(LocalCacheScope.STATEMENT);
        assertThat(configuration.isCacheEnabled()).isFalse();
        assertThat(configuration.getMapperRegistry().getMappers()).isNotEmpty();
        for (Class<?> mapper : configuration.getMapperRegistry().getMappers()) {
            for (Method method : mapper.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())) {
                    String name = mapper.getName() + "." + method.getName();
                    assertThat(configuration.hasStatement(name)).as("未加载的映射 %s", name).isTrue();
                }
            }
        }
    }
}
