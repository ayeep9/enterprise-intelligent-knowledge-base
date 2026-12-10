package com.enterprise.kb.monitor.service;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.monitor.dto.MonitorStatResponse;
import com.enterprise.kb.monitor.dto.ParseStatResponse;
import com.enterprise.kb.monitor.mapper.MonitorStatMapper;
import com.enterprise.kb.monitor.support.MonitorStatCache;
import com.enterprise.kb.monitor.support.MonitorStatSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 【P2-18】解析任务细分统计（支持时间范围）。
 *
 * <p><b>口径</b>（与文档一致，实现即契约）：</p>
 * <ul>
 *     <li>范围筛选作用于 <b>任务创建时间</b> {@code create_time}，两端可单独省略；</li>
 *     <li>成功率分母 = 范围内<b>已到终态</b>的任务数（状态 2/3/4/5），
 *         排队中(0)与运行中(1)不计入分母，否则"刚入队的一批任务"会把成功率拉低；</li>
 *     <li>平均/最大耗时只统计 {@code duration_ms} 非空的行（未执行过的任务没有耗时）。</li>
 * </ul>
 *
 * <p><b>缓存</b>：按 {@code create_time} 范围做不同 key（范围摘要的短哈希），
 * 同一范围 5 分钟内复用结果；实时计算失败时降级返回该范围的上次成功结果。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MonitorParseStatService {

    private final MonitorStatMapper statMapper;
    private final MonitorStatCache cache;

    /**
     * 解析任务细分统计。
     *
     * @param startTime 起始时间（可空）
     * @param endTime   结束时间（可空）
     * @return 统计响应（含缓存元信息）
     */
    public MonitorStatResponse<ParseStatResponse> parseStat(LocalDateTime startTime, LocalDateTime endTime) {
        validateRange(startTime, endTime);
        String variant = cache.variantOf(startTime, endTime);
        MonitorStatCache.Entry<ParseStatResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_PARSE_STAT, variant, ParseStatResponse.class,
                () -> compute(startTime, endTime));
        return MonitorStatResponse.of(entry.meta(), entry.data());
    }

    /**
     * 实时统计（包可见以便单测直接驱动）。
     *
     * @param startTime 起始时间（可空）
     * @param endTime   结束时间（可空）
     * @return 统计结果
     */
    ParseStatResponse compute(LocalDateTime startTime, LocalDateTime endTime) {
        Map<String, Object> row = statMapper.selectParseStatByRange(startTime, endTime);

        long queued = MonitorStatSupport.longValue(row, "queued");
        long running = MonitorStatSupport.longValue(row, "running");
        long success = MonitorStatSupport.longValue(row, "success");
        long retryable = MonitorStatSupport.longValue(row, "retryable_failed");
        long timeout = MonitorStatSupport.longValue(row, "timeout");
        long dead = MonitorStatSupport.longValue(row, "dead");
        long terminal = success + retryable + timeout + dead;
        long total = queued + running + terminal;

        double avgDuration = MonitorStatSupport.doubleValue(row, "avg_duration_ms");
        return new ParseStatResponse(
                startTime,
                endTime,
                total,
                queued,
                running,
                success,
                retryable,
                timeout,
                dead,
                terminal,
                MonitorStatSupport.rate(success, terminal),
                MonitorStatSupport.rate(retryable + timeout + dead, terminal),
                MonitorStatSupport.roundToLong(avgDuration),
                MonitorStatSupport.longValue(row, "max_duration_ms"),
                MonitorStatSupport.longValue(row, "retry_count_total"));
    }

    /**
     * 校验时间范围（避免"起始晚于结束"这种无意义查询静默返回全 0）。
     *
     * @param startTime 起始时间
     * @param endTime   结束时间
     */
    private void validateRange(LocalDateTime startTime, LocalDateTime endTime) {
        if (startTime != null && endTime != null && startTime.isAfter(endTime)) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "起始时间不能晚于结束时间");
        }
    }
}
