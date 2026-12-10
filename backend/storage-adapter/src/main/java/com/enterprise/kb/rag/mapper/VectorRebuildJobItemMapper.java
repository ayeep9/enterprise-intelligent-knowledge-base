package com.enterprise.kb.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.rag.entity.VectorRebuildJobItem;
import org.apache.ibatis.annotations.Mapper;
import org.springframework.stereotype.Repository;

/**
 * 【P5-04】重建任务子项 Mapper。
 *
 * <p>只做单表 CRUD：子项的聚合口径（全局进度 = 各子项之和）放在服务层，
 * 写进 SQL 会让"完成判定"散在 XML 与 Java 两处。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface VectorRebuildJobItemMapper extends BaseMapper<VectorRebuildJobItem> {
}
