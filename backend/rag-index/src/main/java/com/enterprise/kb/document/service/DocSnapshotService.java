package com.enterprise.kb.document.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.PageResult;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.LoginUser;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.config.DocSnapshotCleanProperties;
import com.enterprise.kb.document.dto.DocSnapshotPolicy;
import com.enterprise.kb.document.dto.DocSnapshotResponse;
import com.enterprise.kb.document.dto.DocSnapshotRestoreResponse;
import com.enterprise.kb.document.dto.DocSnapshotSummaryResponse;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 【P2-21】文档历史版本快照服务。
 *
 * <p><b>能力</b>：生成快照、分页查询、详情、回滚。快照只增不改不删（Mapper 不提供更新/删除）。</p>
 *
 * <p><b>四条设计约束</b>（对应任务要求）：</p>
 * <ol>
 *     <li><b>快照生成失败不阻断主流程</b>：更新/回滚链路一律调用
 *         {@link #createSnapshotQuietly(KbDocument, String)}，内部捕获异常只打 error 日志并返回 null；</li>
 *     <li><b>幂等</b>：版本号取 {@code MAX(version)+1} 并由唯一索引 {@code uk_doc_version} 兜底，
 *         并发抢占版本号时重算重试；回滚时若文档当前内容与目标快照完全一致，
 *         <b>不重复写入、也不再产生新版本</b>（重复点击回滚不会把版本号刷爆）；</li>
 *     <li><b>只存文本不存向量</b>：快照存完整正文与切片数，回滚只改正文与标题，向量库不动；</li>
 *     <li><b>权限沿用 RBAC + 知识库成员权限</b>：功能权限码在 Controller 上校验，
 *         知识库维度的读/写权限在本服务校验（与 DocumentService 同一套 {@link KbMembershipService} 口径）。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocSnapshotService {

    /** 版本号冲突后的最大重试次数（并发写入时重算 MAX(version) 再插） */
    private static final int MAX_VERSION_RETRY = 3;

    /** 分页单页上限 */
    private static final long PAGE_SIZE_MAX = 100L;

    private final KbDocSnapshotMapper snapshotMapper;

    private final KbDocumentMapper documentMapper;

    private final DocumentTextStore textStore;

    private final KbMembershipService kbMembershipService;

    /** 【P2-22】快照清理配置：作为全局兜底值（知识库未配置时生效） */
    private final DocSnapshotCleanProperties cleanProperties;

    /** 【P2-23】快照策略解析：知识库独立配置 > 全局配置 */
    private final DocSnapshotPolicyResolver policyResolver;

    /** 【P2-22/P2-23】快照生成审计（记录 kb 快照策略标识） */
    private final OperationAuditService auditService;

    /** 审计快照序列化用 */
    private final ObjectMapper objectMapper;

    // ------------------------------------------------------------------
    // 生成快照
    // ------------------------------------------------------------------

    /**
     * 生成一条快照（异常向调用方抛出，供测试与显式调用使用）。
     *
     * <p>快照内容取<b>当前</b>文档状态：标题取 {@code kb_document.file_name}，
     * 正文由切片实时拼接，切片数实时统计——保证快照与文档事实一致，
     * 调用方无需传正文（也就不会因为传错而记错版本）。</p>
     *
     * <p><b>【P2-23】知识库开关</b>：若文档所属知识库关闭了文档快照
     * （{@code kb_knowledge_base.snapshot_enabled = 0}），这里直接返回 {@code null}，
     * 不写任何快照行——这是"该知识库下所有文档更新不生成任何快照"的落点；
     * 数量上限也改为按知识库策略（为空回落全局）执行。</p>
     *
     * @param document 文档实体（必须已持久化）
     * @param remark   备注（可空）
     * @return 已落库的快照；知识库关闭快照时返回 null
     */
    public KbDocSnapshot createSnapshot(KbDocument document, String remark) {
        DocSnapshotPolicy policy = policyResolver.resolve(document.getKbId());
        if (!policy.enabled()) {
            log.info("知识库已关闭文档快照，跳过快照生成 | kbId={} | docId={} | 策略={}",
                    document.getKbId(), document.getId(), policy.describe());
            return null;
        }
        KbDocSnapshot snapshot = new KbDocSnapshot();
        snapshot.setDocId(document.getId());
        snapshot.setKbId(document.getKbId());
        snapshot.setDocTitle(document.getFileName());
        snapshot.setDocContent(textStore.assembleText(document.getId()));
        snapshot.setChunkCount(textStore.countChunks(document.getId()));
        snapshot.setCreateBy(currentUsername());
        snapshot.setRemark(remark);
        KbDocSnapshot saved = insertWithVersionRetry(snapshot, policy);
        writeCreateAudit(saved, policy);
        return saved;
    }

    /**
     * 生成快照，<b>失败也不影响主流程</b>（只打 error 日志）。
     *
     * @param document 文档实体
     * @param remark   备注（可空）
     * @return 快照；生成失败返回 null
     */
    public KbDocSnapshot createSnapshotQuietly(KbDocument document, String remark) {
        try {
            return createSnapshot(document, remark);
        } catch (Exception ex) {
            log.error("文档版本快照生成失败（已忽略，不影响主流程） | docId={} | kbId={} | 原因={}",
                    document == null ? null : document.getId(),
                    document == null ? null : document.getKbId(), ex.getMessage(), ex);
            return null;
        }
    }

    /**
     * 落库并分配版本号，遇到版本号冲突时重算重试。
     *
     * @param snapshot 待落库快照（docId 必填）
     * @param policy   【P2-23】生效快照策略（数量上限按它执行）
     * @return 已落库快照
     */
    private KbDocSnapshot insertWithVersionRetry(KbDocSnapshot snapshot, DocSnapshotPolicy policy) {
        for (int attempt = 1; attempt <= MAX_VERSION_RETRY; attempt++) {
            Integer maxVersion = snapshotMapper.selectMaxVersion(snapshot.getDocId());
            snapshot.setVersion(maxVersion == null ? 1 : maxVersion + 1);
            trimBeforeInsert(snapshot.getDocId(), policy.maxCountPerDoc());
            try {
                snapshotMapper.insert(snapshot);
                log.info("文档版本快照已生成 | docId={} | version={} | 切片数={} | 正文字符数={}",
                        snapshot.getDocId(), snapshot.getVersion(), snapshot.getChunkCount(),
                        snapshot.getDocContent() == null ? 0 : snapshot.getDocContent().length());
                return snapshot;
            } catch (DuplicateKeyException ex) {
                // 并发下另一个请求抢先占了同一个版本号：重算后重试
                log.warn("文档版本号冲突，重算重试 | docId={} | 尝试版本={} | attempt={}/{}",
                        snapshot.getDocId(), snapshot.getVersion(), attempt, MAX_VERSION_RETRY);
            }
        }
        throw new BusinessException(ResultCode.SYSTEM_ERROR, "文档版本快照生成失败：版本号冲突，请重试");
    }

    /**
     * 【P2-22】写入新快照前的"数量上限"裁剪：若该文档快照数已达上限，
     * 先删除最早的旧快照（保留最新一条 + 为即将写入的新快照腾位置），再写入。
     *
     * <p><b>为什么在写入前裁剪而不是只等定时任务</b>：定时清理最长要等一天，
     * 而"高频编辑长文档"恰是上限规则要防的场景——若不在这里兜住，
     * 两次清理之间表体积仍会失控。</p>
     *
     * <p><b>保留数量的推导</b>：写入后会变成 {@code count + 1} 条，要让它不超过 {@code max}，
     * 必须在写入前把旧数据裁到 {@code max - 1} 条；同时<b>永远保留最新一条</b>，
     * 因此保留下限按 1 处理。裁剪条件用 {@code version < 保留边界} 表达，
     * 最新一条必然在边界之上，不会被删。</p>
     *
     * @param docId    文档ID
     * @param maxCount 【P2-23】生效的单文档最大快照数（知识库独立配置优先，否则全局）
     */
    private void trimBeforeInsert(Long docId, int maxCount) {
        Long count = snapshotMapper.selectCount(Wrappers.<KbDocSnapshot>lambdaQuery()
                .eq(KbDocSnapshot::getDocId, docId));
        if (count == null || count < maxCount) {
            return;
        }
        int keepCount = Math.max(1, maxCount - 1);
        Integer keptMinVersion = snapshotMapper.selectKeptMinVersion(docId, keepCount);
        if (keptMinVersion == null) {
            return;
        }
        List<Long> oldestIds = snapshotMapper.selectList(Wrappers.<KbDocSnapshot>lambdaQuery()
                        .select(KbDocSnapshot::getId)
                        .eq(KbDocSnapshot::getDocId, docId)
                        .lt(KbDocSnapshot::getVersion, keptMinVersion)
                        .orderByAsc(KbDocSnapshot::getVersion))
                .stream().map(KbDocSnapshot::getId).toList();
        if (oldestIds.isEmpty()) {
            return;
        }
        int deleted = snapshotMapper.deleteByIds(oldestIds);
        log.info("文档快照数量已达上限，写入前裁剪最早版本 | docId={} | 上限={} | 保留={} | 裁剪={} 条",
                docId, maxCount, keepCount, deleted);
    }

    /**
     * 【P2-23】写"快照生成"审计：记录生成的版本号与该次生成所依据的<b>知识库快照策略标识</b>。
     *
     * <p>审计失败绝不影响主流程（内部已捕获）。用 {@code recordAsync} 是为了不阻塞业务线程，
     * 同时它会在<b>当前线程</b>采集操作人/IP/UA——文档更新与回滚都发生在请求线程里，
     * 因此审计能正确归因到发起人。</p>
     *
     * @param snapshot 已落库的快照
     * @param policy   生效策略
     */
    private void writeCreateAudit(KbDocSnapshot snapshot, DocSnapshotPolicy policy) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("DOCUMENT");
            context.setAction("SNAPSHOT_CREATE");
            context.setTargetId(snapshot.getId());
            context.setTargetName(snapshot.getDocTitle());
            context.setKbId(snapshot.getKbId());
            context.setDocId(snapshot.getDocId());
            context.setResult("SUCCESS");
            context.setAfterSnapshot(objectMapper.writeValueAsString(Map.of(
                    "version", snapshot.getVersion() == null ? 0 : snapshot.getVersion(),
                    "chunkCount", snapshot.getChunkCount() == null ? 0 : snapshot.getChunkCount(),
                    "remark", snapshot.getRemark() == null ? "" : snapshot.getRemark(),
                    // kb 快照策略标识：这条版本是按谁的策略生成的、上限与保留天数是多少
                    "snapshotPolicy", policy.describe())));
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("快照生成审计写入失败（不影响主流程） | docId={} | 原因={}",
                    snapshot.getDocId(), ex.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    /**
     * 分页查询某文档的历史版本（摘要）。
     *
     * @param docId   文档ID（必填）
     * @param current 页码
     * @param size    每页条数（上限 100）
     * @return 分页结果
     */
    public PageResult<DocSnapshotSummaryResponse> pageSnapshots(Long docId, long current, long size) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocument document = documentMapper.selectById(docId);
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND);
        }
        requireKbReadPermission(userId, document.getKbId());
        Page<KbDocSnapshot> page = snapshotMapper.selectPage(
                new Page<>(Math.max(1L, current), Math.min(PAGE_SIZE_MAX, Math.max(1L, size))),
                Wrappers.<KbDocSnapshot>lambdaQuery()
                        .eq(KbDocSnapshot::getDocId, docId)
                        .orderByDesc(KbDocSnapshot::getVersion));
        return PageResult.of(page, DocSnapshotSummaryResponse::of);
    }

    /**
     * 查询快照详情（含完整正文）。
     *
     * @param id 快照ID
     * @return 详情
     */
    public DocSnapshotResponse getSnapshot(Long id) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocSnapshot snapshot = requireSnapshot(id);
        requireKbReadPermission(userId, snapshot.getKbId());
        return DocSnapshotResponse.of(snapshot);
    }

    // ------------------------------------------------------------------
    // 回滚
    // ------------------------------------------------------------------

    /**
     * 基于快照回滚文档。
     *
     * <p><b>校验</b>：快照存在 → 文档存在（{@code DOCUMENT_NOT_FOUND}）→ 快照与文档归属同一知识库
     * （防止跨库读取他人快照内容来覆盖自己的文档）→ 当前用户对该知识库有写权限。</p>
     *
     * <p><b>回滚动作</b>：标题与正文都回到快照时点的值（正文替换切片并重置向量化状态），
     * 成功后按需求<b>再生成一条新版本快照</b>（备注形如 {@code 回滚自 v2}），
     * 因此历史是"只增"的、任何一次回滚本身也可以再被回滚。</p>
     *
     * <p><b>幂等</b>：若当前标题与正文已经与目标快照一致，则直接返回
     * {@code changed=false}、不写库、不产生新版本。</p>
     *
     * @param snapshotId 快照ID
     * @return 回滚结果
     */
    @Transactional(rollbackFor = Exception.class)
    public DocSnapshotRestoreResponse restoreSnapshot(Long snapshotId) {
        Long userId = SecurityUtils.getCurrentUserId();
        KbDocSnapshot snapshot = requireSnapshot(snapshotId);
        KbDocument document = documentMapper.selectById(snapshot.getDocId());
        if (document == null) {
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND, "快照对应的文档已不存在，无法回滚");
        }
        if (!Objects.equals(snapshot.getKbId(), document.getKbId())) {
            log.warn("快照与文档归属知识库不一致，拒绝回滚 | snapshotId={} | snapshotKb={} | docKb={}",
                    snapshotId, snapshot.getKbId(), document.getKbId());
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND, "快照与文档不属于同一知识库，无法回滚");
        }
        requireKbWritePermission(userId, document.getKbId());

        String currentText = textStore.assembleText(document.getId());
        boolean sameTitle = Objects.equals(normalize(document.getFileName()), normalize(snapshot.getDocTitle()));
        boolean sameContent = Objects.equals(normalize(currentText), normalize(snapshot.getDocContent()));
        if (sameTitle && sameContent) {
            log.info("文档内容与目标快照一致，跳过回滚（幂等） | docId={} | snapshotId={} | version={}",
                    document.getId(), snapshotId, snapshot.getVersion());
            return DocSnapshotRestoreResponse.builder()
                    .docId(document.getId())
                    .kbId(document.getKbId())
                    .restoredFromVersion(snapshot.getVersion())
                    .newVersion(null)
                    .changed(false)
                    .docTitle(document.getFileName())
                    .chunkCount(textStore.countChunks(document.getId()))
                    .message("当前文档已与该版本一致，无需回滚")
                    .build();
        }

        document.setFileName(snapshot.getDocTitle());
        int chunkCount = textStore.replaceText(document, snapshot.getDocContent());
        document.setChunkCount(chunkCount);
        documentMapper.updateById(document);

        // 需求：回滚时同样生成新版本快照；生成失败不影响回滚本身（只记日志）
        KbDocSnapshot created = createSnapshotQuietly(document, "回滚自 v" + snapshot.getVersion());
        log.info("文档已回滚 | docId={} | 来源版本={} | 新版本={} | 切片数={}",
                document.getId(), snapshot.getVersion(),
                created == null ? null : created.getVersion(), chunkCount);

        return DocSnapshotRestoreResponse.builder()
                .docId(document.getId())
                .kbId(document.getKbId())
                .restoredFromVersion(snapshot.getVersion())
                .newVersion(created == null ? null : created.getVersion())
                .changed(true)
                .docTitle(document.getFileName())
                .chunkCount(chunkCount)
                .message(created == null
                        ? "文档已回滚，但新版本快照生成失败（已记录日志）"
                        : "文档已回滚至 v" + snapshot.getVersion() + "，并生成新版本 v" + created.getVersion())
                .build();
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /**
     * 按 ID 取快照，不存在抛业务异常。
     *
     * @param id 快照ID
     * @return 快照实体
     */
    private KbDocSnapshot requireSnapshot(Long id) {
        KbDocSnapshot snapshot = snapshotMapper.selectById(id);
        if (snapshot == null) {
            throw new BusinessException(ResultCode.DOC_SNAPSHOT_NOT_FOUND);
        }
        return snapshot;
    }

    /**
     * 知识库读权限校验。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     */
    private void requireKbReadPermission(Long userId, Long kbId) {
        if (!kbMembershipService.canRead(userId, kbId)) {
            log.warn("历史版本读权限校验失败 | userId={} | kbId={}", userId, kbId);
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
    }

    /**
     * 知识库写权限校验。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     */
    private void requireKbWritePermission(Long userId, Long kbId) {
        if (!kbMembershipService.canWrite(userId, kbId)) {
            log.warn("历史版本回滚写权限校验失败 | userId={} | kbId={}", userId, kbId);
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
    }

    /**
     * 取当前操作人用户名（快照 create_by 按需求为 varchar，存用户名）。
     *
     * @return 用户名；无登录上下文时返回 null
     */
    private String currentUsername() {
        LoginUser loginUser = SecurityUtils.getLoginUserOrNull();
        return loginUser == null ? null : loginUser.getUsername();
    }

    /**
     * 文本归一化（用于幂等比较：null 与空白等价，忽略首尾空白）。
     *
     * @param text 文本
     * @return 归一化结果
     */
    private String normalize(String text) {
        return text == null ? "" : text.strip();
    }
}
