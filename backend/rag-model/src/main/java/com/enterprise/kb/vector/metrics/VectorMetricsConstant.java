package com.enterprise.kb.vector.metrics;

/**
 * 向量一致性模块（P2-01 功能 + P2-02 埋点）的 Prometheus 指标常量。
 *
 * <p><b>为什么集中定义</b>：指标名与标签值是"对外契约"——Grafana 面板、Prometheus 告警规则、
 * 单元测试都依赖它们。散落在各处字符串里，改一个名字就会出现"面板永远没数据"的静默故障，
 * 因此统一收敛到常量类，并在文档 `docs/p2/p2-02-vector-observability.md` 中登记。</p>
 *
 * <p><b>命名与导出说明</b>：</p>
 * <ul>
 *     <li>名字统一小写下划线，Micrometer 的 Prometheus 约定不会改写它们；</li>
 *     <li>Counter 名字以 {@code _total} 结尾时，Micrometer 导出仍是单个 {@code _total}
 *         （不会出现 {@code _total_total}）；</li>
 *     <li>Timer 会导出为 {@code <名字>_seconds}（秒为单位）与 {@code <名字>_seconds_count}
 *         等序列 —— 面板与告警里使用导出后的名字；</li>
 *     <li>标签只保留一个维度（{@code result} 或 {@code lock}），避免标签基数膨胀。</li>
 * </ul>
 *
 * @author 企业智能知识库项目组
 */
public final class VectorMetricsConstant {

    private VectorMetricsConstant() {
    }

    // ==================================================================
    // 通用标签
    // ==================================================================

    /** 结果标签名 */
    public static final String TAG_RESULT = "result";

    /** 锁标签名 */
    public static final String TAG_LOCK = "lock";

    /** 【P6-13 N-04】操作类型标签名（目前仅 delete） */
    public static final String TAG_OP = "op";

    /** 【P6-13 N-04】操作类型：删除 */
    public static final String OP_DELETE = "delete";

    // ==================================================================
    // 向量删除维度
    // ==================================================================

    /** 向量删除结果计数：{@code vector_delete_total{result=success|short_retry_fail|enter_dl}} */
    public static final String VECTOR_DELETE_TOTAL = "vector_delete_total";

    /** 删除结果：成功（含内部短重试后成功） */
    public static final String DELETE_RESULT_SUCCESS = "success";

    /** 删除结果：本地短重试全部失败（向量删除最终失败） */
    public static final String DELETE_RESULT_SHORT_RETRY_FAIL = "short_retry_fail";

    /** 删除结果：已转存死信（失败被记录，等待补偿）；与上者可能不同——死信写入自身也可能失败 */
    public static final String DELETE_RESULT_ENTER_DL = "enter_dl";

    /**
     * 删除结果：Milvus 已知不可用，快速失败短路（未进入业务重试）。
     *
     * <p>【P6-02 D5】这类失败不是"删不掉"，而是"现在连不上，稍后由死信补偿重试"，
     * 与 {@code short_retry_fail} 分开统计，避免故障期把重试失败率打成 100%。</p>
     */
    public static final String DELETE_RESULT_FAST_FAIL = "fast_fail";

    /** 向量删除耗时（含内部短重试），Timer；导出为 {@code vector_delete_retry_duration_seconds} */
    public static final String VECTOR_DELETE_RETRY_DURATION = "vector_delete_retry_duration";

    // ==================================================================
    // 死信补偿维度
    // ==================================================================

    /** 死信补偿结果计数：{@code vector_dl_retry_total{result=success|fail|archive}} */
    public static final String VECTOR_DL_RETRY_TOTAL = "vector_dl_retry_total";

    /** 补偿结果：成功（向量已删除，死信置为已成功） */
    public static final String DL_RESULT_SUCCESS = "success";

    /** 补偿结果：本次失败，将退避后继续重试 */
    public static final String DL_RESULT_FAIL = "fail";

    /** 补偿结果：超过最大重试次数，归档停止重试 */
    public static final String DL_RESULT_ARCHIVE = "archive";

    /**
     * 待重试死信数量（{@code status = 0}），Gauge。
     *
     * <p>取值来自定时刷新的缓存值（默认 30s 一次），<b>不在抓取路径上查库</b>：
     * Prometheus 抓取频率高于数据库巡检频率，若每次抓取都查库会放大数据库压力。</p>
     */
    public static final String VECTOR_DL_PENDING_GAUGE = "vector_dl_pending_gauge";

    /** 【P2-03】归档死信人工重试结果计数：{@code vector_dl_manual_retry_total{result=success|fail}} */
    public static final String VECTOR_DL_MANUAL_RETRY_TOTAL = "vector_dl_manual_retry_total";

    /** 【P2-03】人工重试结果：成功（向量已删除，死信置为已成功） */
    public static final String MANUAL_RETRY_RESULT_SUCCESS = "success";

    /** 【P2-03】人工重试结果：失败（保留归档状态，retry_count+1） */
    public static final String MANUAL_RETRY_RESULT_FAIL = "fail";    /**
     * 【P6-04 任务 5.2】人工重试结果：按知识库限流拒绝。
     *
     * <p>与 {@code fail} 分开：拒绝不是"删除失败"，而是"根本没调用 Milvus"，
     * 混在一起会让运维误判 Milvus 健康度。</p>
     */
    public static final String MANUAL_RETRY_RESULT_RATE_LIMITED = "rate_limited";

    /**
     * 【P6-13 N-04】重复死信拦截计数：{@code dl_dup_skip_total{op=delete}}。
     *
     * <p>冷却态并发删除同一文档时，后到的投递在短窗口内命中幂等键被直接丢弃；
     * 该计数用来回答"重复投递是否真的被挡住"，而不是只看 pending 行数。</p>
     */
    public static final String VECTOR_DL_DUP_SKIP_TOTAL = "dl_dup_skip_total";

    // ==================================================================
    // 【P6-03】死信补偿任务可观测（开始/成功/失败/跳过/重试次数）
    // ==================================================================

    /**
     * 补偿任务各阶段计数：{@code vector_dl_compensation_total{phase=start|lock_miss|empty|finish|error}}
     *
     * <p>为什么按 phase 而不按文档打标签：补偿是批量任务，按文档打标签会让基数随文档数增长。</p>
     */
    public static final String VECTOR_DL_COMPENSATION_TOTAL = "vector_dl_compensation_total";

    /** 补偿阶段：开始（本轮取得锁并开始处理） */
    public static final String COMPENSATION_PHASE_START = "start";

    /** 补偿阶段：未取得分布式锁（其它实例在跑或 Redis 不可用） */
    public static final String COMPENSATION_PHASE_LOCK_MISS = "lock_miss";

    /** 补偿阶段：本轮无到期死信（跳过） */
    public static final String COMPENSATION_PHASE_EMPTY = "empty";

    /** 补偿阶段：正常结束 */
    public static final String COMPENSATION_PHASE_FINISH = "finish";

    /** 补偿阶段：异常结束（本轮跳过错过的死信，下一轮继续） */
    public static final String COMPENSATION_PHASE_ERROR = "error";

    /** 补偿单轮耗时，Timer；导出为 {@code vector_dl_compensation_duration_seconds} */
    public static final String VECTOR_DL_COMPENSATION_DURATION = "vector_dl_compensation_duration";

    /**
     * 补偿重试次数直方图：{@code vector_dl_compensation_retry_count{result=success|fail|archive}}
     *
     * <p>用来回答"要重试几次才能真正收敛"，比只看成功/失败率更能判断向量库故障的持续时间。</p>
     */
    public static final String VECTOR_DL_COMPENSATION_RETRY_COUNT = "vector_dl_compensation_retry_count";

    // ==================================================================
    // GC 孤儿回收维度
    // ==================================================================

    /** GC 触发计数：{@code vector_gc_run_total{lock=acquired|failed}} */
    public static final String VECTOR_GC_RUN_TOTAL = "vector_gc_run_total";

    /** 锁标签值：取得锁，本轮真正执行了清扫 */
    public static final String LOCK_ACQUIRED = "acquired";

    /** 锁标签值：未取得锁（其它实例在扫或 Redis 不可用），本轮跳过 */
    public static final String LOCK_FAILED = "failed";

    /** 本轮 GC 清理成功的切片数量（Counter，按切片累加） */
    public static final String VECTOR_GC_CLEAN_CHUNK_TOTAL = "vector_gc_clean_chunk_total";

    /** GC 执行异常计数（异常仍按原样抛出，仅打点观测） */
    public static final String VECTOR_GC_EXCEPTION_TOTAL = "vector_gc_exception_total";

    /** GC 单次执行耗时，Timer；导出为 {@code vector_gc_duration_seconds} */
    public static final String VECTOR_GC_DURATION = "vector_gc_duration";
}
