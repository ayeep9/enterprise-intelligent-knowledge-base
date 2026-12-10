package com.enterprise.kb.common.api;

import com.baomidou.mybatisplus.core.metadata.IPage;
import lombok.AllArgsConstructor;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.io.Serializable;
import java.util.List;
import java.util.function.Function;

/**
 * 分页结果包装。
 *
 * <p>不直接把 MyBatis-Plus 的 {@code IPage} 返回给前端：对外只暴露
 * {@code records / total / current / size} 四个稳定字段，
 * 避免持久层实现细节泄漏到接口契约中。</p>
 *
 * @param <T> 记录类型
 * @author 企业智能知识库项目组
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Schema(name = "PageResult", description = "分页结果：records + total/current/size")
public class PageResult<T> implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 当前页数据 */
    @Schema(description = "当前页数据")
    private List<T> records;

    /** 总记录数 */
    @Schema(description = "总记录数", example = "128")
    private long total;

    /** 当前页码，从 1 开始 */
    @Schema(description = "当前页码（从 1 开始）", example = "1")
    private long current;

    /** 每页条数 */
    @Schema(description = "每页条数", example = "10")
    private long size;

    /**
     * 由 MyBatis-Plus 分页对象构建。
     *
     * @param page 分页对象
     * @param <T>  记录类型
     * @return 分页结果
     */
    public static <T> PageResult<T> of(IPage<T> page) {
        return new PageResult<>(page.getRecords(), page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 由 MyBatis-Plus 分页对象构建，并把实体转换成响应对象。
     *
     * @param page   分页对象
     * @param mapper 实体到响应对象的转换函数
     * @param <E>    实体类型
     * @param <R>    响应类型
     * @return 分页结果
     */
    public static <E, R> PageResult<R> of(IPage<E> page, Function<E, R> mapper) {
        List<R> records = page.getRecords().stream().map(mapper).toList();
        return new PageResult<>(records, page.getTotal(), page.getCurrent(), page.getSize());
    }

    /**
     * 构建空分页结果。
     *
     * @param current 当前页码
     * @param size    每页条数
     * @param <T>     记录类型
     * @return 空分页结果
     */
    public static <T> PageResult<T> empty(long current, long size) {
        return new PageResult<>(List.of(), 0L, current, size);
    }
}
