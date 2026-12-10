package com.enterprise.kb.parse.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.parse.entity.KbDocumentParseDl;

/**
 * 【P2-16】文档解析死信 Mapper。
 *
 * <p>死信表的读写都是"单行按 ID 操作 + 条件查询"，MyBatis-Plus 的 {@link BaseMapper}
 * 已经足够，无需手写 SQL；写入与删除始终与任务表的状态变更在同一个事务里
 * （见 {@code ParseTaskStateService}），因此这里不提供跨表语句。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface KbDocumentParseDlMapper extends BaseMapper<KbDocumentParseDl> {
}
