package com.enterprise.kb.testkit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 【P6-01】多模块化之后的路径解析。
 *
 * <p>配置、迁移脚本、看板 JSON 都随 {@code app-boot} 模块走，而 Surefire 的
 * {@code user.dir} 是各模块目录（{@code backend/base-observability} 等）。
 * 测试不要再写死 {@code src/main/resources}，统一从这里取仓库根或资源目录，
 * 从模块目录往上逐级探测，IDE 单跑和聚合根跑 {@code mvn -o verify} 都能命中。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RepoPaths {

    private RepoPaths() {
    }

    /** 仓库根目录（同时含 {@code backend} 与 {@code deploy} 的那一层）。 */
    public static Path repoRoot() {
        Path dir = Paths.get("").toAbsolutePath();
        for (Path current = dir; current != null; current = current.getParent()) {
            if (Files.isDirectory(current.resolve("backend")) && Files.isDirectory(current.resolve("deploy"))) {
                return current;
            }
        }
        return dir;
    }

    /** 配置与迁移脚本所在目录：{@code backend/app-boot/src/main/resources}。 */
    public static Path resourcesDir() {
        return repoRoot().resolve("backend/app-boot/src/main/resources");
    }

    /** 迁移脚本目录：{@code backend/app-boot/src/main/resources/db}。 */
    public static Path dbDir() {
        return resourcesDir().resolve("db");
    }

    /**
     * 【P6-02 D6】离线模型 bundle 目录：{@code backend/data/models}。
     *
     * <p>为什么不再用 {@code ${maven.multiModuleProjectDirectory}}：该属性随"从哪个目录执行
     * {@code mvn}"而变。仓库里没有 {@code .mvn} 锚点时，从仓库根执行会把它解析成仓库根，
     * 于是 {@code <repo>/data/models} 不存在——模型用例走 {@code assumeTrue} 静默跳过，
     * 看起来"绿了"其实一条断言都没跑。这里统一按"仓库根 + 固定相对路径"定位，
     * 从仓库根、{@code backend}、任一子模块目录执行结果都一致。</p>
     *
     * @return 模型目录（可能不存在，由用例按 profile 决定跳过还是失败）
     */
    public static Path modelsDir() {
        return repoRoot().resolve("backend/data/models");
    }
}
