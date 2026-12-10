package com.enterprise.kb.agent.controller;

import com.enterprise.kb.agent.core.AgentRun;
import com.enterprise.kb.agent.core.AgentStep;
import com.enterprise.kb.agent.dto.AgentQueryRequest;
import com.enterprise.kb.agent.service.AgentService;
import com.enterprise.kb.common.api.Result;
import com.enterprise.kb.common.security.SecurityUtils;
import com.enterprise.kb.log.QueryLogStore;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * 智能体（ReAct）接口。
 *
 * <p><b>为什么只有一个接口</b>：Agent 的能力边界由"有哪些工具"决定，
 * 而工具是服务端的内部能力，不应该让调用方逐个指定——
 * 那等于把编排责任推回给前端，Agent 就退化成了一个工具网关。
 * 调用方只描述问题，由规划器决定用哪些工具、用几轮。</p>
 *
 * <p><b>权限沿用 {@code kb:search}</b>：本阶段 Agent 的全部工具都是只读的
 * （检索、统计、抽取），且都在调用者可见的知识库范围内操作，
 * 因此复用检索权限点，不新增权限项——也就无需改动权限表与初始化数据。</p>
 *
 * @author 企业智能知识库项目组
 */
@Validated
@Tag(name = "09-智能体（ReAct）", description = "多轮工具调用的轻量 Agent：检索、统计、抽取")
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentController {

    private final AgentService agentService;
    private final QueryLogStore queryLogStore;

    /**
     * 运行 Agent：由服务端规划器自主选择工具并多轮调用，最终给出结论。
     *
     * @param request 运行请求
     * @return 运行结果（含最终回答与完整的思考/工具调用历史）
     */
    @Operation(summary = "运行 Agent（ReAct）",
            description = "默认本地模拟模式（确定性规则，无需大模型密钥）；"
                    + "配置 kb.agent.mode=llm 后切换为大模型 Function Calling 驱动，业务代码不变。"
                    + "响应同时返回最终回答与每一轮的思考、工具、参数、观测结果，便于核对结论来源")
    @PreAuthorize("hasAuthority('kb:search')")
    @PostMapping("/run")
    public Result<AgentRun> run(@Valid @RequestBody AgentQueryRequest request) {
        AgentRun run = agentService.run(request.getQuery(), request.getKbIds(), request.getTopK());

        // 查询日志（阶段8，R-20）：在"用户可见的入口"记录一次，便于统计工具链与收敛轮数。
        // 刻意放在 Controller 而不是 AgentService：对话链路会直接调用 AgentService，
        // 若在 Service 里记录，一次对话会产生"chat + agent"两条重复计数
        queryLogStore.record(QueryLogStore.QueryLogEntry.builder()
                .timestamp(System.currentTimeMillis())
                .userId(SecurityUtils.getCurrentUserIdOrNull())
                .username(SecurityUtils.getLoginUserOrNull() == null
                        ? null : SecurityUtils.getLoginUserOrNull().getUsername())
                .source(QueryLogStore.SOURCE_AGENT)
                .query(request.getQuery())
                .strategy(String.join(">", toolChain(run)))
                .hitCount(run.steps().size())
                .rounds(run.rounds())
                .elapsedMs(run.elapsedMs())
                .success(run.terminated())
                .build());

        return Result.ok(run);
    }

    /**
     * 提取本次运行的工具链（去重，保持调用顺序）。
     *
     * @param run 运行结果
     * @return 工具名列表
     */
    private List<String> toolChain(AgentRun run) {
        List<String> tools = new ArrayList<>();
        for (AgentStep step : run.steps()) {
            if (step.toolName() != null && !tools.contains(step.toolName())) {
                tools.add(step.toolName());
            }
        }
        return tools;
    }
}
