package com.enterprise.kb.infrastructure.mybatis;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.BlockAttackInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis-Plus 配置。
 *
 * <p>集中扫描 Mapper：所有领域包下的 {@code *.mapper} 包都自动注册，
 * 无需在每个 Mapper 上加 {@code @Mapper}。</p>
 *
 * @author 企业智能知识库项目组
 */
@Configuration
@MapperScan("com.enterprise.kb.**.mapper")
public class MybatisPlusConfig {

    /**
     * 插件链。
     *
     * <ul>
     *     <li>{@link PaginationInnerInterceptor}：分页查询，自动改写 count 语句</li>
     *     <li>{@link BlockAttackInnerInterceptor}：拦截「没有 where 条件的 update/delete」，
     *         防止误操作清库，属于低成本高收益的安全网</li>
     * </ul>
     *
     * @return MyBatis-Plus 拦截器
     */
    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.MYSQL));
        interceptor.addInnerInterceptor(new BlockAttackInnerInterceptor());
        return interceptor;
    }
}
