package com.enterprise.kb.rag.history.archive;

import com.enterprise.kb.rag.entity.KbRagHistoryOutbox;

import java.nio.file.Path;
import java.util.List;

/**
 * 【P4-07】死信 CSV 归档发送器：把"已经导出到本地的 CSV"再往最终归档目标投递一份。
 *
 * <p><b>调用时序</b>：{@code 死信 TTL 到期 → 导出 CSV（必做，失败也继续丢弃） → 异步归档}
 * ——归档永远是导出之后的旁路动作，任何失败都只埋点，不影响丢弃主流程。</p>
 *
 * <p><b>为什么是接口 + 多实现</b>：本地卷、MinIO、未来的 OSS/S3 只是"目的地"不同，
 * 调用方（{@code DeadLetterArchiveService}）不该关心细节；新增目的地只要再写一个实现并声明
 * {@link #mode()}，不碰调用方。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface DeadLetterArchiveSender {

    /**
     * 该实现对应的归档模式（与 {@code app.rag.outbox.archive-mode} 取值一致）。
     *
     * @return {@code local} / {@code minio}
     */
    String mode();

    /**
     * 归档一份 CSV。
     *
     * <p>实现必须自己保证"幂等可重试"：同一文件被重复归档时，对象名带时间戳，
     * 因此天然不会互相覆盖；不要抛受检异常，失败直接抛 RuntimeException 由调用方统一埋点。</p>
     *
     * @param csv  已写好的 CSV 文件（调用方保证存在且非空）
     * @param rows 该 CSV 对应的死信记录（供实现读取元信息，可用 null）
     * @return 归档结果
     */
    ArchiveResult archive(Path csv, List<KbRagHistoryOutbox> rows);

    /**
     * 归档结果。
     *
     * @param archived 是否真的完成归档（local 模式恒 true：文件已经在目标位置）
     * @param location 归档位置（本地绝对路径或对象名）
     * @param note     备注（降级原因等），可为空
     */
    record ArchiveResult(boolean archived, String location, String note) {

        /**
         * 成功结果。
         *
         * @param location 位置
         * @return 结果
         */
        public static ArchiveResult ok(String location) {
            return new ArchiveResult(true, location, "");
        }

        /**
         * 降级结果（未上传但仍视为"有本地副本"）。
         *
         * @param location 本地位置
         * @param note     降级原因
         * @return 结果
         */
        public static ArchiveResult degraded(String location, String note) {
            return new ArchiveResult(false, location, note);
        }
    }
}
