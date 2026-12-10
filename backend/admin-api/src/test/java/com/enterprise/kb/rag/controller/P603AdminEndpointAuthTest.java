package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import com.enterprise.kb.document.controller.DocRecycleController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-03 任务 1.3 / 2.2】高危运维入口的权限与审计契约用例。
 *
 * <p>T-001 的教训是：接口"能调通"不代表"调的人该能调"。
 * 这里用反射把契约钉死——权限码写错、审计注解漏掉、映射方法改回 GET，
 * 任一退化都会在门禁里立刻红，而不是等实机测试才发现 viewer 能触发 Milvus 操作。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-03 高危运维入口权限与审计")
class P603AdminEndpointAuthTest {

    @Test
    @DisplayName("TC-P603-R1 回收站向量补偿：管理员权限码 + POST 映射 + 审计动作")
    void recycleCompensateRequiresAdminAndAudits() throws Exception {
        Method method = DocRecycleController.class.getMethod("compensateVector", Long.class);

        PreAuthorize preAuthorize = method.getAnnotation(PreAuthorize.class);
        assertThat(preAuthorize).isNotNull();
        assertThat(preAuthorize.value())
                .as("补偿会真实调用 Milvus，必须挂在仅管理员持有的权限码上")
                .isEqualTo("hasAuthority('doc:recycle:remove')");

        PostMapping postMapping = method.getAnnotation(PostMapping.class);
        assertThat(postMapping).isNotNull();
        assertThat(postMapping.value()).containsExactly("/{id}/vector-compensate");

        AuditLog auditLog = method.getAnnotation(AuditLog.class);
        assertThat(auditLog).isNotNull();
        assertThat(auditLog.module()).isEqualTo("RECYCLE");
        assertThat(auditLog.action()).isEqualTo("COMPENSATE_VECTOR");
        assertThat(auditLog.snapshotType()).isEqualTo("DOCUMENT");
    }

    @Test
    @DisplayName("TC-P603-R2 Milvus 运维接口：状态与实例查询仅 admin 权限码可访问")
    void milvusOpsEndpointsRequireAdminAuthority() throws Exception {
        Method status = MilvusOpsController.class.getMethod("status");
        Method instances = MilvusOpsController.class.getMethod("instances");

        for (Method method : new Method[]{status, instances}) {
            PreAuthorize preAuthorize = method.getAnnotation(PreAuthorize.class);
            assertThat(preAuthorize).as("%s 必须带 @PreAuthorize", method.getName()).isNotNull();
            assertThat(preAuthorize.value()).isEqualTo("hasAuthority('rag:vector:rebuild')");
            assertThat(method.getAnnotation(GetMapping.class))
                    .as("%s 必须是只读 GET", method.getName()).isNotNull();
        }
    }

    @Test
    @DisplayName("TC-P603-R3 回收站列表支持按删除时间筛选（参数契约不丢）")
    void recycleListAcceptsDeleteTimeFilters() throws Exception {
        Method list = DocRecycleController.class.getMethod("list", Long.class, String.class,
                java.time.LocalDateTime.class, java.time.LocalDateTime.class,
                java.time.LocalDateTime.class, java.time.LocalDateTime.class, long.class, long.class);

        assertThat(list.getAnnotation(GetMapping.class)).isNotNull();
        assertThat(list.getParameterCount()).isEqualTo(8);
    }
}
