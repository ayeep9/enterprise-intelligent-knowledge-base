package com.enterprise.kb.common.log;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 【E-10】标记需要做日志脱敏的接口方法。
 *
 * <p><b>只影响日志</b>：切面在打印入参/返回值前复制并脱敏，<b>不修改原始对象</b>，
 * 因此不会影响业务返回体、也不会影响下游序列化。</p>
 *
 * <p>用法：</p>
 * <pre>{@code
 * @LogMask(fields = {"password", "mobile"})
 * @PostMapping("/login")
 * public Result<LoginVO> login(@RequestBody LoginDTO dto) { ... }
 * }</pre>
 *
 * @author 企业智能知识库项目组
 */
@Documented
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface LogMask {

    /** 额外需要脱敏的字段名（与配置规则取并集） */
    String[] fields() default {};

    /** 是否脱敏入参 */
    boolean args() default true;

    /** 是否脱敏返回值 */
    boolean result() default true;
}
