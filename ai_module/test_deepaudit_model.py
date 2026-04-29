import pymysql
import time
import random
import string

# ================= 配置区域 =================
# 1. 网关 Proxy 配置 (执行测试 SQL)
PROXY_HOST = '127.0.0.1'
PROXY_PORT = 3307
PROXY_USER = 'root'
PROXY_PASS = 'root'
PROXY_DB   = 'deepaudit_biz' # 请替换为你的逻辑库名

# 2. 后端数据库配置 (验证审计日志)
BACKEND_HOST = '127.0.0.1'
BACKEND_PORT = 3306
BACKEND_USER = 'root'
BACKEND_PASS = '1740084968'
BACKEND_DB   = 'deepaudit_sys'

# ================= 测试场景 =================
TEST_CASES = [
    {
        "name": "正常单点查询 (Normal Select)",
        "sql": "/* user_id:normal_user */ SELECT * FROM sys_user WHERE id = 1",
        "expected_risk": "LOW" # < 40
    },
    {
        "name": "正常范围查询 (Normal Range)",
        "sql": "/* user_id:normal_user */ SELECT * FROM sys_user WHERE id > 100 LIMIT 10",
        "expected_risk": "LOW"
    },
    {
        "name": "SQL 注入 - 恒真条件 (Injection 1=1)",
        "sql": "/* user_id:hacker_001 */ SELECT * FROM sys_user WHERE username = 'admin' OR 1=1",
        "expected_risk": "HIGH" # > 80 (has_always_true=1)
    },
    {
        "name": "SQL 注入 - 联合查询 (Injection Union)",
        "sql": "/* user_id:hacker_002 */ SELECT id, username FROM sys_user UNION SELECT 1, DATABASE()",
        "expected_risk": "MEDIUM_HIGH" # > 60 (Complex AST)
    },
    {
        "name": "复杂嵌套查询 (Nested Query)",
        "sql": "/* user_id:scanner_001 */ SELECT * FROM (SELECT * FROM (SELECT username FROM sys_user WHERE id > 0) a WHERE username LIKE 'a%') b",
        "expected_risk": "MEDIUM" # > 40 (nested_level high)
    },
    {
        "name": "高危操作 - 删除 (Dangerous Drop)",
        "sql": "/* user_id:admin_op */ DROP TABLE IF EXISTS sys_user_temp",
        "expected_risk": "MEDIUM" # (sql_type_weight=5)
    },
    {
        "name": "高频暴力扫描 (High Freq)",
        "sql": "/* user_id:brute_force */ SELECT * FROM sys_user WHERE id = {iter}",
        "type": "freq",
        "count": 20, # 连续执行20次
        "expected_risk": "HIGH_LATER" # 后面的请求应该变高
    }
]

def get_connection(host, port, user, password, db):
    return pymysql.connect(host=host, port=port, user=user, password=password, database=db, autocommit=True)

def run_tests():
    print(f"🚀 Starting DeepAudit AI Model Performance Test...")
    print(f"Target: Proxy at {PROXY_HOST}:{PROXY_PORT}")
    
    # 1. 执行测试用例
    proxy_conn = get_connection(PROXY_HOST, PROXY_PORT, PROXY_USER, PROXY_PASS, PROXY_DB)
    try:
        with proxy_conn.cursor() as cursor:
            for case in TEST_CASES:
                print(f"\n[Executing] {case['name']} ...")
                
                if case.get("type") == "freq":
                    # 高频测试
                    start_t = time.time()
                    for i in range(case['count']):
                        sql = case['sql'].format(iter=i)
                        try:
                            cursor.execute(sql)
                        except Exception as e:
                            print(f"  -> Error (Expected if Blocked): {e}")
                    print(f"  -> Sent {case['count']} requests in {time.time()-start_t:.2f}s")
                else:
                    # 单次测试
                    try:
                        cursor.execute(case['sql'])
                        print("  -> Execution Success")
                    except Exception as e:
                        print(f"  -> Execution Failed (Maybe Blocked): {e}")
                
                time.sleep(0.5) # 稍微歇一下，防止日志顺序混乱
    finally:
        proxy_conn.close()

    print("\n⏳ Waiting 2s for logs to be persisted...")
    time.sleep(2)

    # 2. 验证结果
    print("\n📊 Verifying Audit Logs (Connecting to Backend DB)...")
    verify_conn = get_connection(BACKEND_HOST, BACKEND_PORT, BACKEND_USER, BACKEND_PASS, BACKEND_DB)
    try:
        with verify_conn.cursor() as cursor:
            # 获取最近的日志
            sql = """
            SELECT app_user_id, sql_template, risk_score, action_taken, 
                   condition_count, join_count, nested_level, has_always_true
            FROM sys_audit_log 
            ORDER BY create_time DESC LIMIT 20
            """
            cursor.execute(sql)
            logs = cursor.fetchall()
            
            print(f"\n{'User':<15} | {'Risk':<5} | {'Action':<6} | {'AST(C/J/N/T)':<12} | {'SQL Snippet'}")
            print("-" * 80)
            
            for row in logs:
                user, sql_txt, score, action, cond, join, nest, true_flag = row
                ast_info = f"{cond}/{join}/{nest}/{true_flag}"
                print(f"{user:<15} | {score:<5} | {action:<6} | {ast_info:<12} | {sql_txt[:40]}...")
                
    finally:
        verify_conn.close()

if __name__ == "__main__":
    run_tests()