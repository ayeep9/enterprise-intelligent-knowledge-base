package com.enterprise.kb.agent.tool;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.enterprise.kb.agent.config.AgentProperties;
import com.enterprise.kb.agent.core.AgentTool;
import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.mapper.KbDocumentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工具③：文档信息抽取。
 *
 * <p>从指定文档的切片中抽取<b>某一类</b>信息（金额、日期、条款号、比例等），
 * 返回命中片段及其在原文中的字符偏移。</p>
 *
 * <p><b>和向量检索的区别</b>：向量检索回答"哪几段和问题相关"，
 * 抽取回答"这份文档里的金额是多少"。前者是召回，后者是定位到具体字段——
 * 用户问"合同金额"时，想要的是那个数字，不是"可能包含金额的三个段落"。</p>
 *
 * <p><b>抽取目标决定用哪种模式</b>：问金额就用金额正则，问日期就用日期正则。
 * 只做关键词匹配会把"金额"二字所在的整句捞出来（往往是"本合同金额条款见附件"这类空话），
 * 而正则能直接命中"人民币壹拾万元"这种真正的答案。</p>
 *
 * <p>返回片段带字符偏移，方便前端在原文中高亮定位——抽取结果不可溯源就等于不可信。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TextExtractionTool implements AgentTool {

    /** 工具名 */
    public static final String TOOL_NAME = "text_extraction";

    /** 分句：按中英文句末标点与换行切分，保留标点 */
    private static final Pattern SENTENCE = Pattern.compile("[^。！？；;\\n\\r]+[。！？；;]?");

    /** 金额类：数字 + 货币单位/量词 */
    private static final Pattern MONEY = Pattern.compile(
            "(?:人民币|RMB|￥|¥|\\$)?\\s*\\d[\\d,]*(?:\\.\\d+)?\\s*(?:亿元|万元|千元|百元|元|美元|USD|块)");

    /** 日期 / 期限类 */
    private static final Pattern DATE = Pattern.compile(
            "\\d{4}\\s*[-/年.]\\s*\\d{1,2}\\s*[-/月.]\\s*\\d{1,2}\\s*日?"
                    + "|\\d{1,3}\\s*个?\\s*(?:工作日|自然日|日历日|小时|天|日|个月|月|年)");

    /** 条款类：第X条 / 第X款 */
    private static final Pattern CLAUSE = Pattern.compile("第[一二三四五六七八九十百零〇\\d]+\\s*[条款项]");

    /** 比例类 */
    private static final Pattern RATIO = Pattern.compile(
            "\\d+(?:\\.\\d+)?\\s*(?:%|％)|百分之[一二三四五六七八九十百零〇\\d]+");

    /** 抽取目标关键词 → 模式，按序匹配，命中即用 */
    private static final Map<String, Pattern> TARGET_PATTERNS = buildTargetPatterns();

    private final KbDocumentMapper documentMapper;
    private final KbChunkMapper chunkMapper;
    private final AgentProperties agentProperties;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "从指定文档中抽取某一类具体信息，支持金额、日期/期限、条款号、比例等目标，"
                + "返回命中原文片段及其在文档中的字符位置。需要先通过其他工具获得文档ID。";
    }

    @Override
    public List<ToolParameter> parameters() {
        return List.of(
                new ToolParameter("documentId", "integer", "目标文档ID", true),
                new ToolParameter("target", "string", "抽取目标，例如：金额、日期、条款、比例", true),
                new ToolParameter("limit", "integer", "最多返回的片段数，可选", false));
    }

    @Override
    public ToolResult execute(Map<String, Object> arguments, AgentContext context) {
        Long documentId = AgentTool.longArg(arguments, "documentId");
        if (documentId == null) {
            return ToolResult.fail("参数错误：缺少必填参数 documentId");
        }
        String target;
        try {
            target = AgentTool.requireStringArg(arguments, "target");
        } catch (IllegalArgumentException ex) {
            return ToolResult.fail("参数错误：" + ex.getMessage());
        }

        KbDocument document = documentMapper.selectById(documentId);
        if (document == null) {
            return ToolResult.fail("文档 " + documentId + " 不存在或已删除。");
        }
        List<Long> visible = context.visibleKbIds() == null ? List.of() : context.visibleKbIds();
        if (!visible.contains(document.getKbId())) {
            return ToolResult.fail("无权访问文档 " + documentId + " 所在的知识库 " + document.getKbId() + "。");
        }

        List<KbChunk> chunks = chunkMapper.selectList(
                Wrappers.<KbChunk>lambdaQuery()
                        .eq(KbChunk::getDocId, documentId)
                        .orderByAsc(KbChunk::getChunkIndex));
        if (chunks.isEmpty()) {
            return ToolResult.fail("文档《" + document.getFileName() + "》尚未解析出切片，无法抽取信息。");
        }

        Pattern pattern = resolvePattern(target);
        int limit = Math.max(1, AgentTool.intArg(arguments, "limit", agentProperties.getMaxFragmentsPerStep()));
        int maxChars = Math.max(50, agentProperties.getMaxFragmentChars());

        List<Map<String, Object>> fragments = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (KbChunk chunk : chunks) {
            if (fragments.size() >= limit) {
                break;
            }
            collectFragments(chunk, target, pattern, maxChars, limit, fragments, seen);
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("documentId", documentId);
        data.put("docName", document.getFileName());
        data.put("kbId", document.getKbId());
        data.put("target", target);
        data.put("category", categoryOf(target));
        data.put("chunkCount", chunks.size());
        data.put("matchCount", fragments.size());
        data.put("fragments", fragments);

        if (fragments.isEmpty()) {
            String summary = "在《" + document.getFileName() + "》的 " + chunks.size()
                    + " 个切片中未找到与「" + target + "」相关的具体内容。";
            log.info("信息抽取工具无命中 | docId={} | target={}", documentId, target);
            return ToolResult.ok(summary, data);
        }

        StringBuilder summary = new StringBuilder();
        summary.append("从《").append(document.getFileName()).append("》中抽取到 ")
                .append(fragments.size()).append(" 处与「").append(target).append("」相关的内容：");
        for (int i = 0; i < fragments.size(); i++) {
            summary.append("\n").append(i + 1).append(". ")
                    .append(fragments.get(i).get("fragment"));
        }

        log.info("信息抽取工具完成 | docId={} | target={} | 命中={}", documentId, target, fragments.size());
        return ToolResult.ok(summary.toString(), data);
    }

    /**
     * 在单个切片内抽取片段。
     *
     * @param chunk     切片
     * @param target    抽取目标
     * @param pattern   抽取模式
     * @param maxChars  片段最大字符数
     * @param limit     片段上限
     * @param fragments 结果收集器
     * @param seen      已收录片段（去重）
     */
    private void collectFragments(KbChunk chunk, String target, Pattern pattern, int maxChars,
                                  int limit, List<Map<String, Object>> fragments, Set<String> seen) {
        String content = chunk.getContent() == null ? "" : chunk.getContent();
        Matcher matcher = SENTENCE.matcher(content);
        while (matcher.find() && fragments.size() < limit) {
            String sentence = matcher.group().strip();
            if (sentence.length() < 2) {
                continue;
            }
            // 命中条件：句子里出现抽取目标，或者句子里出现该目标对应的具体值（金额/日期/条款号）
            boolean targetHit = sentence.contains(target);
            Matcher valueMatcher = pattern.matcher(sentence);
            boolean valueHit = valueMatcher.find();
            if (!targetHit && !valueHit) {
                continue;
            }
            String fragment = AgentTool.truncate(sentence, maxChars);
            if (!seen.add(fragment)) {
                continue;
            }

            int offsetInChunk = matcher.start() + (matcher.group().length() - matcher.group().stripLeading().length());
            int base = chunk.getCharStart() == null ? 0 : chunk.getCharStart();
            Matcher value = pattern.matcher(sentence);
            String matched = value.find() ? value.group() : "";

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chunkId", chunk.getId());
            item.put("chunkIndex", chunk.getChunkIndex());
            item.put("charStart", base + offsetInChunk);
            item.put("charEnd", base + offsetInChunk + sentence.length());
            item.put("fragment", fragment);
            item.put("matched", matched);
            item.put("by", valueHit ? "value" : "keyword");
            fragments.add(item);
        }
    }

    /**
     * 根据抽取目标选择模式。
     *
     * @param target 抽取目标
     * @return 模式；无匹配时返回一个永不命中的模式，退化为纯关键词匹配
     */
    private Pattern resolvePattern(String target) {
        for (Map.Entry<String, Pattern> entry : TARGET_PATTERNS.entrySet()) {
            if (target.contains(entry.getKey())) {
                return entry.getValue();
            }
        }
        return Pattern.compile("(?!)");
    }

    /**
     * 抽取目标的类别名，用于响应与日志。
     *
     * @param target 抽取目标
     * @return 类别名
     */
    private String categoryOf(String target) {
        for (String key : TARGET_PATTERNS.keySet()) {
            if (target.contains(key)) {
                return key;
            }
        }
        return "通用关键词";
    }

    /**
     * 构建抽取目标到模式的映射。
     *
     * @return 映射表（保持插入顺序，先精确后宽泛）
     */
    private static Map<String, Pattern> buildTargetPatterns() {
        Map<String, Pattern> map = new LinkedHashMap<>();
        map.put("金额", MONEY);
        map.put("费用", MONEY);
        map.put("价格", MONEY);
        map.put("预算", MONEY);
        map.put("报价", MONEY);
        map.put("日期", DATE);
        map.put("时间", DATE);
        map.put("期限", DATE);
        map.put("工期", DATE);
        map.put("条款", CLAUSE);
        map.put("规定", CLAUSE);
        map.put("比例", RATIO);
        map.put("百分比", RATIO);
        return map;
    }
}
