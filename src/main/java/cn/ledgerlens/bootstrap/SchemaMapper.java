package cn.ledgerlens.bootstrap;

import org.apache.ibatis.annotations.Mapper;

/** 以零行查询校验部署环境中的表和列。 */
@Mapper
public interface SchemaMapper {
    void check();
}
