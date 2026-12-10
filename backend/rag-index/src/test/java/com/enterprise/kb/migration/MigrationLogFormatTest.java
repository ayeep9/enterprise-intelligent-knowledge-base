package com.enterprise.kb.migration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 【P4-05】迁移日志的版本标识只能出现一次。
 *
 * <p>P4-04 实测打出 `VV0036`：{@code versionTag} 自带 `V` 前缀，日志模板又拼了一个 `V`。
 * 这类问题不影响功能、但会污染日志检索（按 `V0036` grep 不到成功行），
 * 所以把日志正文抽成纯函数并用单测钉住，而不是靠人眼复查日志。</p>
 */
@Tag("unit")
class MigrationLogFormatTest {

    @Test
    @DisplayName("TC-ML01 成功日志正文形如 `V0036 执行成功 | 耗时=53ms`")
    void successMessageHasSingleVersionTag() {
        String message = SchemaMigrationRunner.successMessage(36, 53L);

        assertThat(message).isEqualTo("V0036 执行成功 | 耗时=53ms");
        assertThat(message).doesNotContain("VV");
    }

    @Test
    @DisplayName("TC-ML02 版本号补零到四位，且与 versionTag 同源")
    void versionTagIsFourDigits() {
        assertThat(SchemaMigrationRunner.versionTag(1)).isEqualTo("V0001");
        assertThat(SchemaMigrationRunner.versionTag(123)).isEqualTo("V0123");
        assertThat(SchemaMigrationRunner.successMessage(123, 7L)).startsWith("V0123 ");
    }
}
