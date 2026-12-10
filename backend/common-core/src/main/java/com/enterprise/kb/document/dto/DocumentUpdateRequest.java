package com.enterprise.kb.document.dto;

import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

/**
 * 【P2-21】文档更新请求（标题 / 内容变更）。
 *
 * <p>两个字段都可不传，但**至少传一个**（由服务层校验）：
 * 只传 {@code fileName} 就是"重命名"，只传 {@code content} 就是"改内容"，都传就是两者一起改。</p>
 *
 * <p><b>内容落在哪里</b>：本项目文档正文存在 {@code kb_chunk.content}（解析切片），
 * {@code kb_document} 本身没有正文字段。因此"文档内容更新"= 用新文本**替换**该文档的切片
 * （写成单条切片，重置向量化状态为"待向量化"），文档切片数同步更新。</p>
 *
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
public class DocumentUpdateRequest {

    /** 文档标题（新文件名，含扩展名；不传表示不改标题） */
    @Size(max = 255, message = "文档标题长度不能超过 255")
    private String fileName;

    /** 文档完整文本（不传表示不改内容；传空串表示清空正文） */
    @Size(max = 200_000, message = "文档内容长度不能超过 200000 字符")
    private String content;

    /** 备注（会写入版本快照的 remark） */
    @Size(max = 255, message = "备注长度不能超过 255")
    private String remark;

    /**
     * 是否至少提供了一个变更字段。
     *
     * @return true 表示有内容可更新
     */
    public boolean hasAnyChange() {
        return (fileName != null && !fileName.isBlank()) || content != null;
    }
}
