package com.enterprise.kb.rbac.support;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import org.springframework.dao.DuplicateKeyException;

/**
 * 【P2-05】RBAC 唯一索引冲突识别（角色编码 / 权限编码）。
 *
 * <p><b>为什么需要它</b>：P1 阶段把 {@code sys_role.role_code}、{@code sys_permission.perm_code}
 * 改成"存活行唯一"（生成列 + 唯一索引）后，预留了 20011 / 20012 两个业务错误码。
 * 但在那之前，新增/修改角色与权限撞唯一键时只会冒泡成通用数据库异常，
 * 前端无法区分"编码被占用（换个编码即可）"和"数据库真的出问题了"。</p>
 *
 * <p><b>判定原则（硬约束）</b>：<b>只匹配冲突索引名，绝不匹配字段值</b>。
 * 异常信息形如 {@code Duplicate entry 'ROLE_ADMIN' for key 'sys_role.uk_sys_role_alive_code'}，
 * 其中字段值会随数据变化、且可能恰好出现在其它索引的冲突信息里；
 * 只有索引名是稳定的结构性标识，按它判定才不会误判。</p>
 *
 * <p><b>边界</b>：不属于角色/权限两个编码唯一索引的冲突一律返回 {@code null}，
 * 由调用方原样抛出，交给项目现有全局异常处理器（{@code @ExceptionHandler(DataAccessException.class)}）处理——
 * 本类不注册任何全局异常组件，也不改变其它异常的处理路径。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class RbacUniqueConflictSupport {

    /** 角色编码存活行唯一索引（P1-05 改造后） */
    private static final String UK_ROLE_ALIVE_CODE = "uk_sys_role_alive_code";

    /** 角色编码唯一索引（P1-05 改造前；兼容尚未执行迁移的环境） */
    private static final String UK_ROLE_CODE = "uk_sys_role_code";

    /** 权限编码存活行唯一索引（P1-05 改造后） */
    private static final String UK_PERM_ALIVE_CODE = "uk_sys_permission_alive_code";

    /** 权限编码唯一索引（P1-05 改造前；兼容尚未执行迁移的环境） */
    private static final String UK_PERM_CODE = "uk_sys_permission_code";

    private RbacUniqueConflictSupport() {
    }

    /**
     * 把唯一键冲突翻译为业务异常。
     *
     * @param ex     唯一键冲突异常
     * @param action 操作描述（用于日志与提示，如"新增角色"）
     * @return 命中角色/权限编码唯一索引时返回对应业务异常；否则返回 {@code null}
     */
    public static BusinessException translate(DuplicateKeyException ex, String action) {
        String message = rootMessage(ex);
        if (message == null) {
            return null;
        }
        if (message.contains(UK_ROLE_ALIVE_CODE) || message.contains(UK_ROLE_CODE)) {
            return new BusinessException(ResultCode.ROLE_CODE_EXISTS,
                    "角色编码已存在（同一时刻只允许一个启用中的角色使用该编码），操作：" + action);
        }
        if (message.contains(UK_PERM_ALIVE_CODE) || message.contains(UK_PERM_CODE)) {
            return new BusinessException(ResultCode.PERM_CODE_EXISTS,
                    "权限编码已存在（同一时刻只允许一个启用中的权限使用该编码），操作：" + action);
        }
        // 其它索引冲突（或信息不可解析）：不翻译，交由调用方原样抛出
        return null;
    }

    /**
     * 取最底层异常信息（MySQL 的 "Duplicate entry ... for key ..." 在 cause 上）。
     *
     * @param ex 异常
     * @return 异常信息；不可用时返回 {@code null}
     */
    private static String rootMessage(DuplicateKeyException ex) {
        Throwable cause = ex.getMostSpecificCause();
        String message = cause == null ? ex.getMessage() : cause.getMessage();
        return message == null || message.isBlank() ? null : message;
    }
}
