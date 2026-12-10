package com.enterprise.kb.document.service;

import com.enterprise.kb.audit.dto.AuditRecordContext;
import com.enterprise.kb.audit.service.OperationAuditService;
import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.document.config.DocSnapshotCompareProperties;
import com.enterprise.kb.document.dto.DiffSegment;
import com.enterprise.kb.document.dto.DocSnapshotCompareResponse;
import com.enterprise.kb.document.dto.DocSnapshotCompareSide;
import com.enterprise.kb.document.entity.KbDocSnapshot;
import com.enterprise.kb.document.mapper.KbDocSnapshotMapper;
import com.enterprise.kb.knowledgebase.service.KbMembershipService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 【P2-25】文档快照版本对比：把同一文档的两个版本做成"段落级 diff"。
 *
 * <p><b>段落定义</b>：按 {@code \n} 切分、忽略空行（行号仍按原始文本计），
 * 因此"段落"= 逻辑行。这是纯文本/markdown 正文最直观的对比粒度，
 * 也避免了"整段一起变"的粗粒度误报。</p>
 *
 * <p><b>算法</b>：先对两侧段落序列求 <b>最长公共子序列（LCS）</b>，
 * 再据此输出 {@code unchanged / removed / added} 交错的分段。
 * 选择 LCS 而不是逐行比较：中间插入一段时，后续所有段落不应被误判为"全变"。
 * 复杂度 O(n×m)，两侧都受 {@code kb.doc.snapshot.compare.max-length}（默认 10000 字符）约束，
 * 因此实际规模有上界（段落数通常几十到几百）。</p>
 *
 * <p><b>截断保护</b>：单侧超过上限时按<b>字符</b>（码点）截断，响应里标记
 * {@code truncated=true} 并给出提示；前端据此引导用户改用导出查看完整版本。</p>
 *
 * <p><b>校验链</b>：两个快照都存在（30014）→ 归属同一文档（否则 30003，防止跨文档拼版本）→
 * 当前用户对该知识库有读权限（30002）。功能权限 {@code doc:snapshot:list} 在 Controller 上校验。</p>
 *
 * <p><b>只读 + 审计</b>：对比不写任何业务表；每次对比写一条 {@code SNAPSHOT_COMPARE} 审计
 * （文档ID + 两个快照ID + 版本号 + 是否截断），在请求线程内写以保证操作人正确。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocSnapshotCompareService {

    /** 单侧参与 diff 的最大段落数（防止"每行超短但行数极多"的文本把 LCS 拖垮） */
    private static final int MAX_PARAGRAPHS = 2000;

    private final KbDocSnapshotMapper snapshotMapper;

    private final KbMembershipService kbMembershipService;

    private final DocSnapshotCompareProperties properties;

    private final OperationAuditService auditService;

    private final ObjectMapper objectMapper;

    /**
     * 对比两个快照版本。
     *
     * @param docId           文档ID（用于校验归属）
     * @param leftSnapshotId  左版本快照ID（通常较旧）
     * @param rightSnapshotId 右版本快照ID（通常较新）
     * @return 对比结果
     */
    public DocSnapshotCompareResponse compare(Long docId, Long leftSnapshotId, Long rightSnapshotId) {
        Long userId = SecurityUtils.getCurrentUserId();
        if (Objects.equals(leftSnapshotId, rightSnapshotId)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "请选择两个不同的版本进行对比");
        }
        KbDocSnapshot left = requireSnapshot(leftSnapshotId, "左侧");
        KbDocSnapshot right = requireSnapshot(rightSnapshotId, "右侧");
        // 两个快照必须属于同一文档（且与入参 docId 一致），否则视为跨文档对比
        requireSameDocument(docId, left, right);
        requireKbReadPermission(userId, left.getKbId());

        int maxLength = properties.effectiveMaxLength();
        SideText leftText = prepare(left.getDocContent(), maxLength);
        SideText rightText = prepare(right.getDocContent(), maxLength);

        List<String> leftParagraphs = splitParagraphs(leftText.text());
        List<String> rightParagraphs = splitParagraphs(rightText.text());
        List<DiffSegment> segments = diff(leftParagraphs, rightParagraphs);

        int added = count(segments, DiffSegment.TYPE_ADDED);
        int removed = count(segments, DiffSegment.TYPE_REMOVED);
        int unchanged = count(segments, DiffSegment.TYPE_UNCHANGED);
        boolean truncated = leftText.truncated() || rightText.truncated();
        int totalChars = leftText.text().length() + rightText.text().length();

        writeAudit(docId, left, right, truncated, segments.size());

        String message = truncated
                ? String.format("内容已截断（单侧上限 %d 字符），请使用导出查看完整版本", maxLength)
                : null;
        log.info("【P2-25】快照对比完成 | docId={} | left=v{} | right=v{} | 段落 {} vs {} | 段数={} | 截断={}",
                docId, left.getVersion(), right.getVersion(),
                leftParagraphs.size(), rightParagraphs.size(), segments.size(), truncated);

        return DocSnapshotCompareResponse.builder()
                .docId(left.getDocId())
                .kbId(left.getKbId())
                .left(side(left, leftText))
                .right(side(right, rightText))
                .segments(segments)
                .totalChars(totalChars)
                .truncated(truncated)
                .addedCount(added)
                .removedCount(removed)
                .unchangedCount(unchanged)
                .message(message)
                .build();
    }

    // ------------------------------------------------------------------
    // 校验
    // ------------------------------------------------------------------

    /**
     * 取快照，不存在抛 30014。
     *
     * @param id   快照ID
     * @param side 侧别（用于错误文案）
     * @return 快照
     */
    private KbDocSnapshot requireSnapshot(Long id, String side) {
        KbDocSnapshot snapshot = snapshotMapper.selectById(id);
        if (snapshot == null) {
            throw new BusinessException(ResultCode.DOC_SNAPSHOT_NOT_FOUND, side + "版本不存在或已被清理");
        }
        return snapshot;
    }

    /**
     * 校验两个快照属于同一文档且与入参一致。
     *
     * @param docId 入参文档ID
     * @param left  左快照
     * @param right 右快照
     */
    private void requireSameDocument(Long docId, KbDocSnapshot left, KbDocSnapshot right) {
        boolean sameDoc = Objects.equals(left.getDocId(), right.getDocId());
        boolean matchesParam = docId == null || Objects.equals(docId, left.getDocId());
        if (!sameDoc || !matchesParam) {
            log.warn("快照对比跨文档，拒绝 | docId={} | leftDoc={} | rightDoc={}",
                    docId, left.getDocId(), right.getDocId());
            throw new BusinessException(ResultCode.DOCUMENT_NOT_FOUND, "两个快照不属于同一文档，无法对比");
        }
    }

    /**
     * 知识库读权限校验。
     *
     * @param userId 用户ID
     * @param kbId   知识库ID
     */
    private void requireKbReadPermission(Long userId, Long kbId) {
        if (!kbMembershipService.canRead(userId, kbId)) {
            log.warn("快照对比读权限校验失败 | userId={} | kbId={}", userId, kbId);
            throw new BusinessException(ResultCode.KB_ACCESS_DENIED);
        }
    }

    // ------------------------------------------------------------------
    // 文本准备与 diff
    // ------------------------------------------------------------------

    /**
     * 单侧正文（截断结果）。
     *
     * @param text      参与 diff 的文本
     * @param truncated 是否被截断
     * @param original  原始字符数
     */
    private record SideText(String text, boolean truncated, int original) {
    }

    /**
     * 按字符上限截断单侧正文（码点安全：不切出半个代理对）。
     *
     * @param content   原始正文（可空）
     * @param maxLength 字符上限
     * @return 截断结果
     */
    private SideText prepare(String content, int maxLength) {
        String text = content == null ? "" : content;
        int length = text.codePointCount(0, text.length());
        if (length <= maxLength) {
            return new SideText(text, false, length);
        }
        int end = text.offsetByCodePoints(0, maxLength);
        return new SideText(text.substring(0, end), true, length);
    }

    /**
     * 按段落切分（按 {@code \n} 切分，忽略空行/纯空白行）。
     *
     * @param text 文本
     * @return 段落列表（最多 {@value #MAX_PARAGRAPHS} 个）
     */
    private List<String> splitParagraphs(String text) {
        List<String> paragraphs = new ArrayList<>();
        for (String line : text.split("\n", -1)) {
            String stripped = line.strip();
            if (stripped.isEmpty()) {
                continue;
            }
            paragraphs.add(stripped);
            if (paragraphs.size() >= MAX_PARAGRAPHS) {
                break;
            }
        }
        return paragraphs;
    }

    /**
     * 段落级 diff（LCS 回溯）。
     *
     * <p>输出顺序与文档一致：不变段、删除段、新增段按左右游标推进交错出现；
     * 相邻同类型段落会合并成一段，避免前端渲染出大量碎片。</p>
     *
     * @param left  左段落
     * @param right 右段落
     * @return 分段列表
     */
    private List<DiffSegment> diff(List<String> left, List<String> right) {
        int n = left.size();
        int m = right.size();
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                if (left.get(i).equals(right.get(j))) {
                    lcs[i][j] = lcs[i + 1][j + 1] + 1;
                } else {
                    lcs[i][j] = Math.max(lcs[i + 1][j], lcs[i][j + 1]);
                }
            }
        }

        List<DiffSegment> segments = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        String currentType = null;
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (left.get(i).equals(right.get(j))) {
                currentType = flush(segments, buffer, currentType, DiffSegment.TYPE_UNCHANGED,
                        left.get(i), i + 1, j + 1);
                i++;
                j++;
            } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
                currentType = flush(segments, buffer, currentType, DiffSegment.TYPE_REMOVED, left.get(i), i + 1, null);
                i++;
            } else {
                currentType = flush(segments, buffer, currentType, DiffSegment.TYPE_ADDED, right.get(j), null, j + 1);
                j++;
            }
        }
        while (i < n) {
            currentType = flush(segments, buffer, currentType, DiffSegment.TYPE_REMOVED, left.get(i), i + 1, null);
            i++;
        }
        while (j < m) {
            currentType = flush(segments, buffer, currentType, DiffSegment.TYPE_ADDED, right.get(j), null, j + 1);
            j++;
        }
        flush(segments, buffer, currentType, null, null, null, null);
        return segments;
    }

    /**
     * 把一行按类型并入当前分段缓冲；类型切换时先落地上一段。
     *
     * @param segments 结果集
     * @param buffer   当前段缓冲
     * @param current  当前段类型（null 表示尚未开始）
     * @param next     本行类型（null 表示仅收尾）
     * @param line     本行文本
     * @param leftLine 左行号（可空）
     * @param rightLine 右行号（可空）
     * @return 收尾后的当前类型
     */
    private String flush(List<DiffSegment> segments, StringBuilder buffer, String current, String next,
                         String line, Integer leftLine, Integer rightLine) {
        if (next == null) {
            if (current != null && buffer.length() > 0) {
                segments.add(DiffSegment.of(current, buffer.toString(), null, null));
                buffer.setLength(0);
            }
            return null;
        }
        if (!next.equals(current)) {
            if (current != null && buffer.length() > 0) {
                segments.add(DiffSegment.of(current, buffer.toString(), null, null));
                buffer.setLength(0);
            }
            current = next;
        }
        if (buffer.length() > 0) {
            buffer.append('\n');
        }
        buffer.append(line);
        return current;
    }

    /**
     * 统计某类型分段数。
     *
     * @param segments 分段
     * @param type     类型
     * @return 数量
     */
    private int count(List<DiffSegment> segments, String type) {
        return (int) segments.stream().filter(segment -> type.equals(segment.getType())).count();
    }

    /**
     * 组装单侧元信息。
     *
     * @param snapshot 快照
     * @param sideText 截断结果
     * @return 元信息
     */
    private DocSnapshotCompareSide side(KbDocSnapshot snapshot, SideText sideText) {
        return DocSnapshotCompareSide.builder()
                .snapshotId(snapshot.getId())
                .version(snapshot.getVersion())
                .docTitle(snapshot.getDocTitle())
                .createBy(snapshot.getCreateBy())
                .createTime(snapshot.getCreateTime())
                .chunkCount(snapshot.getChunkCount())
                .remark(snapshot.getRemark())
                .charCount(sideText.text().codePointCount(0, sideText.text().length()))
                .originalCharCount(sideText.original())
                .truncated(sideText.truncated())
                .build();
    }

    /**
     * 写对比审计（请求线程内调用，保证操作人正确）。
     *
     * @param docId       文档ID
     * @param left        左快照
     * @param right       右快照
     * @param truncated   是否截断
     * @param segmentSize 分段数
     */
    private void writeAudit(Long docId, KbDocSnapshot left, KbDocSnapshot right,
                            boolean truncated, int segmentSize) {
        try {
            AuditRecordContext context = new AuditRecordContext();
            context.setModule("DOCUMENT");
            context.setAction("SNAPSHOT_COMPARE");
            context.setTargetId(docId);
            context.setTargetName("文档快照版本对比");
            context.setKbId(left.getKbId());
            context.setDocId(left.getDocId());
            context.setResult("SUCCESS");
            context.setAfterSnapshot(objectMapper.writeValueAsString(Map.of(
                    "docId", String.valueOf(docId),
                    "leftSnapshotId", String.valueOf(left.getId()),
                    "rightSnapshotId", String.valueOf(right.getId()),
                    "leftVersion", left.getVersion() == null ? 0 : left.getVersion(),
                    "rightVersion", right.getVersion() == null ? 0 : right.getVersion(),
                    "segmentCount", segmentSize,
                    "truncated", truncated,
                    "maxLength", properties.effectiveMaxLength(),
                    "types", Arrays.asList(DiffSegment.TYPE_ADDED, DiffSegment.TYPE_REMOVED,
                            DiffSegment.TYPE_UNCHANGED))));
            auditService.recordAsync(context);
        } catch (Exception ex) {
            log.warn("快照对比审计写入失败（不影响对比结果） | docId={} | 原因={}", docId, ex.getMessage());
        }
    }
}
