package com.enterprise.kb.knowledgebase.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.document.service.DocumentDeletionService;
import com.enterprise.kb.knowledgebase.dto.KbMemberRequest;
import com.enterprise.kb.knowledgebase.dto.KbMemberResponse;
import com.enterprise.kb.knowledgebase.dto.KnowledgeBaseRequest;
import com.enterprise.kb.knowledgebase.dto.KnowledgeBaseResponse;
import com.enterprise.kb.knowledgebase.entity.KbMember;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KbMemberMapper;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.enterprise.kb.knowledgebase.store.DocCountRedisStore;
import com.enterprise.kb.rbac.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * 知识库服务（阶段10 补齐，关闭遗留项 F-1）。
 *
 * <p><b>为什么到阶段10 才补</b>：阶段2 只建了实体/Mapper/成员权限服务（"权限下推"是当时的目标），
 * 阶段9 做前端时才发现"复用已有接口"与"知识库页要能创建/删除/管成员"无法同时成立，
 * 当时用 mock + 接口契约过渡，本阶段按契约补齐。</p>
 *
 * <p><b>三处刻意的复用（不新造能力）</b>：</p>
 * <ol>
 *     <li><b>可见范围</b>直接复用 {@link KbMembershipService#listCurrentUserAccessibleKbIds()}，
 *         不重写"公开的 + 自己拥有的 + 被授权的"这套 SQL——越权判断只能有一处实现；</li>
 *     <li><b>可写判断</b>复用 {@link KbMembershipService#canWrite}；</li>
 *     <li><b>删除级联</b>复用 {@link DocumentDeletionService#deleteDocument}：对象存储、切片、向量清理
 *         与文档计数都在那里做过了，这里逐个文档调用即可。若自己写一遍级联，
 *         迟早会漏掉其中一环（最典型的是漏掉向量库清理，留下永远查不到也删不掉的脏向量）。</li>
 * </ol>
 *
 * <p><b>权限边界</b>（与前端页面按钮显隐一一对应）：</p>
 * <ul>
 *     <li>列表：可见即可读；</li>
 *     <li>修改：owner 或 WRITE/ADMIN 成员；</li>
 *     <li>删除：<b>仅 owner</b>（删除会连带清空文档与向量，属于不可逆操作）；</li>
 *     <li>成员管理：owner 或 ADMIN 成员（含通过角色授予的 ADMIN）。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KnowledgeBaseService {

    /** 可见性：私有（仅成员可见） */
    private static final int VISIBILITY_PRIVATE = 0;

    /** 状态：正常 */
    private static final int STATUS_ENABLED = 1;

    /**
     * 逻辑删除标记值，与 {@code mybatis-plus.global-config.db-config.logic-delete-value} 保持一致。
     *
     * <p>删除时用一条显式 UPDATE 同时写入 {@code deleted} 与 {@code delete_time}，
     * 保证"删除标记"与"删除时间"不会出现半个状态。</p>
     */
    private static final int LOGIC_DELETED = 1;

    private final KnowledgeBaseMapper knowledgeBaseMapper;
    private final KbMemberMapper kbMemberMapper;
    private final KbDocumentMapper documentMapper;
    private final SysUserMapper sysUserMapper;
    private final KbMembershipService kbMembershipService;
    private final DocumentDeletionService documentDeletionService;

    /** 【P2-07】文档计数 Redis 存储：查询侧优先读它，缺失时降级读数据库 */
    private final DocCountRedisStore docCountRedisStore;

    /**
     * 查询当前用户可见的知识库。
     *
     * @return 知识库列表（更新时间倒序）
     */
    public List<KnowledgeBaseResponse> listMine() {
        List<Long> accessibleIds = kbMembershipService.listCurrentUserAccessibleKbIds();
        if (accessibleIds.isEmpty()) {
            return List.of();
        }
        return knowledgeBaseMapper.selectList(Wrappers.<KnowledgeBase>lambdaQuery()
                        .in(KnowledgeBase::getId, accessibleIds)
                        .orderByDesc(KnowledgeBase::getUpdateTime))
                .stream()
                // 【P2-07】文档计数优先取 Redis（异步累加的最新值）；Redis 无计数时回退数据库值
                .map(base -> KnowledgeBaseResponse.of(base,
                        docCountRedisStore.current(base.getId())
                                .map(Long::intValue)
                                .orElse(null)))
                .toList();
    }

    /**
     * 创建知识库（当前用户即所有者）。
     *
     * <p><b>为什么要把唯一键冲突翻译成业务错误</b>：表上有 {@code uk_kb_owner_name}
     * （owner_id + name 唯一），而知识库删除是<b>逻辑删除</b>——被删除的同名记录仍然占用该唯一键。
     * 因此"删掉一个知识库再用同样的名字新建"会撞唯一键，若不处理，用户拿到的是
     * 10002（系统内部错误）这种无从下手的提示。这里翻译为可执行的业务提示。</p>
     *
     * @param request 创建请求
     * @return 新建的知识库
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseResponse create(KnowledgeBaseRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        KnowledgeBase entity = new KnowledgeBase();
        entity.setName(request.getName().strip());
        entity.setDescription(request.getDescription());
        entity.setVisibility(request.getVisibility() == null ? VISIBILITY_PRIVATE : request.getVisibility());
        entity.setOwnerId(userId);
        entity.setDocCount(0);
        entity.setChunkCount(0);
        entity.setStatus(STATUS_ENABLED);
        // 【P2-23】快照策略：默认开启快照，数量/天数留空 = 继承全局配置
        entity.setSnapshotEnabled(request.getSnapshotEnabled() == null ? 1 : request.getSnapshotEnabled());
        entity.setSnapshotMaxCount(request.getSnapshotMaxCount());
        entity.setSnapshotRetainDays(request.getSnapshotRetainDays());
        try {
            knowledgeBaseMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            // 唯一索引 uk_kb_owner_alive_name(owner_id, alive_name) 只约束"存活行"：
            // 走到这里说明同一 owner 下确实已有一个同名存活知识库（已删除的历史记录不再占用名称）
            log.warn("创建知识库名称冲突（同一所有者下已存在同名存活知识库） | userId={} | 名称={}",
                    userId, entity.getName());
            throw new BusinessException(ResultCode.KB_NAME_EXISTS,
                    "知识库名称「" + entity.getName() + "」已存在，请换一个名称");
        }
        log.info("创建知识库 | kbId={} | ownerId={} | 可见性={} | 名称={}",
                entity.getId(), userId, entity.getVisibility(), entity.getName());
        return KnowledgeBaseResponse.of(entity);
    }

    /**
     * 修改知识库（owner 或 WRITE/ADMIN 成员）。
     *
     * <p>只更新请求中出现的字段：MyBatis-Plus 的 {@code update-strategy: not_null}
     * 会让 null 字段保持原值，因此"不传 description"不会被误清空。</p>
     *
     * @param kbId    知识库ID
     * @param request 修改请求
     * @return 更新后的知识库
     */
    @Transactional(rollbackFor = Exception.class)
    public KnowledgeBaseResponse update(Long kbId, KnowledgeBaseRequest request) {
        requireKnowledgeBase(kbId);
        if (!kbMembershipService.canWrite(SecurityUtils.getCurrentUserId(), kbId)) {
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
        KnowledgeBase update = new KnowledgeBase();
        update.setId(kbId);
        update.setName(request.getName().strip());
        update.setDescription(request.getDescription());
        update.setVisibility(request.getVisibility());
        knowledgeBaseMapper.updateById(update);
        // 【P2-23】快照策略单独处理：这三个字段"可清空"（清空 = 回落全局配置），
        // 而 updateById 走 MyBatis-Plus 的 not_null 策略写不了 NULL，
        // 因此用显式 set 的 UpdateWrapper；且只有请求确实带了策略字段时才动它们，
        // 避免"改个名字把独立策略清掉"。
        if (request.hasSnapshotPolicy()) {
            knowledgeBaseMapper.update(null, Wrappers.<KnowledgeBase>lambdaUpdate()
                    .eq(KnowledgeBase::getId, kbId)
                    .set(KnowledgeBase::getSnapshotEnabled,
                            request.getSnapshotEnabled() == null ? 1 : request.getSnapshotEnabled())
                    .set(KnowledgeBase::getSnapshotMaxCount, request.getSnapshotMaxCount())
                    .set(KnowledgeBase::getSnapshotRetainDays, request.getSnapshotRetainDays()));
            log.info("修改知识库快照策略 | kbId={} | enabled={} | maxCount={} | retainDays={}",
                    kbId, request.getSnapshotEnabled(), request.getSnapshotMaxCount(), request.getSnapshotRetainDays());
        }
        log.info("修改知识库 | kbId={} | 名称={}", kbId, request.getName());
        return KnowledgeBaseResponse.of(requireKnowledgeBase(kbId));
    }

    /**
     * 删除知识库（仅所有者）。
     *
     * <p>级联顺序：先逐个删除文档（复用文档服务，连带对象存储 / 切片 / 向量清理），
     * 再清理成员授权，最后删除知识库本身。整体在一个事务里，
     * 向量清理通过既有事件在事务提交后异步执行。</p>
     *
     * @param kbId 知识库ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(Long kbId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KnowledgeBase entity = requireKnowledgeBase(kbId);
        if (!Objects.equals(entity.getOwnerId(), userId)) {
            throw new BusinessException(ResultCode.FORBIDDEN, "只有知识库所有者可以删除知识库");
        }

        List<KbDocument> documents = documentMapper.selectList(Wrappers.<KbDocument>lambdaQuery()
                .eq(KbDocument::getKbId, kbId));
        for (KbDocument document : documents) {
            documentDeletionService.deleteDocument(document.getId());
        }
        int removedMembers = kbMemberMapper.delete(Wrappers.<KbMember>lambdaQuery()
                .eq(KbMember::getKbId, kbId));
        // 逻辑删除知识库：一条 UPDATE 同时写入删除标记与删除时间。
        // 生成列 alive_name 随之变为 NULL → 唯一索引 uk_kb_owner_alive_name 不再占用该名称，
        // 因此"删除后重建同名知识库"不会再撞唯一键；而"存活行同名唯一"的约束仍然成立。
        knowledgeBaseMapper.update(null, Wrappers.<KnowledgeBase>lambdaUpdate()
                .eq(KnowledgeBase::getId, kbId)
                .set(KnowledgeBase::getDeleted, LOGIC_DELETED)
                .set(KnowledgeBase::getDeleteTime, LocalDateTime.now()));
        log.info("删除知识库 | kbId={} | 级联文档={} | 级联成员={} | 操作人={}",
                kbId, documents.size(), removedMembers, userId);
    }

    /**
     * 查询成员列表（owner 或 ADMIN 成员）。
     *
     * @param kbId 知识库ID
     * @return 成员列表
     */
    public List<KbMemberResponse> listMembers(Long kbId) {
        requireMemberManage(kbId);
        return kbMemberMapper.selectList(Wrappers.<KbMember>lambdaQuery()
                        .eq(KbMember::getKbId, kbId)
                        .orderByAsc(KbMember::getId))
                .stream()
                .map(KbMemberResponse::of)
                .toList();
    }

    /**
     * 新增成员。
     *
     * @param kbId    知识库ID
     * @param request 成员请求
     * @return 新增的成员
     */
    @Transactional(rollbackFor = Exception.class)
    public KbMemberResponse addMember(Long kbId, KbMemberRequest request) {
        requireMemberManage(kbId);
        Long exists = kbMemberMapper.selectCount(Wrappers.<KbMember>lambdaQuery()
                .eq(KbMember::getKbId, kbId)
                .eq(KbMember::getSubjectType, request.getSubjectType())
                .eq(KbMember::getSubjectId, request.getSubjectId()));
        if (exists != null && exists > 0) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "该主体已是知识库成员，请直接调整权限级别");
        }
        KbMember member = new KbMember();
        member.setKbId(kbId);
        member.setSubjectType(request.getSubjectType());
        member.setSubjectId(request.getSubjectId());
        member.setPerm(request.getPerm());
        kbMemberMapper.insert(member);
        log.info("新增知识库成员 | kbId={} | 主体={}:{} | 权限={}",
                kbId, member.getSubjectType(), member.getSubjectId(), member.getPerm());
        return KbMemberResponse.of(member);
    }

    /**
     * 调整成员权限级别。
     *
     * @param kbId     知识库ID
     * @param memberId 成员记录ID
     * @param perm     新权限级别
     * @return 更新后的成员
     */
    @Transactional(rollbackFor = Exception.class)
    public KbMemberResponse updateMember(Long kbId, Long memberId, String perm) {
        requireMemberManage(kbId);
        KbMember member = requireMember(kbId, memberId);
        KbMember update = new KbMember();
        update.setId(member.getId());
        update.setPerm(perm);
        kbMemberMapper.updateById(update);
        log.info("调整知识库成员权限 | kbId={} | memberId={} | {} -> {}",
                kbId, memberId, member.getPerm(), perm);
        return KbMemberResponse.of(requireMember(kbId, memberId));
    }

    /**
     * 移除成员。
     *
     * @param kbId     知识库ID
     * @param memberId 成员记录ID
     */
    @Transactional(rollbackFor = Exception.class)
    public void removeMember(Long kbId, Long memberId) {
        requireMemberManage(kbId);
        KbMember member = requireMember(kbId, memberId);
        kbMemberMapper.deleteById(memberId);
        log.info("移除知识库成员 | kbId={} | memberId={} | 主体={}:{}",
                kbId, memberId, member.getSubjectType(), member.getSubjectId());
    }

    // ==================================================================
    // 内部校验
    // ==================================================================

    /**
     * 校验知识库存在。
     *
     * @param kbId 知识库ID
     * @return 知识库实体
     * @throws BusinessException 不存在时抛 30001
     */
    private KnowledgeBase requireKnowledgeBase(Long kbId) {
        KnowledgeBase entity = knowledgeBaseMapper.selectById(kbId);
        if (entity == null) {
            throw new BusinessException(ResultCode.KB_NOT_FOUND);
        }
        return entity;
    }

    /**
     * 校验成员记录属于该知识库。
     *
     * @param kbId     知识库ID
     * @param memberId 成员记录ID
     * @return 成员实体
     * @throws BusinessException 不存在时抛 10003
     */
    private KbMember requireMember(Long kbId, Long memberId) {
        KbMember member = kbMemberMapper.selectById(memberId);
        if (member == null || !Objects.equals(member.getKbId(), kbId)) {
            throw new BusinessException(ResultCode.RESOURCE_NOT_FOUND, "成员记录不存在");
        }
        return member;
    }

    /**
     * 校验当前用户可管理该知识库的成员（owner 或 ADMIN 成员）。
     *
     * @param kbId 知识库ID
     * @throws BusinessException 无权时抛 30002
     */
    private void requireMemberManage(Long kbId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KnowledgeBase entity = requireKnowledgeBase(kbId);
        if (Objects.equals(entity.getOwnerId(), userId)) {
            return;
        }
        if (hasAdminPerm(kbId, userId)) {
            return;
        }
        log.warn("无权管理知识库成员 | kbId={} | userId={} | ownerId={}", kbId, userId, entity.getOwnerId());
        throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
    }

    /**
     * 判断用户是否通过直接授权或角色授权获得该知识库的 ADMIN 权限。
     *
     * <p>角色授权要落到 {@code kb_member.subject_id} 上的<b>角色ID</b>，
     * 因此先把用户的角色编码换成角色ID（复用 rbac 模块既有的查询）。</p>
     *
     * @param kbId   知识库ID
     * @param userId 用户ID
     * @return 是否具备 ADMIN 权限
     */
    private boolean hasAdminPerm(Long kbId, Long userId) {
        Long direct = kbMemberMapper.selectCount(Wrappers.<KbMember>lambdaQuery()
                .eq(KbMember::getKbId, kbId)
                .eq(KbMember::getPerm, KbMember.PERM_ADMIN)
                .eq(KbMember::getSubjectType, KbMember.SUBJECT_USER)
                .eq(KbMember::getSubjectId, userId));
        if (direct != null && direct > 0) {
            return true;
        }
        List<Long> roleIds = sysUserMapper.selectRoleIdsByUserId(userId);
        if (roleIds == null || roleIds.isEmpty()) {
            return false;
        }
        Long byRole = kbMemberMapper.selectCount(Wrappers.<KbMember>lambdaQuery()
                .eq(KbMember::getKbId, kbId)
                .eq(KbMember::getPerm, KbMember.PERM_ADMIN)
                .eq(KbMember::getSubjectType, KbMember.SUBJECT_ROLE)
                .in(KbMember::getSubjectId, roleIds));
        return byRole != null && byRole > 0;
    }
}
