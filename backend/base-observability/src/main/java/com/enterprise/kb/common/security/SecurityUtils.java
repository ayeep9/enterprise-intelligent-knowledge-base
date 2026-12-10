package com.enterprise.kb.common.security;

import com.enterprise.kb.common.api.ResultCode;
import com.enterprise.kb.common.exception.BusinessException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * 当前登录用户工具类。
 *
 * <p>提供「可能为 null」与「必须存在」两套 API：审计字段填充等场景允许无登录用户，
 * 业务接口则应使用 {@link #getCurrentUserId()}，未登录直接抛 20001。</p>
 *
 * @author 企业智能知识库项目组
 */
public final class SecurityUtils {

    private SecurityUtils() {
        // 工具类禁止实例化
    }

    /**
     * 获取当前登录用户，未登录返回 null。
     *
     * @return 登录用户或 null
     */
    public static LoginUser getLoginUserOrNull() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof LoginUser loginUser) {
            return loginUser;
        }
        return null;
    }

    /**
     * 获取当前登录用户ID，未登录返回 null。
     *
     * @return 用户ID或 null
     */
    public static Long getCurrentUserIdOrNull() {
        LoginUser loginUser = getLoginUserOrNull();
        return loginUser == null ? null : loginUser.getUserId();
    }

    /**
     * 获取当前登录用户，未登录抛业务异常。
     *
     * @return 登录用户
     * @throws BusinessException 未登录时抛出 20001
     */
    public static LoginUser getLoginUser() {
        LoginUser loginUser = getLoginUserOrNull();
        if (loginUser == null) {
            throw new BusinessException(ResultCode.UNAUTHORIZED);
        }
        return loginUser;
    }

    /**
     * 获取当前登录用户ID，未登录抛业务异常。
     *
     * @return 用户ID
     * @throws BusinessException 未登录时抛出 20001
     */
    public static Long getCurrentUserId() {
        return getLoginUser().getUserId();
    }
}
