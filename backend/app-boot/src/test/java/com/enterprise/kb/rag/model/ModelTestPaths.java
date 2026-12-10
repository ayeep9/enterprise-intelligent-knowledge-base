package com.enterprise.kb.rag.model;

import com.enterprise.kb.testkit.RepoPaths;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;

/**
 * 【P6-02 D6】模型门禁用例的统一路径与"跳过 / 失败"口径。
 *
 * <p><b>为什么单独抽出来</b>：{@code ModelBundleCheckTest} 与 {@code OnnxRealModelTest}
 * 各自维护了一份目录解析逻辑，且都靠 {@code Assumptions.assumeTrue} 在模型缺失时静默跳过。
 * 门禁在仓库根执行时 {@code maven.multiModuleProjectDirectory} 指向仓库根，
 * {@code data/models} 不存在，于是"模型测试通过"实际是"一条断言都没跑"（T-001 台账 D6）。</p>
 *
 * <p>本类把两件事收敛到一处：</p>
 * <ol>
 *     <li>目录解析：{@code -Drag.model.dir} → {@code RAG_MODEL_DIR} →
 *         仓库内 {@code backend/data/models} → {@code docker/isolated/models}。
 *         相对路径先按当前工作目录解析，再按仓库根解析，所以从仓库根 / {@code backend} /
 *         任一子模块目录执行都能命中；</li>
 *     <li>缺失口径：{@code -Pmodel-test} 打开 {@code rag.model.strict=true} 时，
 *         模型缺失直接失败（门禁红线）；未打开时保持存量行为（{@code assumeTrue} 跳过），
 *         以免改动 {@code -Pfast-test} 的 skipped 基线。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
public final class ModelTestPaths {

    /** 镜像内挂载的 bundle 目录（仓库相对路径）。 */
    private static final String DOCKER_MODEL_DIR = "docker/isolated/models";

    private ModelTestPaths() {
    }

    /**
     * 是否为 strict 门禁模式。
     *
     * @return {@code -Drag.model.strict=true} 时返回 true（{@code -Pmodel-test} 默认打开）
     */
    public static boolean strict() {
        return Boolean.parseBoolean(System.getProperty("rag.model.strict", "false"));
    }

    /**
     * 解析模型 bundle 目录。
     *
     * @return 目录（可能不存在，存在性由 {@link #require(String, Path...)} 判定）
     */
    public static Path dir() {
        String raw = firstNonBlank(System.getProperty("rag.model.dir"),
                System.getenv("RAG_MODEL_DIR"));
        if (raw != null) {
            Path direct = Paths.get(raw);
            if (Files.isDirectory(direct)) {
                return direct.toAbsolutePath().normalize();
            }
            if (!direct.isAbsolute()) {
                // surefire 的工作目录是模块目录，README 里的路径是仓库相对的：两种都试
                Path fromRoot = RepoPaths.repoRoot().resolve(raw).normalize();
                if (Files.isDirectory(fromRoot)) {
                    return fromRoot;
                }
            }
            return direct.toAbsolutePath().normalize();
        }
        Path backendModels = RepoPaths.modelsDir();
        if (Files.isDirectory(backendModels)) {
            return backendModels;
        }
        Path dockerModels = RepoPaths.repoRoot().resolve(DOCKER_MODEL_DIR);
        if (Files.isDirectory(dockerModels)) {
            return dockerModels;
        }
        // 两条默认路径都不存在：返回 backend/data/models，让调用方的报错信息指向"应该放哪"
        return backendModels;
    }

    /**
     * 是否显式指定了模型目录（{@code -Drag.model.dir} 或 {@code RAG_MODEL_DIR}）。
     *
     * @return 显式指定时 true
     */
    public static boolean explicitlyConfigured() {
        return firstNonBlank(System.getProperty("rag.model.dir"),
                System.getenv("RAG_MODEL_DIR")) != null;
    }

    /**
     * 是否允许执行真实 ONNX 冒烟用例。
     *
     * <p>真实模型二进制是 {@code .gitignore} 的本地资产（{@code data/}），开发机有没有
     * 全看是否下载过。若直接按"文件存在与否"决定跑不跑，{@code -Pfast-test} 的
     * {@code Skipped} 数就会随机器漂移（T-001 台账 D6 的观察之一）。因此改为
     * <b>只有门禁显式要求时</b>才加载真实模型：{@code -Pmodel-test}（{@code rag.model.strict=true}）
     * 或脚本显式传入 {@code -Drag.model.dir}。</p>
     *
     * @return 允许执行时 true
     */
    public static boolean realModelEnabled() {
        return strict() || explicitlyConfigured();
    }

    /**
     * 断言前端文件/目录存在：strict 模式失败，非 strict 模式跳过。
     *
     * <p>为什么不是"永远失败"：{@code -Pfast-test} 的基线是
     * {@code 1571 用例 / Skipped=1}（那 1 条就是本模型冒烟用例）。若在 fast-test 里也改成失败，
     * 没有模型二进制的开发机将无法通过日常门禁；因此只在 model-test 门禁下收紧。</p>
     *
     * @param message 缺失说明（会带上解析到的绝对路径）
     * @param paths   需要存在的文件/目录
     */
    public static void require(String message, Path... paths) {
        for (Path path : paths) {
            if (Files.exists(path)) {
                continue;
            }
            String detail = message + "：不存在 " + path.toAbsolutePath()
                    + "（提示：把 bundle 放到 backend/data/models，或用 -Drag.model.dir 指定）";
            if (strict()) {
                Assertions.fail(detail);
            }
            Assumptions.assumeTrue(false, "跳过：" + detail);
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return null;
    }
}
