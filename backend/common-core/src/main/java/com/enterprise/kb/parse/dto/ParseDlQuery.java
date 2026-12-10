package com.enterprise.kb.parse.dto;

import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 【P2-16】解析死信分页查询条件（所有字段可空，为空表示不参与过滤）。
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class ParseDlQuery {

    /** 知识库ID（空=全部） */
    private Long kbId;

    /** 文档ID（空=全部） */
    private Long docId;

    /** 创建时间起（含，空=不限） */
    private LocalDateTime startTime;

    /** 创建时间止（含，空=不限） */
    private LocalDateTime endTime;

    /** 页码，从 1 开始 */
    private Long current = 1L;

    /** 每页条数 */
    private Long size = 10L;
}
