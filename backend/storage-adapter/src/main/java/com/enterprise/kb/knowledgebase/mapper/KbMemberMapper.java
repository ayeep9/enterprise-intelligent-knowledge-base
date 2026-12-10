package com.enterprise.kb.knowledgebase.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.enterprise.kb.knowledgebase.entity.KbMember;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 知识库成员 Mapper —— RBAC 与 RAG 的桥梁。
 *
 * <p>这里的查询结果是「当前用户可见的知识库ID集合」，后续阶段（5/6）会把它
 * 直接下推为 Milvus 的标量过滤条件 {@code kb_id in (...)}，
 * 从向量库层面完成数据隔离，避免"先全量检索再过滤"导致的越权与性能问题。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface KbMemberMapper extends BaseMapper<KbMember> {

    /**
     * 查询用户可见的知识库ID：公开知识库 + 直接授权给该用户的 + 通过角色授权给该用户的。
     *
     * @param userId 用户ID
     * @return 可见知识库ID列表
     */
    @Select("""
            SELECT DISTINCT kb.id
            FROM kb_knowledge_base kb
            WHERE kb.deleted = 0
              AND kb.status = 1
              AND (kb.visibility = 1
                OR kb.owner_id = #{userId}
                OR EXISTS (SELECT 1
                           FROM kb_member m
                           WHERE m.kb_id = kb.id
                             AND m.subject_type = 'USER'
                             AND m.subject_id = #{userId})
                OR EXISTS (SELECT 1
                           FROM kb_member m
                                    JOIN sys_user_role ur ON ur.role_id = m.subject_id
                           WHERE m.kb_id = kb.id
                             AND m.subject_type = 'ROLE'
                             AND ur.user_id = #{userId}))
            """)
    List<Long> selectAccessibleKbIds(@Param("userId") Long userId);

    /**
     * 查询用户可写（WRITE 或 ADMIN）或自己拥有的知识库ID。
     *
     * @param userId 用户ID
     * @return 可写知识库ID列表
     */
    @Select("""
            SELECT DISTINCT kb.id
            FROM kb_knowledge_base kb
            WHERE kb.deleted = 0
              AND kb.status = 1
              AND (kb.owner_id = #{userId}
                OR EXISTS (SELECT 1
                           FROM kb_member m
                           WHERE m.kb_id = kb.id
                             AND m.perm IN ('WRITE', 'ADMIN')
                             AND ((m.subject_type = 'USER' AND m.subject_id = #{userId})
                               OR (m.subject_type = 'ROLE' AND m.subject_id IN
                                   (SELECT ur.role_id FROM sys_user_role ur WHERE ur.user_id = #{userId})))))
            """)
    List<Long> selectWritableKbIds(@Param("userId") Long userId);
}
