package com.enterprise.kb.infrastructure.db;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 批量写入配置，对应 {@code kb.db.batch.*}。
 *
 * <p><b>为什么要批量写</b>：解析落库原来是"逐条 INSERT"，一个文档几十个切片就有几十次
 * 往返。批量 UPSERT 把往返次数压到 {@code ceil(切片数 / chunk-size)} 次，
 * 事务持有锁的时间随之大幅缩短，与 R-22 观测到的
 * {@code uk_chunk_doc_index} 尾部间隙锁争抢窗口成正比地缩小。</p>
 *
 * <p>批次不宜过大：单条 SQL 过大既会撑大 {@code max_allowed_packet} 占用，
 * 也会让行锁的影响范围在一条语句里扩散得更广。50 条（按 512 token 切片约 120KB）
 * 是"往返次数少"与"单语句锁范围可控"之间的折中值。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "kb.db.batch")
public class BatchWriteProperties {

    /** 每个批次写入的切片条数；小于 1 时按 1 处理（即退化为逐条写入） */
    private int chunkSize = 50;
}
