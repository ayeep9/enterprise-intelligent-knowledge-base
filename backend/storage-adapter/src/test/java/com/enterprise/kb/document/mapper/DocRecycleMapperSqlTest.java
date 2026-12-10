package com.enterprise.kb.document.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-02/D7】回收站保留期改造的 Mapper SQL 契约测试。
 *
 * <p>D7 的核心是"删除变软、恢复有料、过期才真删"。这三件事全部由 SQL 语义决定：</p>
 * <ul>
 *   <li>删除必须写 {@code delete_time}——否则保留期无法判断；</li>
 *   <li>恢复必须清空 {@code delete_time}——否则恢复后的文档立刻又会被过期任务扫到；</li>
 *   <li>过期查询必须同时限定 {@code deleted = 1} 与 {@code delete_time < cutoff}——
 *       否则会把存活文档或者刚删的文档一起物理清理掉（这是不可逆的数据事故）。</li>
 * </ul>
 *
 * <p>与其起数据库跑集成测试，这里直接对注解文本做契约断言：便宜、稳定，
 * 且能在编译期就拦住"改错一行 SQL"这类高频回归。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02/D7 回收站 Mapper SQL 契约")
class DocRecycleMapperSqlTest {

    @Test
    @DisplayName("TC-D7-01 软删除写入 deleted=1 与 delete_time，且只作用于存活文档")
    void softDeleteWritesDeleteTime() {
        String sql = updateSqlOf(KbDocumentMapper.class, "softDeleteById");

        assertThat(sql).contains("deleted = 1");
        assertThat(sql).contains("delete_time = NOW()");
        assertThat(sql)
                .as("必须带 deleted = 0 条件，避免把已删除文档的删除时间刷成当前时间（变相延长保留期）")
                .contains("deleted = 0");
    }

    @Test
    @DisplayName("TC-D7-02 恢复清空 delete_time 并只作用于回收站中的文档")
    void restoreClearsDeleteTime() {
        String sql = updateSqlOf(KbDocumentMapper.class, "restoreDeleted");

        assertThat(sql).contains("deleted = 0");
        assertThat(sql).contains("delete_time = NULL");
        assertThat(sql).contains("deleted = 1");
    }

    @Test
    @DisplayName("TC-D7-03 过期分页只返回 deleted=1 且 delete_time 早于截止时间的文档")
    void pageExpiredFiltersDeletedAndCutoff() {
        String sql = selectSqlOf(KbDocumentMapper.class, "pageExpired");

        assertThat(sql).contains("deleted = 1");
        assertThat(sql).contains("delete_time");
        assertThat(sql).contains("#{cutoff}");
        assertThat(sql)
                .as("必须按删除时间升序，保证先删的先清理，且分页不会跳过记录")
                .contains("ORDER BY delete_time");
        assertThat(sql).contains("LIMIT #{limit}");

        String countSql = selectSqlOf(KbDocumentMapper.class, "countExpired");
        assertThat(countSql).contains("deleted = 1").contains("#{cutoff}");
    }

    @Test
    @DisplayName("TC-D7-04 永久清理只按主键删除回收站文档")
    void purgeDeletedTargetsSingleId() {
        Method method = methodOf(KbDocumentMapper.class, "purgeDeleted");
        Delete delete = method.getAnnotation(Delete.class);

        assertThat(delete).isNotNull();
        String sql = String.join(" ", Arrays.asList(delete.value()));
        assertThat(sql).contains("DELETE FROM kb_document").contains("#{id}").contains("deleted = 1");
    }

    @Test
    @DisplayName("TC-D7-05 恢复向量化把切片重置为待处理，永久清理按文档删切片")
    void chunkMapperSupportsRestoreAndPurge() {
        assertThat(updateSqlOf(KbChunkMapper.class, "resetVectorStatusByDocId"))
                .as("恢复后必须让切片重新进入向量化队列，否则检索永远命中不到")
                .contains("vector_status = 0")
                .contains("doc_id = #{docId}");

        Method deleteMethod = methodOf(KbChunkMapper.class, "deleteByDocId");
        assertThat(String.join(" ", Arrays.asList(deleteMethod.getAnnotation(Delete.class).value())))
                .contains("DELETE FROM kb_chunk")
                .contains("doc_id = #{docId}");
    }

    @Test
    @DisplayName("TC-D7-06 孤儿切片判定不再把回收站文档的切片当孤儿")
    void orphanChunksIgnoreRecycleBinDocuments() {
        String sql = selectSqlOf(KbChunkMapper.class, "selectOrphanChunks");

        assertThat(sql)
                .as("回收站文档的切片必须保留，否则恢复后只是空壳（正是 D7 要修的缺陷）")
                .contains("LEFT JOIN kb_document d ON d.id = c.doc_id")
                .contains("WHERE d.id IS NULL");
        assertThat(sql).doesNotContain("d.deleted = 1");
    }

    /**
     * 取方法上 {@link Select} 注解拼接后的 SQL。
     *
     * @param type        Mapper 接口
     * @param methodName  方法名
     * @return SQL 文本
     */
    private String selectSqlOf(Class<?> type, String methodName) {
        Select select = methodOf(type, methodName).getAnnotation(Select.class);
        assertThat(select).as("%s 必须标注 @Select", methodName).isNotNull();
        return String.join(" ", Arrays.asList(select.value()));
    }

    /**
     * 取方法上 {@link Update} 注解拼接后的 SQL。
     *
     * @param type       Mapper 接口
     * @param methodName 方法名
     * @return SQL 文本
     */
    private String updateSqlOf(Class<?> type, String methodName) {
        Update update = methodOf(type, methodName).getAnnotation(Update.class);
        assertThat(update).as("%s 必须标注 @Update", methodName).isNotNull();
        return String.join(" ", Arrays.asList(update.value()));
    }

    /**
     * 按名称取接口方法。
     *
     * @param type       Mapper 接口
     * @param methodName 方法名
     * @return 方法反射对象
     */
    private Method methodOf(Class<?> type, String methodName) {
        return Arrays.stream(type.getDeclaredMethods())
                .filter(m -> m.getName().equals(methodName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到方法：" + type.getSimpleName() + "#" + methodName));
    }
}
