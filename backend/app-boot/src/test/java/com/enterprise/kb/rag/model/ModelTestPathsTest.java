package com.enterprise.kb.rag.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.opentest4j.TestAbortedException;

/**
 * 【P6-02 D6】模型门禁路径解析与"跳过 / 失败"口径。
 *
 * <p>覆盖 T-001 台账 D6 的两条复现：</p>
 * <ol>
 *     <li>仓库根执行时 {@code ${maven.multiModuleProjectDirectory} 指到仓库根，
 *         {@code data/models} 不存在 → 用例静默跳过（假绿）；</li>
 *     <li>{@code -Pmodel-test} 门禁应当"模型缺失即失败"，而不是继续跳过。</li>
 * </ol>
 *
 * <p>本用例不依赖真实模型二进制，因此在 {@code -Pfast-test} 下也会执行。</p>
 *
 * @author 企业智能知识库项目组
 */
@DisplayName("P6-02 D6 模型门禁路径解析")
class ModelTestPathsTest {

    private static final String PROP_DIR = "rag.model.dir";
    private static final String PROP_STRICT = "rag.model.strict";

    /** 保存用例执行前的系统属性，避免污染同 JVM 的其它用例。 */
    private String previousDir;
    private String previousStrict;

    @AfterEach
    void restoreProperties() {
        restore(PROP_DIR, previousDir);
        restore(PROP_STRICT, previousStrict);
    }

    @Test
    @DisplayName("TC-MTP01 strict 默认关闭：fast-test 仍按存量口径跳过")
    void strictDefaultsToFalse() {
        previousDir = System.getProperty(PROP_DIR);
        previousStrict = System.getProperty(PROP_STRICT);
        System.clearProperty(PROP_STRICT);

        assertThat(ModelTestPaths.strict()).isFalse();
    }

    @Test
    @DisplayName("TC-MTP02 strict 由 -Drag.model.strict=true 打开")
    void strictReadsSystemProperty() {
        previousStrict = System.getProperty(PROP_STRICT);
        System.setProperty(PROP_STRICT, "true");

        assertThat(ModelTestPaths.strict()).isTrue();
    }

    @Test
    @DisplayName("TC-MTP03 -Drag.model.dir 优先于默认路径，并转成绝对路径")
    void explicitDirWins(@TempDir Path tempDir) {
        previousDir = System.getProperty(PROP_DIR);
        System.setProperty(PROP_DIR, tempDir.toString());

        assertThat(ModelTestPaths.dir()).isEqualTo(tempDir.toAbsolutePath().normalize());
    }

    @Test
    @DisplayName("TC-MTP04 未传 -Drag.model.dir 时落在仓库内固定路径，而不是仓库根/data/models")
    void defaultDirIsRepoRelative(@TempDir Path tempDir) {
        previousDir = System.getProperty(PROP_DIR);
        System.clearProperty(PROP_DIR);

        Path dir = ModelTestPaths.dir().toAbsolutePath().normalize();
        String normalized = dir.toString().replace('\\', '/');
        assertThat(normalized)
                .as("默认目录应命中 backend/data/models 或 docker/isolated/models，实际=%s", normalized)
                .satisfiesAnyOf(
                        path -> assertThat(path).endsWith("backend/data/models"),
                        path -> assertThat(path).endsWith("docker/isolated/models"));
    }

    @Test
    @DisplayName("TC-MTP05 非 strict 下缺失文件走 skip（保持 fast-test 基线）")
    void missingFileSkipsWhenNotStrict(@TempDir Path tempDir) {
        previousStrict = System.getProperty(PROP_STRICT);
        System.setProperty(PROP_STRICT, "false");

        assertThatThrownBy(() -> ModelTestPaths.require("模型缺失", tempDir.resolve("absent.onnx")))
                .isInstanceOf(TestAbortedException.class);
    }

    @Test
    @DisplayName("TC-MTP06 strict 下缺失文件直接失败（门禁不再静默跳过）")
    void missingFileFailsWhenStrict(@TempDir Path tempDir) {
        previousStrict = System.getProperty(PROP_STRICT);
        System.setProperty(PROP_STRICT, "true");

        assertThatThrownBy(() -> ModelTestPaths.require("模型缺失", tempDir.resolve("absent.onnx")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("absent.onnx");
    }

    @Test
    @DisplayName("TC-MTP07 strict 下文件存在时正常放行")
    void existingFilePasses(@TempDir Path tempDir) {
        previousStrict = System.getProperty(PROP_STRICT);
        System.setProperty(PROP_STRICT, "true");
        Path model = tempDir.resolve("present.onnx");
        assertThatCode(() -> java.nio.file.Files.writeString(model, "stub")).doesNotThrowAnyException();

        assertThatCode(() -> ModelTestPaths.require("模型缺失", model)).doesNotThrowAnyException();
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
