package com.enterprise.kb.rag.rerank.strategy;

import com.enterprise.kb.rag.dto.RagChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 【P3-17】关闭重排：原样返回融合结果。
 *
 * <p>存在的意义有两个：</p>
 * <ol>
 *     <li>让"策略工厂"永远能拿到一个确定的对象，调用方不必在每处都写
 *         {@code if (strategy != NONE)}；</li>
 *     <li>{@code enabled=true + strategy=none} 是"把重排层打开但仍不重排"的合法组合，
 *         用于灰度上线（先确认链路通，再切策略）。</li>
 * </ol>
 *
 * <p><b>不改输入</b>：返回的是只读副本，绝不为了"看起来重排过"而重建对象——
 * 一旦重建就可能在复制时丢掉字段（比如 charStart/charEnd），下游裁剪就会错位。</p>
 *
 * @author 企业智能知识库项目组
 */
@Slf4j
@Component
public class NoOpRerankService implements RerankService {

    @Override
    public List<RagChunk> rerank(List<RagChunk> fusedChunkList, AuthorizedScope scope) {
        if (fusedChunkList == null || fusedChunkList.isEmpty()) {
            return List.of();
        }
        return List.copyOf(fusedChunkList);
    }

    @Override
    public RerankStrategy strategy() {
        return RerankStrategy.NONE;
    }
}
