package edu.hnu.deepaudit.service;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import edu.hnu.deepaudit.analysis.FeatureExtractor;
import edu.hnu.deepaudit.analysis.SqlDeepAnalyzer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.io.File;
import java.nio.FloatBuffer;
import java.time.LocalDateTime;
import java.util.Collections;

/**
 * Anomaly Detection Service (Hybrid Scoring Version)
 */
public class AnomalyDetectionService {

    private static final Logger log = LoggerFactory.getLogger(AnomalyDetectionService.class);

    private JedisPool jedisPool;
    private OrtSession session;
    private OrtEnvironment env;
    private String currentModelPath;

    public AnomalyDetectionService() {
    }

    public synchronized void reloadModel(String modelPath) {
        if (modelPath == null || modelPath.equals(currentModelPath)) {
            return;
        }
        log.info("Reloading AI Model from: {}", modelPath);
        try {
            if (session != null) {
                session.close();
                session = null;
            }
            if (env != null) {
                env.close();
                env = null;
            }
            this.env = OrtEnvironment.getEnvironment();
            File modelFile = new File(modelPath);
            if (modelFile.exists()) {
                this.session = env.createSession(modelPath, new OrtSession.SessionOptions());
                this.currentModelPath = modelPath;
                log.info("DeepAudit: ONNX Model reloaded successfully.");
            } else {
                log.warn("DeepAudit: ONNX Model NOT found at {}. AI detection disabled.", modelPath);
            }
        } catch (Exception e) {
            log.error("Failed to reload AI model", e);
        }
    }

    public void setJedisPool(JedisPool jedisPool) {
        this.jedisPool = jedisPool;
    }

    /**
     * Synchronous Risk Detection using Hybrid Scoring (AI + Rules)
     */
    public double detectRisk(String userId, LocalDateTime eventTime, String sql, SqlDeepAnalyzer.SqlFeatures astFeatures) {
        // 如果模型未加载，直接依靠独立的规则兜底返回分数
        if (session == null) {
            return calculateRuleBasedRisk(sql, astFeatures);
        }

        try {
            // 1. Get Real Frequency from Redis
            int freq = 1;
            if (jedisPool != null) {
                try (Jedis jedis = jedisPool.getResource()) {
                    long currentMinute = System.currentTimeMillis() / 60000;
                    String key = "freq:" + userId + ":" + currentMinute;
                    freq = (int) jedis.incr(key);
                    if (freq == 1) {
                        jedis.expire(key, 60);
                    }
                } catch (Exception e) {
                    log.warn("Redis freq check failed: {}", e.getMessage());
                }
            }

            // 2. SQL Type Weight
            int sqlTypeWeight = 1;
            String lowerSql = sql.toLowerCase();
            if (lowerSql.contains("drop ") || lowerSql.contains("truncate ") || lowerSql.contains("grant ")) sqlTypeWeight = 5;
            else if (lowerSql.contains("update ") || lowerSql.contains("delete ") || lowerSql.contains("insert ")) sqlTypeWeight = 3;

            // 3. Feature Engineering (8 Dimensions)
            float[] features = FeatureExtractor.extractFeatures(
                    eventTime, freq, sqlTypeWeight,
                    astFeatures.conditionCount, astFeatures.joinCount, astFeatures.nestedLevel, astFeatures.hasAlwaysTrueCondition
            );

            // 4. Run Inference
            long[] shape = new long[]{1, features.length};
            try (OnnxTensor tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(features), shape)) {
                OrtSession.Result result = session.run(Collections.singletonMap("float_input", tensor));
                float[][] scores = (float[][]) result.get(1).getValue();
                float rawScore = scores[0][0]; // Isolation Forest Score (typically -0.5 to 0.5)

                // 核心逻辑修改：分段式风险评估
                double aiRisk = 0.0;
                if (rawScore < 0) {
                    // 🔴 异常分支：采用平滑增长。轻微异常(0 ~ -0.05)给分极低，严重异常才给高分。
                    // rawScore 通常在 -0.5 到 0 之间
                    aiRisk = 10.0 + (Math.abs(rawScore) * 150.0);
                } else {
                    // 🟢 正常分支：背景噪音极低化 (0.1 ~ 0.5 分)
                    aiRisk = Math.max(0.1, 0.5 - (rawScore * 1.0));
                }

// 🔥 行为补偿：将频率阈值调高至 30 (人类操作的安全边界)
                if (freq > 30) {
                    // 超过 30 次后才开始指数增长，让扫描器无处遁形
                    aiRisk += Math.pow(1.3, (freq - 30));
                }

// 混合决策
                double ruleRisk = calculateRuleBasedRisk(sql, astFeatures);
                double finalRisk = Math.max(aiRisk, ruleRisk);
                finalRisk = Math.min(100.0, finalRisk);

                log.info("AI Anomaly Detected - User: {}, RawScore: {}, RuleRisk: {}, AiRisk: {}, FinalRisk: {}", userId, rawScore, ruleRisk, aiRisk, finalRisk);

                // 注意：如果 Hook 类在后续调用了 lua 脚本（它负责累积并记录），此处不需要手动 hincrByFloat，
                // 否则会导致双倍计分。此处保留原有逻辑防止其他模块依赖，建议后续排查。
                if (finalRisk > 0) {
                    updateRiskState(userId, finalRisk);
                }

                return finalRisk;
            }
        } catch (Exception e) {
            log.error("AI Inference Failed, falling back to Safety Net Rules.", e);
            // 模型推理异常时，返回硬规则底线分
            return calculateRuleBasedRisk(sql, astFeatures);
        }
    }

    /**
     * 🟢 独立的规则引擎兜底：返回该操作的硬性底线分
     */
    private double calculateRuleBasedRisk(String sql, SqlDeepAnalyzer.SqlFeatures ast) {
        String lowerSql = sql.toLowerCase();
        double ruleRisk = 0.0;

        // 规则 1: 注入必杀 (1=1) -> 绝对阻断
        if (ast.hasAlwaysTrueCondition) {
            return 100.0;
        }

        // 规则 2: DDL 高危操作 (DROP/TRUNCATE) -> 至少 80 分
        if (lowerSql.contains("drop ") || lowerSql.contains("truncate ") || lowerSql.contains("grant ")) {
            ruleRisk = Math.max(ruleRisk, 80.0);
        }

        // 规则 3: 深度嵌套 (疑似自动化攻击) -> 至少 60 分
        if (ast.nestedLevel >= 3) {
            ruleRisk = Math.max(ruleRisk, 60.0);
        }

        // 规则 4: 复杂关联 (疑似 DoS) -> 至少 50 分
        if (ast.joinCount >= 3) {
            ruleRisk = Math.max(ruleRisk, 50.0);
        }

        return ruleRisk;
    }

    private void updateRiskState(String userId, double riskScore) {
        if (jedisPool == null) return;
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.hincrByFloat("audit:risk:" + userId, "score", riskScore);
        } catch (Exception e) { /* ignore */ }
    }

    public void close() {
        try {
            if (session != null) session.close();
            if (env != null) env.close();
        } catch (Exception e) { /* ignore */ }
    }
}