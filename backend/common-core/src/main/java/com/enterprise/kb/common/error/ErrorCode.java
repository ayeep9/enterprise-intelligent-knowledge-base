package com.enterprise.kb.common.error;

import com.enterprise.kb.common.api.ResultCode;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一错误码
 *
 * <p><b>为什么不是"再建一套码"</b>：项目已有 {@link ResultCode}（0 / 1xxxx / 2xxxx / 3xxxx /
 * 4xxxx / 5xxxx 六段共 45+ 个码），全项目 300+ 处 {@code Result.fail(...)} 与
 * {@code BusinessException} 都在用它。E-01 的目标是"补错语义（HTTP 状态、可重试性）"，
 * 而不是"换一套编号"——重新编号会让存量 896 个用例和前端脚本全部失效。</p>
 *
 * <p>因此本枚举对<b>已有码</b>采用 {@link ResultCode} 委托：code 与 message 直接取自
 * {@link ResultCode}（单一文案来源，不会漂移），只额外补充 {@link HttpStatus} 与
 * {@code retryable} 两个新维度；只有确实缺失的码（如依赖超时）才在本枚举内部新增。</p>
 *
 * <p><b>分段约定</b>（与 {@link ResultCode} 一致，禁止跨段随意取值）：</p>
 * <ul>
 *     <li>0：成功</li>
 *     <li>1xxxx：通用 / 客户端输入问题（10001 参数、10002 系统内部、10003 资源不存在、10004 方法不支持、10005 存储、10006 限流、10007 缓存不可用）</li>
 *     <li>2xxxx：认证与授权（20001 未登录、20002 无权限）</li>
 *     <li>3xxxx / 4xxxx：知识库文档 / 向量检索</li>
 *     <li>5xxxx：服务端与依赖（50001 依赖超时，E-01 新增）</li>
 * </ul>
 *
 * <p><b>关于 HTTP 状态</b>：项目既有约定是"HTTP 一律 200，业务结果看 code"，
 * 存量 896 个用例与前端均按此断言，E-01 不改变这一点。{@link #httpStatus()} 作为
 * <b>语义元数据</b>保留（供 E-02 OpenAPI 文档、网关/SDK 与监控使用），
 * 由 {@link #error(ErrorCode)} 生成的错误视图携带；MVC 响应仍返回 200。</p>
 *
 * @author 企业智能知识库项目组
 */
@Schema(description = "统一错误码（0/1xxxx/2xxxx/3xxxx/4xxxx/5xxxx 六段）",
        allowableValues = {"0", "10001", "10002", "10003", "10004", "10005", "10006", "10007", "10008", "10009", "20001", "20002", "50001", "50002"})
public enum ErrorCode {

    /** 成功（非错误，仅用于统一视图构造） */
    @Schema(description = "成功（仅用于统一视图构造，不参与业务失败）")
    SUCCESS(ResultCode.SUCCESS, HttpStatus.OK, false),

    /** 参数校验失败（10001） */
    @Schema(description = "参数校验失败：请求体/查询参数不合法")
    PARAM_ERROR(ResultCode.PARAM_ERROR, HttpStatus.BAD_REQUEST, false),

    /**
     * 系统内部错误（10002）。
     *
     * <p>注意：本项目历史上把"媒体类型不支持"也归入 10002（未单独建码，见 E-01 盘点表），
     * 为保持前端与存量用例零感知，E-01 沿用该码与文案，只补日志与语义。
     */
    @Schema(description = "系统内部错误（不可预期异常兜底）")
    SYSTEM_ERROR(ResultCode.SYSTEM_ERROR, HttpStatus.INTERNAL_SERVER_ERROR, true),

    /** 资源不存在（10003） */
    @Schema(description = "资源不存在（文档关闭时也复用该码）")
    RESOURCE_NOT_FOUND(ResultCode.RESOURCE_NOT_FOUND, HttpStatus.NOT_FOUND, false),

    /** 请求方法不支持（10004） */
    @Schema(description = "请求方法不支持")
    METHOD_NOT_ALLOWED(ResultCode.METHOD_NOT_ALLOWED, HttpStatus.METHOD_NOT_ALLOWED, false),

    /** 对象存储异常（10005，可重试） */
    @Schema(description = "对象存储（MinIO）不可用")
    STORAGE_ERROR(ResultCode.STORAGE_ERROR, HttpStatus.SERVICE_UNAVAILABLE, true),

    /** 接口限流（10006，可重试，实际响应带 Retry-After 且 HTTP 429） */
    @Schema(description = "请求过于频繁（限流）")
    RATE_LIMIT_EXCEEDED(ResultCode.RATE_LIMIT_EXCEEDED, HttpStatus.TOO_MANY_REQUESTS, true),

    /** 缓存 / 会话存储不可用（10007，可重试） */
    @Schema(description = "缓存依赖不可用")
    CACHE_UNAVAILABLE(ResultCode.CACHE_UNAVAILABLE, HttpStatus.SERVICE_UNAVAILABLE, true),

    /** 未登录或登录态过期（20001） */
    @Schema(description = "未登录或 token 过期")
    UNAUTHORIZED(ResultCode.UNAUTHORIZED, HttpStatus.UNAUTHORIZED, false),

    /** 已登录但无权限（20002） */
    @Schema(description = "无访问权限")
    FORBIDDEN(ResultCode.FORBIDDEN, HttpStatus.FORBIDDEN, false),

    /**
     * 依赖服务响应超时（50001，E-01 新增）。
     *
     * <p>首次出现的实际场景是 P3-23 的 {@code RagRedisTimeoutException}：它此前落到兜底分支
     * 返回 10002，语义上被误报成"我们坏了"，客户端也无从判断是否可以重试。
     * 单独建码后：可重试、HTTP 语义 504、日志 WARN（超时是"慢"不是"崩"）。</p>
     */
    @Schema(description = "依赖服务响应超时（Redis 等，可重试）")
    DEPENDENCY_TIMEOUT(50001, "依赖服务响应超时，请稍后重试", HttpStatus.GATEWAY_TIMEOUT, true),

    /**
     * 依赖不可用（50002，E-06 新增；P6-03 统一文案）。
     *
     * <p>两个使用场景共用同一码：</p>
     * <ul>
     *     <li><b>启动期</b>：强依赖（配置中心 / 数据库）探测失败时，进程没有继续启动的意义，
     *     由 {@code ApplicationStartupHealthPreChecker} 抛出自定义消息（含组件名与原因）；</li>
     *     <li><b>运行期</b>：Milvus 冷却/销毁时检索与向量删除快速失败，返回码即 50002，
     *     让前端/网关按"可重试的依赖故障"统一处置。</li>
     * </ul>
     *
     * <p><b>为什么文案改成中性句</b>：原文案"必需依赖不可用，服务启动已中止"只对启动期成立，
     * 运行期返回它会让调用方误以为进程已死（T-001 实测时运维第一反应就是"服务挂了？"）。
     * 统一成"依赖服务不可用，请稍后重试"后，具体是哪个组件、什么原因，由日志/告警/
     * 返回体的 detail 字段给出，码本身只表达"依赖故障、可重试"。</p>
     *
     * <p>与 50001 的区别：50001 是"慢"（可重试、服务仍在），50002 是"不可达/不可用"（需要人介入）。</p>
     */
    @Schema(description = "依赖服务不可用（启动期预检失败或运行期依赖不可达，可重试）")
    DEPENDENCY_UNAVAILABLE(50002, "依赖服务不可用，请稍后重试", HttpStatus.SERVICE_UNAVAILABLE, true),

    /**
     * 【E-08】Actuator 按需探测被限流（复用 10006 号段，文案针对运维场景）。
     *
     * <p>不新开码段的原因：客户端/网关的处置方式与业务限流完全相同（退避重试），
     * 多一个码只会让"该怎么处理"的分支变多。文案单独区分是为了让运维一眼知道
     * "不是业务接口被限流，是我连续点了探测"。</p>
     */
    @Schema(description = "运维按需探测触发过于频繁（429，可重试）")
    RATE_LIMIT_PROBE(10006, "运维探测触发过于频繁，请稍后重试（单机限流）", HttpStatus.TOO_MANY_REQUESTS, true),

    /**
     * 【E-09】底座分级限流拒绝（10008）。
     *
     * <p><b>为什么不复用 10006</b>：10006 的语义是"运维按需探测打太快"，处置动作是"少点几次"；
     * 底座限流是入口级拒绝，处置动作是"退避 / 扩容 / 调阈值"。两者混用会让前端与监控
     * 无法区分"排障脚本太猛"和"业务流量被打满"。</p>
     *
     * <p><b>为什么不是任务书写 10007</b>：10007 已被
     * {@code ResultCode.CACHE_UNAVAILABLE}（"会话服务暂不可用"）占用，
     * 重号会让 {@link #fromCode(int)} 的线性匹配产生歧义（先命中缓存不可用），故顺延到 10008。</p>
     */
    @Schema(description = "请求超过底座限流阈值（429，可重试）")
    BASE_RATE_LIMIT(10008, "请求超过底座限流阈值，请稍后重试", HttpStatus.TOO_MANY_REQUESTS, true),

    /**
     * 【P4-01】请求的检索源不可用（10009）。
     *
     * <p>只在<b>显式指定</b>了不可用的检索策略时抛出：例如请求 {@code retrievalStrategy=BM25_ONLY}
     * 但关键词检索被配置关闭。默认为 {@code AUTO} 时不会走到这里——那种情况按配置自动选择可用链路，
     * 属于正常工作流，不该报错。</p>
     *
     * <p>为什么不用 50001/50002：那两个是"依赖不可用导致启动/调用失败"的底座语义，
     * 这里是"请求与当前能力不匹配"，属于业务侧可纠正的参数问题（500xxx 会被前端当成系统故障告警）。</p>
     */
    @Schema(description = "请求的检索源不可用（503，可重试）")
    RETRIEVAL_SOURCE_UNAVAILABLE(10009, "请求的检索策略当前不可用，请改用自动策略",
            HttpStatus.SERVICE_UNAVAILABLE, true);

    private final int code;
    private final String message;
    private final HttpStatus httpStatus;
    private final boolean retryable;

    ErrorCode(ResultCode delegate, HttpStatus httpStatus, boolean retryable) {
        this.code = delegate.getCode();
        this.message = delegate.getMessage();
        this.httpStatus = httpStatus;
        this.retryable = retryable;
    }

    ErrorCode(int code, String message, HttpStatus httpStatus, boolean retryable) {
        this.code = code;
        this.message = message;
        this.httpStatus = httpStatus;
        this.retryable = retryable;
    }

    /**
     * 业务状态码。
     *
     * @return 数值码
     */
    public int code() {
        return code;
    }

    /**
     * 面向用户的中文短文案（不泄漏内部实现）。
     *
     * @return 提示信息
     */
    public String message() {
        return message;
    }

    /**
     * 该错误语义上应的 HTTP 状态（MVC 响应仍统一 200，见类注释）。
     *
     * @return HTTP 状态
     */
    public HttpStatus httpStatus() {
        return httpStatus;
    }

    /**
     * 是否属于"可重试"错误（供客户端退避重试与监控分级使用）。
     *
     * @return true 表示可重试
     */
    public boolean retryable() {
        return retryable;
    }

    /**
     * 由已有 {@link ResultCode} 反查错误码（未知码兜底 {@link #SYSTEM_ERROR}）。
     *
     * @param resultCode 历史错误码
     * @return 对应错误码
     */
    public static ErrorCode fromResultCode(ResultCode resultCode) {
        if (resultCode == null) {
            return SYSTEM_ERROR;
        }
        return fromCode(resultCode.getCode());
    }

    /**
     * 按数值码反查；未知码兜底为 {@link #SYSTEM_ERROR}（绝不抛异常）。
     *
     * @param code 数值码
     * @return 对应错误码
     */
    public static ErrorCode fromCode(int code) {
        for (ErrorCode value : values()) {
            if (value.code == code) {
                return value;
            }
        }
        return SYSTEM_ERROR;
    }

    /**
     * 生成统一错误视图（不含细节）。
     *
     * @return 错误视图
     */
    public Map<String, Object> error() {
        return error(this, null, null);
    }

    /**
     * 生成统一错误视图（带细节）。
     *
     * @param detail 面向排障的细节（可为 null；调用方需自行确保不泄漏敏感信息）
     * @return 错误视图
     */
    public Map<String, Object> error(String detail) {
        return error(this, detail, null);
    }

    /**
     * 生成统一错误视图。
     *
     * <p>字段：{@code code / message / detail / traceId / timestamp / path}。
     * traceId 取 MDC（E-02 接入真实链路后由 TraceIdFilter 统一填充），取不到填 {@code "-"}。</p>
     *
     * @param errorCode 错误码
     * @param detail    细节（可为 null）
     * @param path      请求路径（可为 null）
     * @return 错误视图
     */
    public static Map<String, Object> error(ErrorCode errorCode, String detail, String path) {
        ErrorCode code = errorCode == null ? SYSTEM_ERROR : errorCode;
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("code", code.code());
        view.put("message", code.message());
        view.put("detail", detail);
        view.put("traceId", currentTraceId());
        view.put("timestamp", System.currentTimeMillis());
        view.put("path", path);
        return view;
    }

    /**
     * 读取当前链路 traceId（E-01 阶段仅读 MDC，缺失填 {@code "-"}）。
     *
     * @return traceId
     */
    public static String currentTraceId() {
        // 【E-02】统一收敛到 TraceContext，避免多处各写一份"取 MDC 或占位符"的逻辑
        return com.enterprise.kb.common.trace.TraceContext.current();
    }
}
