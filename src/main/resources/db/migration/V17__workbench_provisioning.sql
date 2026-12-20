-- 全库只允许一条初始化记录。删除账号不删除标记，运行角色也无权重置它。
CREATE TABLE workbench_provisioning (
    initialized boolean PRIMARY KEY DEFAULT true CHECK (initialized)
);

-- 升级时即使预置账号已全部撤销，仍以申请、审计或限流记录为准，禁止再次自动开户。
-- 若旧库已清空所有账号痕迹，迁移后须由所有者在服务启动前手工插入标记。
INSERT INTO workbench_provisioning (initialized)
SELECT true
WHERE EXISTS (SELECT 1 FROM workbench_account)
   OR EXISTS (SELECT 1 FROM workbench_application)
   OR EXISTS (SELECT 1 FROM workbench_account_event)
   OR EXISTS (SELECT 1 FROM workbench_request_limit);
