package com.enterprise.kb.agent.tool;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.agent.core.AgentTool;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 工具②：文档统计。
 *
 * <p>回答"这个库有多少资料"这类<b>可以用数字精确回答</b>的问题。</p>
 *
 * <p><b>为什么不让向量检索去干这件事</b>：向量检索只能召回若干相关切片，
 * 用它来回答"共有多少篇文档"必然给出一个似是而非的答案（召回了几条就说几条）。
 * 聚合类问题必须走聚合查询，这是工具分工的意义所在——
 * 让 agent 有能力把"能算准的问题"和"要读内容的问题"分开。</p>
 *
 * <p>按约定<b>只返回统计数值</b>，不返回文档正文，避免这个工具变成绕过检索的旁路。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocumentStatisticsTool implements AgentTool {

    /** 工具名 */
    public static final String TOOL_NAME = "document_statistics";

    private final KbDocumentMapper documentMapper;
    private final KbChunkMapper chunkMapper;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "统计指定知识库的文档数量、切片数量、正文总字符数以及文档类型（扩展名）分布。"
                + "只返回数值，适合回答\"有多少篇\"\"总量多大\"\"都是什么格式\"这类问题。";
    }

    @Override
    public List<ToolParameter> parameters() {
        return List.of(
                new ToolParameter("kbId", "integer", "要统计的知识库ID", true));
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments, AgentContext context) {
        Long kbId = AgentTool.longArg(arguments, "kbId");
        if (kbId == null) {
            return ToolResult.fail("参数错误：缺少必填参数 kbId");
        }
        List<Long> visible = context.visibleKbIds() == null ? List.of() : context.visibleKbIds();
        if (!visible.contains(kbId)) {
            return ToolResult.fail("无权统计知识库 " + kbId + "，它不在当前用户的可见范围内。");
        }

        // 逻辑删除由 @TableLogic 自动过滤，这里不需要也不能手写 deleted 条件
        List<KbDocument> documents = documentMapper.selectList(
                Wrappers.<KbDocument>lambdaQuery().eq(KbDocument::getKbId, kbId));

        List<KbChunk> chunks = chunkMapper.selectList(
                Wrappers.<KbChunk>lambdaQuery()
                        .select(KbChunk::getId, KbChunk::getContentLength)
                        .eq(KbChunk::getKbId, kbId));

        long totalCharacters = chunks.stream()
                .map(KbChunk::getContentLength)
                .filter(java.util.Objects::nonNull)
                .mapToLong(Integer::longValue)
                .sum();

        Map<String, Integer> typeDistribution = new TreeMap<>();
        for (KbDocument document : documents) {
            String ext = document.getFileExt() == null || document.getFileExt().isBlank()
                    ? "unknown" : document.getFileExt().toLowerCase();
            typeDistribution.merge(ext, 1, Integer::sum);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kbId", kbId);
        data.put("documentCount", documents.size());
        data.put("chunkCount", chunks.size());
        data.put("totalCharacters", totalCharacters);
        data.put("typeDistribution", typeDistribution);

        String summary = "知识库 " + kbId + " 共有 " + documents.size() + " 篇文档、"
                + chunks.size() + " 个切片，正文合计 " + totalCharacters + " 个字符；"
                + "类型分布：" + (typeDistribution.isEmpty() ? "无" : typeDistribution.toString()) + "。";

        log.info("文档统计工具完成 | kbId={} | 文档={} | 切片={} | 字符={}",
                kbId, documents.size(), chunks.size(), totalCharacters);
        return ToolResult.ok(summary, data);
    }
}
