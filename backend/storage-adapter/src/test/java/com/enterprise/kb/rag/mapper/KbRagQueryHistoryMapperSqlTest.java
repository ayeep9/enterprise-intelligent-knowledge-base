package com.enterprise.kb.rag.mapper;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【P6-02/D1】查询历史 Mapper 的 SQL 与入参映射单元测试。
 *
 * <p>缺陷现场：{@code countHistory} 的 SQL 里残留了
 * {@code <if test="sessionId != null and sessionId != ''">AND session_id = #{sessionId}</if>}，
 * 而方法签名并没有 sessionId 参数。MyBatis 在解析动态 SQL 时会因为
 * {@code sessionId} 无法取值而抛 {@code BindingException}，
 * 表现是"历史列表有数据、但分页总数直接报错"，前端翻页必现。</p>
 *
 * <p>这类缺陷用纯单元测试最难覆盖（不启动 MyBatis 就不会解析脚本），
 * 因此这里改为**注解级契约测试**：直接读取 {@link Select} 里的 SQL 文本，
 * 断言"SQL 引用的参数"与"方法声明的参数"完全一致。
 * 一旦有人再往 SQL 里塞未声明的参数，测试立刻变红，比启动容器便宜得多。</p>
 *
 * @author 企业智能知识库项目组
 */
@Tag("unit")
@DisplayName("P6-02/D1 历史分页 Mapper SQL 契约")
class KbRagQueryHistoryMapperSqlTest {

    /** 形如 #{userId} 或 #{userId, jdbcType=BIGINT} 的占位符。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("#\\{\\s*([A-Za-z0-9_]+)");

    @Test
    @DisplayName("TC-D1-01 countHistory 不再引用未声明的 sessionId")
    void countHistoryHasNoSessionIdCondition() {
        String sql = sqlOf("countHistory");

        assertThat(sql)
                .as("countHistory 的方法签名没有 sessionId，SQL 里也不能出现")
                .doesNotContain("sessionId")
                .doesNotContain("session_id");
    }

    @Test
    @DisplayName("TC-D1-02 countHistory 的占位符与方法入参一一对应")
    void countHistoryPlaceholdersMatchParameters() {
        Method method = methodOf("countHistory");
        Set<String> declared = declaredParameters(method);
        Set<String> referenced = referencedParameters(sqlOf("countHistory"));

        assertThat(referenced)
                .as("SQL 引用的参数必须是方法声明的子集，否则 MyBatis 运行期抛 BindingException")
                .isSubsetOf(declared);
        assertThat(referenced)
                .as("四个过滤条件都应参与 SQL，不能因为删错行导致条件丢失")
                .containsExactlyInAnyOrder("userId", "kbIdJson", "startTime", "endTime");
    }

    @Test
    @DisplayName("TC-D1-03 分页总数与分页列表的过滤条件保持一致")
    void countAndPageShareSameFilters() {
        Set<String> countFilters = referencedParameters(sqlOf("countHistory"));
        Set<String> pageFilters = new LinkedHashSet<>(referencedParameters(sqlOf("pageHistory")));
        // 列表 SQL 额外引用分页参数，比较过滤条件时剔除（偏移量本身不是过滤条件）
        pageFilters.remove("offset");
        pageFilters.remove("limit");

        assertThat(countFilters)
                .as("总数 SQL 与列表 SQL 的过滤条件必须同源，否则页数与实际行数对不上")
                .isEqualTo(pageFilters);
    }

    @Test
    @DisplayName("TC-D1-04 按会话分页的 SQL 仍然保留 session_id 条件（回归保护）")
    void sessionQueriesKeepSessionCondition() {
        assertThat(sqlOf("countHistoryBySession")).contains("session_id = #{sessionId}");
        assertThat(sqlOf("pageHistoryBySession")).contains("session_id = #{sessionId}");
    }

    /**
     * 取方法上 {@link Select} 注解拼接后的 SQL 文本。
     *
     * @param methodName 方法名
     * @return SQL 文本（多段以空格连接）
     */
    private String sqlOf(String methodName) {
        Select select = methodOf(methodName).getAnnotation(Select.class);
        assertThat(select).as("%s 必须标注 @Select", methodName).isNotNull();
        return String.join(" ", Arrays.asList(select.value()));
    }

    /**
     * 按名称取接口方法。
     *
     * @param methodName 方法名
     * @return 方法反射对象
     */
    private Method methodOf(String methodName) {
        return Arrays.stream(KbRagQueryHistoryMapper.class.getDeclaredMethods())
                .filter(m -> m.getName().equals(methodName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未找到方法：" + methodName));
    }

    /**
     * 收集方法声明的参数名（{@code @Param} 优先，否则用编译期参数名）。
     *
     * @param method 方法
     * @return 参数名集合
     */
    private Set<String> declaredParameters(Method method) {
        Set<String> names = new LinkedHashSet<>();
        java.lang.reflect.Parameter[] parameters = method.getParameters();
        for (java.lang.reflect.Parameter parameter : parameters) {
            Param param = parameter.getAnnotation(Param.class);
            names.add(param == null ? parameter.getName() : param.value());
        }
        return names;
    }

    /**
     * 提取 SQL 中引用的占位符参数名。
     *
     * @param sql SQL 文本
     * @return 参数名集合
     */
    private Set<String> referencedParameters(String sql) {
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(sql);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }
}
