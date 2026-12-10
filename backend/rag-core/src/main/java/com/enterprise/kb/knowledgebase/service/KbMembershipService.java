package com.enterprise.kb.knowledgebase.service;

import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.knowledgebase.mapper.KbMemberMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 知识库成员权限服务 —— RBAC 与 RAG 检索的衔接点。
 *
 * <p>对外提供"当前用户能看到哪些知识库"，后续阶段会把这个 ID 集合
 * 作为 Milvus 的标量过滤条件下推，实现向量库层面的数据隔离。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbMembershipService {

    private final KbMemberMapper kbMemberMapper;

    /**
     * 查询用户可读的知识库ID（公开的 + 自己拥有的 + 被直接或通过角色授权的）。
     *
     * @param userId 用户ID
     * @return 可读知识库ID列表
     */
    public List<Long> listAccessibleKbIds(Long userId) {
        if (userId == null) {
            return List.of();
        }
        return kbMemberMapper.selectAccessibleKbIds(userId);
    }

    /**
     * 查询用户可写的知识库ID（自己拥有的 + 拥有 WRITE/ADMIN 权限的）。
     *
     * @param userId 用户ID
     * @return 可写知识库ID列表
     */
    public List<Long> listWritableKbIds(Long userId) {
        if (userId == null) {
            return List.of();
        }
        return kbMemberMapper.selectWritableKbIds(userId);
    }

    /**
     * 查询当前登录用户可读的知识库ID。
     *
     * @return 可读知识库ID列表
     */
    public List<Long> listCurrentUserAccessibleKbIds() {
        return listAccessibleKbIds(SecurityUtils.getCurrentUserId());
    }

    /**
     * 判断用户是否可读指定知识库。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     * @return true 表示可读
     */
    public boolean canRead(Long userId, Long kbId) {
        return kbId != null && listAccessibleKbIds(userId).contains(kbId);
    }

    /**
     * 判断用户是否可写指定知识库。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     * @return true 表示可写
     */
    public boolean canWrite(Long userId, Long kbId) {
        return kbId != null && listWritableKbIds(userId).contains(kbId);
    }
}
