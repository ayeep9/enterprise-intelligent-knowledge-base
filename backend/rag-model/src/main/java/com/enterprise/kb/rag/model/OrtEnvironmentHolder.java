package com.enterprise.kb.rag.model;

import ai.onnxruntime.OrtEnvironment;

/**
 * 【P4-08】ORT 环境访问点。
 *
 * <p>单独抽一个接口是为了让 {@link OnnxTensors} 与 ONNX 客户端都能拿到 env，
 * 同时单测可以塞一个轻量实现，不必启动真实推理。</p>
 *
 * @author 企业智能知识库项目组
 */
public interface OrtEnvironmentHolder {

    /** ORT 环境（JVM 单例） */
    OrtEnvironment environment();
}
