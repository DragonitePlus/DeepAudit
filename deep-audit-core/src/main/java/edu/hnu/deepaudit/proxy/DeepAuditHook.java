package edu.hnu.deepaudit.proxy;

import edu.hnu.deepaudit.analysis.DlpEngine;
import edu.hnu.deepaudit.analysis.SqlDeepAnalyzer;
import edu.hnu.deepaudit.control.RiskStateMachine;
import edu.hnu.deepaudit.model.SysAuditLog;
import edu.hnu.deepaudit.persistence.JdbcRepository;
import edu.hnu.deepaudit.proxy.factory.DeepAuditFactory;
import edu.hnu.deepaudit.service.AnomalyDetectionService;
import org.apache.shardingsphere.infra.database.core.connector.ConnectionProperties;
import org.apache.shardingsphere.infra.executor.sql.hook.SQLExecutionHook;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DeepAudit Hook - Real-time Blocking Enabled
 */
public class DeepAuditHook implements SQLExecutionHook {

    private final DeepAuditFactory factory = DeepAuditFactory.getInstance();
    private final RiskStateMachine riskStateMachine = factory.getRiskStateMachine();
    private final AnomalyDetectionService anomalyDetectionService = factory.getAnomalyDetectionService();
    private final DlpEngine dlpEngine = factory.getDlpEngine();
    private final JdbcRepository jdbcRepository = factory.getJdbcRepository();

    private static final Pattern USER_ID_HINT_PATTERN = Pattern.compile("/\\* user_id:(.*?) \\*/");
    private static final ThreadLocal<AuditContext> AUDIT_CONTEXT = new ThreadLocal<>();

    @Override
    public void start(String dataSourceName, String sql, List<Object> parameters,
                      ConnectionProperties connectionProperties, boolean isTrunkThread) {

        AUDIT_CONTEXT.remove();
        String userId = resolveUserId(sql);
        if (userId == null) userId = "unknown";

        try {
            // 1. 获取【当前 SQL】的独立风险分
            SqlDeepAnalyzer.SqlFeatures astFeatures = SqlDeepAnalyzer.analyze(sql);
            int currentSqlRisk = (int) anomalyDetectionService.detectRisk(userId, LocalDateTime.now(), sql, astFeatures);

            // 2. 交互状态机，获取【全局累积】风险
            // 调用重构后的方法
            String[] stateResult = riskStateMachine.checkStatusWithScore(userId, currentSqlRisk);
            String currentState = stateResult[0]; // 状态机中的等级
            int totalRiskScore = (int) Double.parseDouble(stateResult[1]); // Redis 里的累积总分
            String action = stateResult[2]; // 建议动作

            // 3. 规范化日志：第一段 - 检测明细
            System.out.println(String.format(
                    "[DETECTION] User: %-12s | Current SQL Risk: %-3d | SQL: %s",
                    userId, currentSqlRisk, truncateSql(sql)
            ));

            // 4. 规范化日志：第二段 - 画像状态
            System.out.println(String.format(
                    "[STATE]     User: %-12s | Total Accum Score: %-3d | Status: %s",
                    userId, totalRiskScore, currentState
            ));

            // 5. 最终裁决逻辑
            if ("BLOCK".equals(action)) {
                // 特殊逻辑：如果是被状态机“封禁”的（即单次分不高但总分高），日志要有区别
                String reason = (currentSqlRisk >= 80) ? "Single High Risk" : "Account Blocked";

                System.err.println(String.format(
                        "🛑 [VERDICT] BLOCKING -> User: %s | Final Action: %s | Reason: %s",
                        userId, action, reason
                ));

                logAudit(userId, sql, "BLOCK", reason, totalRiskScore, astFeatures, "unknown");
                throw new RuntimeException("DeepAudit Blocked: Total Risk Score (" + totalRiskScore + ") too high.");
            }

            AUDIT_CONTEXT.set(new AuditContext(userId, sql, System.currentTimeMillis(), totalRiskScore, astFeatures));

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            System.err.println("[ERROR] DeepAudit Engine: " + e.getMessage());
        }
    }

    @Override
    public void finishSuccess() {
        AuditContext context = AUDIT_CONTEXT.get();
        if (context != null) {
            // 规范化日志：第三段 - 通过裁决
            System.out.println(String.format(
                    "✅ [VERDICT] PASS     -> User: %s | Standing Total Risk: %d",
                    context.userId, context.riskScore
            ));
            logAudit(context.userId, context.sql, "PASS", null, context.riskScore, context.astFeatures, "unknown");
            AUDIT_CONTEXT.remove();
        }
    }

    @Override
    public void finishFailure(Exception e) {
        try {
            AuditContext context = AUDIT_CONTEXT.get();
            if (context != null) {
                // 即使执行失败，也要记录日志 (可能包含未遂攻击信息)
                String tableNames = "unknown";
                if (context.astFeatures != null && context.astFeatures.tableNames != null) {
                    tableNames = String.join(",", context.astFeatures.tableNames);
                }

                logAudit(context.userId, context.sql, "PASS", "Error: " + e.getMessage(),
                        context.riskScore, context.astFeatures, tableNames);
            }
        } finally {
            AUDIT_CONTEXT.remove();
        }
    }

    private void logAudit(String userId, String sql, String action, String extraInfo, int riskScore,
                          SqlDeepAnalyzer.SqlFeatures ast, String tableNames) {
        new Thread(() -> {
            try {
                SysAuditLog log = new SysAuditLog();
                log.setTraceId(UUID.randomUUID().toString());
                log.setAppUserId(userId);
                log.setSqlTemplate(sql);
                log.setTableNames(tableNames);
                log.setRiskScore(riskScore);
                log.setActionTaken(action);
                log.setCreateTime(LocalDateTime.now());
                log.setExtraInfo(extraInfo != null ? extraInfo : "{}");
                if (ast != null) {
                    log.setConditionCount(ast.conditionCount);
                    log.setJoinCount(ast.joinCount);
                    log.setNestedLevel(ast.nestedLevel);
                    log.setHasAlwaysTrue(ast.hasAlwaysTrueCondition);
                    log.setSqlHash(String.valueOf(sql.hashCode()));
                }
                jdbcRepository.saveAuditLog(log);
            } catch (Exception ex) {
                System.err.println("DeepAudit: Failed to save audit log: " + ex.getMessage());
            }
        }).start();
    }

    private String truncateSql(String sql) {
        if (sql == null) return "";
        return sql.length() > 60 ? sql.substring(0, 60) + "..." : sql;
    }

    private String resolveUserId(String sql) {
        if (sql == null) return null;
        Matcher matcher = USER_ID_HINT_PATTERN.matcher(sql);
        if (matcher.find()) return matcher.group(1).trim();
        return null;
    }

    private static class AuditContext {
        String userId; String sql; long startTime; int riskScore; SqlDeepAnalyzer.SqlFeatures astFeatures;
        public AuditContext(String userId, String sql, long startTime, int riskScore, SqlDeepAnalyzer.SqlFeatures astFeatures) {
            this.userId = userId; this.sql = sql; this.startTime = startTime; this.riskScore = riskScore; this.astFeatures = astFeatures;
        }
    }
}