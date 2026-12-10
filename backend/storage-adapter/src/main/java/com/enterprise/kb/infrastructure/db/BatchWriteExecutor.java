package com.enterprise.kb.infrastructure.db;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * 通用批量写入执行器（分批 + 统计 + 失败归类）。
 *
 * <p>只做三件事，且与具体业务表无关（真正的 SQL 由调用方以 {@code batchWriter} 传入）：</p>
 * <ol>
 *   <li><b>分批</b>：按 {@code kb.db.batch.chunk-size} 切成小数组。
 *       单条 SQL 过大会让行锁影响范围在同一条语句里扩散，分批是"性能"与"锁范围"的折中。</li>
 *   <li><b>统计</b>：批次数量、总条数、影响行数、耗时写进日志，便于性能观测与回归对比。</li>
 *   <li><b>失败归类</b>：任一批失败即抛 {@link BatchWriteException}（带批次上下文，
 *       原始异常挂在 cause 上）。因为是运行时异常，事务会整批回滚，
 *       并沿原有链路进入 R-22 的死锁重试或解析失败标记——<b>不会静默丢数据</b>。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BatchWriteExecutor {

    private final BatchWriteProperties properties;

    /**
     * 按配置的批次大小写入。
     *
     * @param action      动作描述，用于日志定位（如"解析落库切片 documentId=1"）
     * @param items       待写入数据；为空时直接返回，不产生任何 SQL
     * @param batchWriter 单批写入动作，入参为本批数据，返回影响行数
     * @param <T>         数据类型
     * @return 批量写入结果
     */
    public <T> BatchWriteResult writeInBatches(String action, List<T> items, ToIntFunction<List<T>> batchWriter) {
        if (items == null || items.isEmpty()) {
            log.debug("批量写入跳过：无待写入数据 | 操作={}", action);
            return new BatchWriteResult(0, 0, 0, 0L);
        }

        int size = batchSize();
        int totalBatches = (items.size() + size - 1) / size;
        long startAt = System.currentTimeMillis();
        int affectedRows = 0;
        int writtenItems = 0;

        for (int batchNo = 1; batchNo <= totalBatches; batchNo++) {
            int from = (batchNo - 1) * size;
            int to = Math.min(from + size, items.size());
            // subList 是视图，不复制数据；MyBatis 的 foreach 会正常迭代它
            List<T> batch = new ArrayList<>(items.subList(from, to));
            try {
                affectedRows += batchWriter.applyAsInt(batch);
                writtenItems += batch.size();
                log.debug("批量写入单批完成 | 操作={} | 批次={}/{} | 本批条数={}",
                        action, batchNo, totalBatches, batch.size());
            } catch (RuntimeException ex) {
                throw BatchWriteException.of(action, batchNo, totalBatches, batch.size(), writtenItems, ex);
            }
        }

        long elapsedMs = System.currentTimeMillis() - startAt;
        log.info("批量写入完成 | 操作={} | 批次数量={} | 总条数={} | 影响行数={} | 批次大小={} | 耗时={}ms",
                action, totalBatches, items.size(), affectedRows, size, elapsedMs);
        return new BatchWriteResult(totalBatches, items.size(), affectedRows, elapsedMs);
    }

    /**
     * 实际生效的批次大小（配置容错：小于 1 视为 1，即退化为逐条写入）。
     *
     * @return 批次大小
     */
    public int batchSize() {
        return Math.max(1, properties.getChunkSize());
    }
}
