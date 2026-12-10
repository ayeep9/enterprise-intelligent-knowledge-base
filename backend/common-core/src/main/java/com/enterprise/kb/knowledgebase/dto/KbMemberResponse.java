package com.enterprise.kb.knowledgebase.dto;

import com.enterprise.kb.knowledgebase.entity.KbMember;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 知识库成员响应。
 *
 * <p>字段与前端 `types/knowledgebase.ts` 的 `KbMember` 一一对应。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Builder
@Schema(description = "知识库成员信息")
public class KbMemberResponse {

    /** 成员记录ID */
    private final Long id;

    /** 知识库ID */
    private final Long kbId;

    /** 主体类型：USER / ROLE */
    private final String subjectType;

    /** 主体ID（用户ID或角色ID） */
    private final Long subjectId;

    /** 权限级别：READ / WRITE / ADMIN */
    private final String perm;

    /** 授权时间 */
    private final LocalDateTime createTime;

    /**
     * 由实体构建响应。
     *
     * @param entity 成员实体
     * @return 响应对象
     */
    public static KbMemberResponse of(KbMember entity) {
        return KbMemberResponse.builder()
                .id(entity.getId())
                .kbId(entity.getKbId())
                .subjectType(entity.getSubjectType())
                .subjectId(entity.getSubjectId())
                .perm(entity.getPerm())
                .createTime(entity.getCreateTime())
                .build();
    }
}
