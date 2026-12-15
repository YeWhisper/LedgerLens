package cn.ledgerlens.bootstrap;

import org.apache.ibatis.annotations.Mapper;

/** 以零行查询校验部署环境中的表和列。 */
@Mapper
public interface SchemaMapper {
    /**
     * 通过零行查询检查部署环境中的关键业务表和字段是否可访问。
     */
    void check();
}
