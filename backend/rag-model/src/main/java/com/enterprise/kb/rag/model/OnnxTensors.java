package com.enterprise.kb.rag.model;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.TensorInfo;
import java.util.ArrayList;
import java.util.List;

/**
 * 【P4-08】ONNX 张量小工具。
 *
 * <p>只做三件容易写错的事：</p>
 * <ol>
 *     <li>把 id 序列补 padding 成 {@code [1, seq]} 的 int64 张量；</li>
 *     <li>按输出形状区分"句向量"（rank 2）与"逐 token 向量"（rank 3，需 mean-pool）；</li>
 *     <li>L2 归一化——BGE 系输出未归一化，余弦相似度必须自己归。</li>
 * </ol>
 *
 * @author 企业智能知识库项目组
 */
final class OnnxTensors {

    private OnnxTensors() {
    }

    /** 构造 {@code [1, seq]} 的 int64 张量 */
    static OnnxTensor ids(OrtEnvironmentHolder holder, long[] ids, int seqLen) throws OrtException {
        long[] padded = new long[seqLen];
        for (int i = 0; i < seqLen; i++) {
            padded[i] = i < ids.length ? ids[i] : 0L;
        }
        return OnnxTensor.createTensor(holder.environment(), new long[][]{padded});
    }

    /** 构造 attention_mask（非 0 id 记 1） */
    static OnnxTensor mask(OrtEnvironmentHolder holder, long[] ids, int seqLen) throws OrtException {
        long[] padded = new long[seqLen];
        for (int i = 0; i < seqLen; i++) {
            padded[i] = i < ids.length && ids[i] != 0L ? 1L : 0L;
        }
        return OnnxTensor.createTensor(holder.environment(), new long[][]{padded});
    }

    /** 构造全 0 的 token_type_ids */
    static OnnxTensor zeroTypes(OrtEnvironmentHolder holder, int seqLen) throws OrtException {
        return OnnxTensor.createTensor(holder.environment(), new long[][]{new long[seqLen]});
    }

    /** 输出形状 */
    static long[] shape(OnnxTensor tensor) {
        return ((TensorInfo) tensor.getInfo()).getShape();
    }

    /**
     * 取句向量：rank 2 直接取第 0 行；rank 3 对 seq 维做 mean-pool。
     *
     * @param tensor 输出张量
     * @param dim    期望维度
     * @return 归一化向量
     */
    static float[] toEmbedding(OnnxTensor tensor, int dim) {
        long[] shape = shape(tensor);
        float[] out = new float[dim];
        java.nio.FloatBuffer buffer = tensor.getFloatBuffer();
        if (shape.length == 2) {
            int rowDim = (int) shape[1];
            int copy = Math.min(dim, rowDim);
            for (int i = 0; i < copy; i++) {
                out[i] = buffer.get(i);
            }
        } else if (shape.length == 3) {
            // BGE 系用的是 CLS pooling：取第 0 个 token（[CLS]）的隐藏状态，
            // 而不是 mean-pooling —— 后者在 BGE 上会明显掉 Recall（官方说明）。
            int rowDim = (int) shape[2];
            int copy = Math.min(dim, rowDim);
            for (int i = 0; i < copy; i++) {
                out[i] = buffer.get(i);
            }
        } else {
            throw new IllegalStateException("不支持的向量输出形状：" + java.util.Arrays.toString(shape));
        }
        return l2Normalize(out);
    }

    /**
     * 取重排原始分：优先取第一个输出张量的第 0 个元素。
     *
     * @param tensor 输出张量
     * @return 原始分（可能是 logit）
     */
    static double toScore(OnnxTensor tensor) {
        java.nio.FloatBuffer buffer = tensor.getFloatBuffer();
        return buffer.remaining() == 0 ? 0.0d : buffer.get(0);
    }

    /** L2 归一化（零向量原样返回，避免除零变 NaN） */
    static float[] l2Normalize(float[] vector) {
        double norm = 0.0d;
        for (float v : vector) {
            norm += (double) v * v;
        }
        if (norm <= 1.0e-12) {
            return vector;
        }
        double inverse = 1.0d / Math.sqrt(norm);
        float[] out = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            out[i] = (float) (vector[i] * inverse);
        }
        return out;
    }

    /** 便于单测：返回非零下标 */
    static List<Integer> nonZero(float[] vector) {
        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < vector.length; i++) {
            if (vector[i] != 0.0f) {
                indexes.add(i);
            }
        }
        return indexes;
    }
}
