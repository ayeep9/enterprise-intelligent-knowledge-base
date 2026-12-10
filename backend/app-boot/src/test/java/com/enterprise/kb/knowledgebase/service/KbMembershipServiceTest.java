package com.enterprise.kb.knowledgebase.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 知识库成员权限服务测试 —— 验证 RBAC 与知识库的桥接是否按预期工作。
 *
 * <p>初始化数据：</p>
 * <ul>
 *     <li>知识库 1「企业制度知识库」：私有，owner = admin</li>
 *     <li>知识库 2「公共技术文档库」：公开，owner = admin</li>
 *     <li>admin 通过 kb_member 直接持有知识库 1 的 ADMIN 权限</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
@SpringBootTest
@org.junit.jupiter.api.Tag("integration")
class KbMembershipServiceTest {

    private static final long ADMIN_USER_ID = 1L;
    private static final long VIEWER_USER_ID = 2L;
    private static final long PRIVATE_KB_ID = 1L;
    private static final long PUBLIC_KB_ID = 2L;

    @Autowired
    private KbMembershipService kbMembershipService;

    @Test
    @DisplayName("管理员可读私有库与公开库")
    void adminCanReadBothKnowledgeBases() {
        // 断言"包含"而不是"恰好等于"：本用例关心的是这两个内置知识库的可见性，
        // 而不是"全系统只有这两个知识库"。用恰好等于会把其他测试类创建的
        // 测试知识库也算进来，一旦有测试被中断未清理就会误报失败。
        assertThat(kbMembershipService.listAccessibleKbIds(ADMIN_USER_ID))
                .contains(PRIVATE_KB_ID, PUBLIC_KB_ID);
    }

    @Test
    @DisplayName("只读用户只能读到公开库，读不到别人的私有库")
    void viewerCanOnlyReadPublicKnowledgeBase() {
        assertThat(kbMembershipService.listAccessibleKbIds(VIEWER_USER_ID))
                .contains(PUBLIC_KB_ID)
                .doesNotContain(PRIVATE_KB_ID);
    }

    @Test
    @DisplayName("管理员可写自己拥有的知识库")
    void adminCanWriteOwnKnowledgeBases() {
        assertThat(kbMembershipService.listWritableKbIds(ADMIN_USER_ID))
                .contains(PRIVATE_KB_ID, PUBLIC_KB_ID);
    }

    @Test
    @DisplayName("只读用户对任何知识库都没有写权限")
    void viewerCannotWriteAnyKnowledgeBase() {
        assertThat(kbMembershipService.listWritableKbIds(VIEWER_USER_ID)).isEmpty();
    }

    @Test
    @DisplayName("canRead / canWrite 判定应与列表查询一致")
    void canReadAndCanWriteShouldMatchLists() {
        assertThat(kbMembershipService.canRead(VIEWER_USER_ID, PUBLIC_KB_ID)).isTrue();
        assertThat(kbMembershipService.canRead(VIEWER_USER_ID, PRIVATE_KB_ID)).isFalse();
        assertThat(kbMembershipService.canWrite(ADMIN_USER_ID, PRIVATE_KB_ID)).isTrue();
        assertThat(kbMembershipService.canWrite(VIEWER_USER_ID, PUBLIC_KB_ID)).isFalse();
    }

    @Test
    @DisplayName("用户ID为空或知识库ID为空时应安全返回，不抛异常")
    void nullArgumentsShouldBeSafe() {
        assertThat(kbMembershipService.listAccessibleKbIds(null)).isEmpty();
        assertThat(kbMembershipService.listWritableKbIds(null)).isEmpty();
        assertThat(kbMembershipService.canRead(ADMIN_USER_ID, null)).isFalse();
        assertThat(kbMembershipService.canWrite(ADMIN_USER_ID, null)).isFalse();
    }
}
