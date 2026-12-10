package com.enterprise.kb.document;

import com.enterprise.kb.document.entity.KbChunk;
import com.enterprise.kb.document.entity.KbDocument;
import com.enterprise.kb.document.mapper.KbChunkMapper;
import com.enterprise.kb.document.service.DocumentTextStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 【P2-21】文档正文读写单元测试。
 *
 * <p>正文是快照的一切来源，这里把三个口径钉死：切片<b>按序</b>拼接、空文档返回空串（不返回 null）、
 * 替换正文时切片字段（偏移/token/向量化状态）必须正确重置。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P2-21：文档正文读写（切片）")
@org.junit.jupiter.api.Tag("unit")
class DocumentTextStoreTest {

    private final KbChunkMapper chunkMapper = mock(KbChunkMapper.class);

    private final DocumentTextStore textStore = new DocumentTextStore(chunkMapper);

    @Test
    @DisplayName("TC-T1：全文按 chunk_index 顺序用换行拼接")
    void shouldAssembleTextInChunkOrder() {
        when(chunkMapper.selectList(any())).thenReturn(List.of(chunk(0, "第一段"), chunk(1, "第二段")));

        assertThat(textStore.assembleText(100L)).isEqualTo("第一段\n第二段");
    }

    @Test
    @DisplayName("TC-T1：没有切片时返回空串而不是 null（便于直接落库/展示）")
    void shouldReturnEmptyTextWhenNoChunk() {
        when(chunkMapper.selectList(any())).thenReturn(List.of());

        assertThat(textStore.assembleText(100L)).isEmpty();
    }

    @Test
    @DisplayName("TC-T2：替换正文会先删旧切片，再写一条带正确偏移/token/向量化状态的切片")
    void shouldReplaceChunksWithSingleChunk() {
        KbDocument document = document(100L);
        String text = "新的正文内容";

        int count = textStore.replaceText(document, text);

        assertThat(count).isEqualTo(1);
        verify(chunkMapper).delete(any());
        ArgumentCaptor<KbChunk> captor = ArgumentCaptor.forClass(KbChunk.class);
        verify(chunkMapper).insert(captor.capture());
        KbChunk saved = captor.getValue();
        assertThat(saved.getDocId()).isEqualTo(100L);
        assertThat(saved.getKbId()).isEqualTo(7L);
        assertThat(saved.getChunkIndex()).isZero();
        assertThat(saved.getContent()).isEqualTo(text);
        assertThat(saved.getContentLength()).isEqualTo(text.length());
        assertThat(saved.getCharStart()).isZero();
        assertThat(saved.getCharEnd()).isEqualTo(text.length());
        assertThat(saved.getTokenCount()).isPositive();
        assertThat(saved.getVectorStatus())
                .as("替换正文后必须回到待向量化，提示检索侧需要重建")
                .isEqualTo(KbChunk.VECTOR_STATUS_PENDING);
    }

    @Test
    @DisplayName("TC-T2：传入空文本等于清空正文（只删切片，不写空切片）")
    void shouldOnlyDeleteWhenTextBlank() {
        KbDocument document = document(100L);

        assertThat(textStore.replaceText(document, "   ")).isZero();
        assertThat(textStore.replaceText(document, null)).isZero();
        verify(chunkMapper, times(2)).delete(any());
        verify(chunkMapper, times(0)).insert(any(KbChunk.class));
    }

    @Test
    @DisplayName("TC-T3：切片数统计（selectCount 返回 null 时按 0 处理）")
    void shouldCountChunksToleratingNull() {
        when(chunkMapper.selectCount(any())).thenReturn(null);
        assertThat(textStore.countChunks(100L)).isZero();

        when(chunkMapper.selectCount(any())).thenReturn(3L);
        assertThat(textStore.countChunks(100L)).isEqualTo(3);
    }

    private static KbChunk chunk(int index, String content) {
        KbChunk chunk = new KbChunk();
        chunk.setChunkIndex(index);
        chunk.setContent(content);
        return chunk;
    }

    private static KbDocument document(Long id) {
        KbDocument document = new KbDocument();
        document.setId(id);
        document.setKbId(7L);
        document.setFileName("制度.txt");
        return document;
    }
}
