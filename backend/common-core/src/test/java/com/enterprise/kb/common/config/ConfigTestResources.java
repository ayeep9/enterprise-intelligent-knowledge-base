package com.enterprise.kb.common.config;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 【P6-01】common-core 是依赖链最底层，看不到上层模块的测试基座，
 * 因此在这里自带一份最小的资源目录解析：从当前模块目录往上找
 * {@code app-boot/src/main/resources}（配置随 app-boot 走）。
 *
 * @author 企业智能知识库项目组
 */
final class ConfigTestResources {

    private ConfigTestResources() {
    }

    static Path resourcesDir() {
        Path dir = Path.of("").toAbsolutePath();
        for (Path current = dir; current != null; current = current.getParent()) {
            Path candidate = current.resolve("app-boot").resolve("src").resolve("main").resolve("resources");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            candidate = current.resolve("src").resolve("main").resolve("resources");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return Path.of("src", "main", "resources");
    }
}
