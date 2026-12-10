package com.enterprise.kb.audit.support;

import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import com.enterprise.kb.knowledgebase.entity.KnowledgeBase;
import com.enterprise.kb.knowledgebase.mapper.KnowledgeBaseMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 【P2-14】审计快照支持：按对象类型抓取"关键字段白名单"快照。
 *
 * <p>刻意只取关键字段（<b>不</b>序列化整个实体）：</p>
 * <ul>
 *     <li>避免大对象/敏感字段进入审计表（如文档正文、存储密钥、密码哈希）；</li>
 *     <li>避免快照 JSON 过长导致字段溢出（双层保护：白名单 + 落库前截断）。</li>
 * </ul>
 *
 * <p>删除类操作也能取到快照：对象查询失败时会尝试"回收站查询"（含逻辑删除行），
 * 因此"删除前后的对象状态"依然可追溯。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuditSnapshotSupport {

    private final KnowledgeBaseMapper knowledgeBaseMapper;

    private final KbDocumentMapper kbDocumentMapper;

    private final ObjectMapper objectMapper;

    /**
     * 抓取对象关键字段快照。
     *
     * @param type 对象类型：KB / DOCUMENT / NONE
     * @param id   对象ID
     * @return JSON 快照；类型不支持、ID 为空或查询失败时返回 null
     */
    public String snapshot(String type, Long id) {
        if (id == null || type == null || "NONE".equalsIgnoreCase(type)) {
            return null;
        }
        try {
            Map<String, Object> map = new LinkedHashMap<>();
            if ("KB".equalsIgnoreCase(type)) {
                KnowledgeBase base = knowledgeBaseMapper.selectById(id);
                if (base == null) {
                    base = knowledgeBaseMapper.selectDeletedById(id);
                }
                if (base == null) {
                    return null;
                }
                map.put("id", base.getId());
                map.put("name", base.getName());
                map.put("ownerId", base.getOwnerId());
                map.put("visibility", base.getVisibility());
                map.put("docCount", base.getDocCount());
                map.put("deleted", base.getDeleted());
                map.put("deleteTime", base.getDeleteTime() == null ? null : base.getDeleteTime().toString());
            } else if ("DOCUMENT".equalsIgnoreCase(type)) {
                KbDocument document = kbDocumentMapper.selectById(id);
                if (document == null) {
                    document = kbDocumentMapper.selectDeletedById(id);
                }
                if (document == null) {
                    return null;
                }
                map.put("id", document.getId());
                map.put("kbId", document.getKbId());
                map.put("fileName", document.getFileName());
                map.put("fileSize", document.getFileSize());
                map.put("fileMd5", document.getFileMd5());
                map.put("status", document.getStatus());
            } else {
                return null;
            }
            return objectMapper.writeValueAsString(map);
        } catch (Exception ex) {
            log.warn("审计快照采集失败（不影响业务） | type={} | id={} | 原因={}", type, id, ex.getMessage());
            return null;
        }
    }
}
