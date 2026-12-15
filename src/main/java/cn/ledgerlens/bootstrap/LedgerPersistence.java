package cn.ledgerlens.bootstrap;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.spring.MybatisSqlSessionFactoryBean;
import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.logging.nologging.NoLoggingImpl;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.type.BaseTypeHandler;
import org.apache.ibatis.type.JdbcType;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/** 独立服务和嵌入式工作台共用映射配置，数据库连接仍由 Spring 事务管理。 */
@Configuration(proxyBeanMethods = false)
@MapperScan(basePackages = "cn.ledgerlens", annotationClass = Mapper.class, sqlSessionFactoryRef = "ledgerSqlSessionFactory")
public class LedgerPersistence {
    @Bean
    public static SqlSessionFactory ledgerSqlSessionFactory(DataSource dataSource) throws Exception {
        var configuration = new MybatisConfiguration();
        // 绑定值包含凭据摘要、估值和原文。即使开启调试日志也不输出 SQL 参数。
        configuration.setLogImpl(NoLoggingImpl.class);
        configuration.setMapUnderscoreToCamelCase(true);
        // 投影记录按列名而非列位置构造，避免同类型字段在调整 SELECT 顺序时被互换。
        configuration.setArgNameBasedConstructorAutoMapping(true);
        configuration.setCallSettersOnNulls(true);
        // 租约、行锁和数据库时钟必须每次查询都由 PostgreSQL 重新判定。
        configuration.setLocalCacheScope(LocalCacheScope.STATEMENT);
        configuration.getTypeHandlerRegistry().register(UUID.class, new UuidHandler());
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        factory.setMapperLocations(new PathMatchingResourcePatternResolver()
            .getResources("classpath*:/cn/ledgerlens/mapper/**/*.xml"));
        return factory.getObject();
    }

    /** UUID 按 PostgreSQL 原生类型传递，避免对索引列做文本转换。 */
    private static final class UuidHandler extends BaseTypeHandler<UUID> {
        @Override
        public void setNonNullParameter(PreparedStatement statement, int index, UUID value, JdbcType type)
            throws SQLException {
            statement.setObject(index, value);
        }

        @Override
        public UUID getNullableResult(ResultSet rows, String name) throws SQLException {
            return rows.getObject(name, UUID.class);
        }

        @Override
        public UUID getNullableResult(ResultSet rows, int index) throws SQLException {
            return rows.getObject(index, UUID.class);
        }

        @Override
        public UUID getNullableResult(CallableStatement statement, int index) throws SQLException {
            return statement.getObject(index, UUID.class);
        }
    }
}
