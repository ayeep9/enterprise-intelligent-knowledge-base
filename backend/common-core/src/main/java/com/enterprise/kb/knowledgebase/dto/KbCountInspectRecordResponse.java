package com.enterprise.kb.knowledgebase.dto;

import com.enterprise.kb.knowledgebase.entity.KbCountInspectRecord;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 【P2-09】巡检异常记录响应。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
public class KbCountInspectRecordResponse {

    /** 记录ID */
    private final Long id;

    /** 知识库ID */
    private final Long kbId;

    /** 真实存活文档行数 */
    private final Long aliveCount;

    /** 数据库 doc_count */
    private final Long dbCount;

    /** Redis 计数；null 表示键不存在或 Redis 不可用 */
    private final Long redisCount;

    /** 最大偏差绝对值 */
    private final Long maxDeviation;

    /** 巡检发生时间 */
    private final LocalDateTime inspectTime;

    /**
     * 由实体构建响应。
     *
     * @param entity 异常记录实体
     * @return 响应对象
     */
    public static KbCountInspectRecordResponse of(KbCountInspectRecord entity) {
        return KbCountInspectRecordResponse.builder()
                .id(entity.getId())
                .kbId(entity.getKbId())
                .aliveCount(entity.getAliveCount())
                .dbCount(entity.getDbCount())
                .redisCount(entity.getRedisCount())
                .maxDeviation(entity.getMaxDeviation())
                .inspectTime(entity.getInspectTime())
                .build();
    }
}
