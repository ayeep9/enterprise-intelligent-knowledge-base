package com.enterprise.kb.rag.controller;

import com.enterprise.kb.audit.annotation.AuditLog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-04 任务 4.2 / 5.1】新增高危运维入口的权限与审计契约用例。
 *
 * <p>冷却队列清空、手动重置 Milvus 客户端、检索缓存总开关，三者都会直接改变线上行为：
 * 前者丢弃失败现场，中者重建连接，后者让检索绕过缓存（延迟与 Milvus 压力立刻上升）。
 * 因此它们的"谁能调、用什么方法、是否留审计"必须是可被门禁拦下来的硬契约，
 * 而不是靠 review 时肉眼确认。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-04 新增运维入口权限与审计")
class P604AdminEndpointAuthTest {

    @Test
    @DisplayName("TC-P604-R1 冷却队列清空：admin 权限码 + POST + 审计动作")
    void clearCooldownQueueRequiresAdminAndAudits() throws Exception {
        Method method = MilvusOpsController.class.getMethod("clearCooldownQueue", String.class);

        assertThat(method.getAnnotation(PreAuthorize.class))
                .as("清空冷却队列会丢失失败现场，只允许管理员操作")
                .isNotNull();
        assertThat(method.getAnnotation(PreAuthorize.class).value())
                .isEqualTo("hasAuthority('rag:vector:rebuild')");
        assertThat(method.getAnnotation(PostMapping.class).value()).containsExactly("/cooldown/clear");
        AuditLog auditLog = method.getAnnotation(AuditLog.class);
        assertThat(auditLog).isNotNull();
        assertThat(auditLog.module()).isEqualTo("VECTOR");
        assertThat(auditLog.action()).isEqualTo("MILVUS_COOLDOWN_QUEUE_CLEAR");
    }

    @Test
    @DisplayName("TC-P604-R2 手动重置客户端：admin 权限码 + POST + 审计动作")
    void resetClientRequiresAdminAndAudits() throws Exception {
        Method method = MilvusOpsController.class.getMethod("reset", String.class);

        assertThat(method.getAnnotation(PreAuthorize.class)).isNotNull();
        assertThat(method.getAnnotation(PreAuthorize.class).value())
                .isEqualTo("hasAuthority('rag:vector:rebuild')");
        assertThat(method.getAnnotation(PostMapping.class).value()).containsExactly("/reset");
        AuditLog auditLog = method.getAnnotation(AuditLog.class);
        assertThat(auditLog).isNotNull();
        assertThat(auditLog.action()).isEqualTo("MILVUS_CLIENT_MANUAL_RESET");
    }

    @Test
    @DisplayName("TC-P604-R3 检索缓存开关：admin 权限码 + POST + 审计动作 + 原因参数可追溯")
    void cacheSwitchRequiresAdminAndAudits() throws Exception {
        Method switchMethod = RetrievalCacheOpsController.class.getMethod("switchCache", boolean.class, String.class);

        assertThat(switchMethod.getAnnotation(PreAuthorize.class).value())
                .isEqualTo("hasAuthority('rag:vector:rebuild')");
        assertThat(switchMethod.getAnnotation(PostMapping.class).value()).containsExactly("/switch");
        AuditLog auditLog = switchMethod.getAnnotation(AuditLog.class);
        assertThat(auditLog).isNotNull();
        assertThat(auditLog.module()).isEqualTo("CACHE");
        assertThat(auditLog.action()).isEqualTo("RETRIEVAL_CACHE_SWITCH");
        assertThat(switchMethod.getParameters()[1].getAnnotation(RequestParam.class))
                .as("缺少 reason 参数时审计只剩一个布尔值，事后无法解释为什么关缓存")
                .isNotNull();
    }

    @Test
    @DisplayName("TC-P604-R4 只读运维查询保持 GET，且与写操作共用同一 admin 权限码")
    void readOnlyOpsStayGet() throws Exception {
        Method cacheStatus = RetrievalCacheOpsController.class.getMethod("status");
        assertThat(cacheStatus.getAnnotation(GetMapping.class)).isNotNull();
        assertThat(cacheStatus.getAnnotation(PreAuthorize.class).value())
                .isEqualTo("hasAuthority('rag:vector:rebuild')");
    }
}
