package com.enterprise.kb.knowledgebase.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-09】知识库计数巡检异常记录。
 *
 * <p>仅在"真实存活行数 / 数据库 doc_count / Redis 计数"三者偏差超过阈值时写入，
 * <b>只增不改</b>，作为偏差历史与告警证据；巡检本身不修改任何计数数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@TableName("kb_count_inspect_record")
public class KbCountInspectRecord {

    /** 主键 */
    @TableId(type = IdType.ASSIGN_ID)
    private Long id;

    /** 知识库ID */
    private Long kbId;

    /** 真实存活文档行数（kb_document，deleted = 0） */
    private Long aliveCount;

    /** 巡检时的数据库 doc_count */
    private Long dbCount;

    /** 巡检时的 Redis 计数；null 表示键不存在或 Redis 不可用 */
    private Long redisCount;

    /** 最大偏差绝对值（与阈值比较） */
    private Long maxDeviation;

    /** 巡检发生时间 */
    private LocalDateTime inspectTime;
}
