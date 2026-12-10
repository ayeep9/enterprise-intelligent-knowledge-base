package com.enterprise.kb.rag.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.rag.entity.VectorRebuildJobRecord;
import org.apache.ibatis.annotations.Mapper;
import org.springframework.stereotype.Repository;

/**
 * 【P5-03】向量重建任务账本 Mapper。
 *
 * <p>只做单表 CRUD，进度回算与状态机留在服务层——那里才好写单测。</p>
 *
 * @author 企业智能知识库项目组
 */
@Mapper
@Repository
public interface VectorRebuildJobMapper extends BaseMapper<VectorRebuildJobRecord> {
}
