package com.enterprise.kb.monitor.service;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import com.enterprise.kb.monitor.dto.DlStatResponse;
import com.enterprise.kb.monitor.dto.MonitorStatResponse;
import com.enterprise.kb.monitor.mapper.MonitorStatMapper;
import com.enterprise.kb.monitor.support.MonitorStatCache;
import com.enterprise.kb.monitor.support.MonitorStatSupport;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 【P2-18】向量删除死信细分统计（支持时间范围）。
 *
 * <p><b>口径</b>：范围筛选作用于死信记录的 {@code create_time}；
 * 成功率分母是范围内全部死信记录（{@code status = 1} 为补偿成功，
 * {@code 0/2} 为尚未成功），因此"重试成功率"直接回答
 * "这段时间积压的死信里有多少已经被补偿掉了"。</p>
 *
 * <p>另外给出"最久待重试死信的创建时间"：只看数量无法区分
 * "持续有新死信但都被及时处理"与"有几条死信卡了几周"，
 * 这两个运维结论需要的动作完全不同。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MonitorDeadLetterStatService {

    private final MonitorStatMapper statMapper;
    private final MonitorStatCache cache;

    /**
     * 死信细分统计。
     *
     * @param startTime 起始时间（可空）
     * @param endTime   结束时间（可空）
     * @return 统计响应（含缓存元信息）
     */
    public MonitorStatResponse<DlStatResponse> dlStat(LocalDateTime startTime, LocalDateTime endTime) {
        validateRange(startTime, endTime);
        String variant = cache.variantOf(startTime, endTime);
        MonitorStatCache.Entry<DlStatResponse> entry = cache.getOrLoad(
                MonitorStatCache.NAME_DL_STAT, variant, DlStatResponse.class,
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
    DlStatResponse compute(LocalDateTime startTime, LocalDateTime endTime) {
        Map<String, Object> row = statMapper.selectDeadLetterStatByRange(startTime, endTime);

        long total = MonitorStatSupport.longValue(row, "total");
        long success = MonitorStatSupport.longValue(row, "success");
        return new DlStatResponse(
                startTime,
                endTime,
                total,
                MonitorStatSupport.longValue(row, "pending"),
                success,
                MonitorStatSupport.longValue(row, "archived"),
                MonitorStatSupport.rate(success, total),
                MonitorStatSupport.doubleValue(row, "avg_retry_count"),
                MonitorStatSupport.longValue(row, "max_retry_count"),
                MonitorStatSupport.dateTime(row, "oldest_pending_time"));
    }

    /**
     * 校验时间范围。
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
