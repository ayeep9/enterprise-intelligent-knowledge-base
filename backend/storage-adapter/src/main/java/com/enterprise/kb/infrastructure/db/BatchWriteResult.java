package com.enterprise.kb.infrastructure.db;

/**
 * 批量写入结果，用于日志与测试断言。
 *
 * @param batchCount   实际执行的批次数
 * @param itemCount    提交的总条数
 * @param affectedRows 数据库返回的影响行数合计（UPSERT 语义下，更新过的行也计入）
 * @param elapsedMs    总耗时（毫秒）
 * @author 企业智能知识库项目组
 */
public record BatchWriteResult(int batchCount, int itemCount, int affectedRows, long elapsedMs) {
}
