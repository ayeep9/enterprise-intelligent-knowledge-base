-- ===================================================================
-- 企业智能知识库系统 - 阶段2 初始化数据
-- 数据库：kb_db
--
-- 内容：
--   1. 三个内置角色：ROLE_ADMIN / ROLE_KB_MANAGER / ROLE_KB_VIEWER
--   2. 权限点：4 个菜单 + 20 个接口权限（含阶段4 的 doc:parse 与阶段5 的 kb:search）
--   3. 两个演示账号：admin（管理员）、viewer（只读用户），初始密码均为 123456
--   4. 两个演示知识库：一个私有、一个公开，并给 admin 授 ADMIN 权限
--
-- 脚本可重复执行：先按固定ID清理种子数据，再插入。
--
-- 执行方式：
--   mysql -ukb -p kb_db < 02-init-data.sql
-- ===================================================================

SET NAMES utf8mb4;

-- -------------------------------------------------------------------
-- 0. 清理既有种子数据（只影响下面用到的固定ID，不动业务数据）
-- -------------------------------------------------------------------
DELETE FROM `sys_role_permission` WHERE `role_id` IN (1, 2, 3);
DELETE FROM `sys_user_role` WHERE `user_id` IN (1, 2);
DELETE FROM `sys_permission` WHERE `id` BETWEEN 1 AND 99;
DELETE FROM `sys_role` WHERE `id` IN (1, 2, 3);
DELETE FROM `sys_user` WHERE `id` IN (1, 2);
DELETE FROM `kb_member` WHERE `kb_id` IN (1, 2);
DELETE FROM `kb_knowledge_base` WHERE `id` IN (1, 2);

-- -------------------------------------------------------------------
-- 1. 用户
--    password 为 BCrypt("123456") 的哈希，每次加密结果不同但均可校验通过
-- -------------------------------------------------------------------
INSERT INTO `sys_user` (`id`, `username`, `password`, `nickname`, `email`, `status`, `remark`)
VALUES (1, 'admin', '$2a$10$ezUZF1lTDxZ/rUgOay79QOmzUcu3KmCjkQiMcRP7VF3MI1tMrRw72',
        '系统管理员', 'admin@example.com', 1, '内置超级管理员，拥有全部权限'),
       (2, 'viewer', '$2a$10$ezUZF1lTDxZ/rUgOay79QOmzUcu3KmCjkQiMcRP7VF3MI1tMrRw72',
        '只读用户', 'viewer@example.com', 1, '演示账号，仅有只读权限');

-- -------------------------------------------------------------------
-- 2. 角色
-- -------------------------------------------------------------------
INSERT INTO `sys_role` (`id`, `role_code`, `role_name`, `description`, `sort`, `status`)
VALUES (1, 'ROLE_ADMIN', '超级管理员', '拥有系统全部权限', 1, 1),
       (2, 'ROLE_KB_MANAGER', '知识库管理员', '可创建与管理知识库、上传文档', 2, 1),
       (3, 'ROLE_KB_VIEWER', '知识库只读用户', '仅可查看知识库、文档与问答', 3, 1);

-- -------------------------------------------------------------------
-- 3. 权限点
--    1-4   菜单权限
--    10-16 系统管理接口权限
--    20-24 知识库接口权限
--    30-32 文档接口权限
--    40    智能问答接口权限
-- -------------------------------------------------------------------
INSERT INTO `sys_permission` (`id`, `perm_code`, `perm_name`, `type`, `parent_id`, `path`, `icon`, `sort`, `status`)
VALUES
    -- 菜单
    (1, 'menu:system', '系统管理', 'MENU', 0, '/system', 'Setting', 1, 1),
    (2, 'menu:kb', '知识库管理', 'MENU', 0, '/knowledge-base', 'Files', 2, 1),
    (3, 'menu:doc', '文档管理', 'MENU', 0, '/document', 'Document', 3, 1),
    (4, 'menu:chat', '智能问答', 'MENU', 0, '/chat', 'ChatDotRound', 4, 1),
    -- 系统管理
    (10, 'system:user:list', '用户查询', 'API', 1, NULL, NULL, 1, 1),
    (11, 'system:user:create', '用户新增', 'API', 1, NULL, NULL, 2, 1),
    (12, 'system:user:update', '用户修改', 'API', 1, NULL, NULL, 3, 1),
    (13, 'system:user:delete', '用户删除', 'API', 1, NULL, NULL, 4, 1),
    (14, 'system:user:assign', '用户分配角色', 'API', 1, NULL, NULL, 5, 1),
    (15, 'system:role:list', '角色查询', 'API', 1, NULL, NULL, 6, 1),
    (16, 'system:role:assign', '角色分配权限', 'API', 1, NULL, NULL, 7, 1),
    -- 知识库
    (20, 'kb:create', '知识库创建', 'API', 2, NULL, NULL, 1, 1),
    (21, 'kb:list', '知识库查询', 'API', 2, NULL, NULL, 2, 1),
    (22, 'kb:update', '知识库修改', 'API', 2, NULL, NULL, 3, 1),
    (23, 'kb:delete', '知识库删除', 'API', 2, NULL, NULL, 4, 1),
    (24, 'kb:member:manage', '知识库成员管理', 'API', 2, NULL, NULL, 5, 1),
    (25, 'kb:search', '知识库检索', 'API', 2, NULL, NULL, 6, 1),
    -- 文档
    (30, 'doc:upload', '文档上传', 'API', 3, NULL, NULL, 1, 1),
    (31, 'doc:list', '文档查询', 'API', 3, NULL, NULL, 2, 1),
    (32, 'doc:delete', '文档删除', 'API', 3, NULL, NULL, 3, 1),
    (33, 'doc:parse', '文档解析', 'API', 3, NULL, NULL, 4, 1),
    -- 问答
    (40, 'chat:ask', '智能问答', 'API', 4, NULL, NULL, 1, 1),
    -- 【P2-03】向量死信管理（仅授予 ROLE_ADMIN，见 db/09-vector-dl-permission.sql）
    (50, 'vector:dl:list', '向量死信查询', 'API', 0, NULL, NULL, 1, 1),
    (51, 'vector:dl:retry', '向量死信手动重试', 'API', 0, NULL, NULL, 2, 1),
    -- 【P2-08】知识库计数重算修复（仅授予 ROLE_ADMIN，见 db/10-kb-count-recalc-permission.sql）
    (52, 'kb:count:recalc', '知识库计数修复', 'API', 0, NULL, NULL, 3, 1),
    -- 【P2-09】知识库计数巡检（仅授予 ROLE_ADMIN，见 db/11-kb-count-inspect.sql）
    (53, 'kb:count:inspect', '知识库计数巡检', 'API', 0, NULL, NULL, 4, 1),
    -- 【P2-10】死信批量操作（仅授予 ROLE_ADMIN，见 db/12-vector-dl-batch-permission.sql）
    (54, 'vector:dl:batch', '向量死信批量操作', 'API', 0, NULL, NULL, 3, 1),
    -- 【P2-11】死信清理管理（仅授予 ROLE_ADMIN，见 db/13-vector-dl-clean.sql）
    (55, 'vector:dl:clean', '向量死信清理管理', 'API', 0, NULL, NULL, 4, 1),
    -- 【P2-12】知识库回收站（仅授予 ROLE_ADMIN，见 db/14-kb-recycle.sql）
    (56, 'kb:recycle:list', '知识库回收站查看', 'API', 0, NULL, NULL, 5, 1),
    (57, 'kb:recycle:restore', '知识库回收站恢复', 'API', 0, NULL, NULL, 6, 1),
    (58, 'kb:recycle:remove', '知识库回收站永久删除', 'API', 0, NULL, NULL, 7, 1),
    -- 【P2-13】文档回收站（仅授予 ROLE_ADMIN，见 db/15-doc-recycle.sql）
    (59, 'doc:recycle:list', '文档回收站查看', 'API', 0, NULL, NULL, 8, 1),
    (60, 'doc:recycle:restore', '文档回收站恢复', 'API', 0, NULL, NULL, 9, 1),
    (61, 'doc:recycle:remove', '文档回收站永久删除', 'API', 0, NULL, NULL, 10, 1),
    -- 【P2-16】文档解析任务调度与死信（仅授予 ROLE_ADMIN，见 db/17-parse-task.sql）
    (66, 'parse:task:list', '解析任务查询', 'API', 0, NULL, NULL, 13, 1),
    (67, 'parse:task:retry', '解析任务手动重试', 'API', 0, NULL, NULL, 14, 1),
    (68, 'parse:dl:list', '解析死信查询', 'API', 0, NULL, NULL, 15, 1),
    (69, 'parse:dl:retry', '解析死信手动重试', 'API', 0, NULL, NULL, 16, 1),
    -- 【P2-18】监控看板（仅授予 ROLE_ADMIN，见 db/18-monitor-permission.sql）
    (70, 'monitor:view', '监控看板查询', 'API', 0, NULL, NULL, 17, 1),
    -- 【P2-19】监控看板前端页面（菜单/页面权限，仅授予 ROLE_ADMIN，见 db/19-monitor-dashboard-permission.sql）
    (71, 'monitor:dashboard:view', '全链路指标看板', 'MENU', 0, '/monitor/dashboard', 'Monitor', 18, 1),
    -- 【P2-21】文档更新与历史版本快照（授予 ROLE_ADMIN + ROLE_KB_MANAGER，见 db/21-doc-snapshot.sql）
    (72, 'doc:update', '文档内容/标题更新', 'API', 3, NULL, NULL, 5, 1),
    (73, 'doc:snapshot:list', '文档历史版本查看', 'API', 3, NULL, NULL, 6, 1),
    (74, 'doc:snapshot:restore', '文档历史版本回滚', 'API', 3, NULL, NULL, 7, 1),
    -- 【P2-22】文档快照清理（全局运维动作，仅授予 ROLE_ADMIN，见 db/22-doc-snapshot-clean.sql）
    (75, 'doc:snapshot:clean', '文档快照清理', 'API', 3, NULL, NULL, 8, 1),
    -- 【P2-24】文档快照导出（授予 ROLE_ADMIN + ROLE_KB_MANAGER，见 db/24-doc-snapshot-export-permission.sql）
    (76, 'doc:snapshot:export', '文档快照导出', 'API', 3, NULL, NULL, 9, 1),
    -- 【P2-26】异步任务中心（授予 ROLE_ADMIN + ROLE_KB_MANAGER，见 db/26-async-task.sql）
    (77, 'async:task:list', '异步任务查看', 'API', 1, NULL, NULL, 10, 1),
    (78, 'async:task:cancel', '异步任务取消', 'API', 1, NULL, NULL, 11, 1),
    -- 【P2-27】任务告警消息（授予 ROLE_ADMIN + ROLE_KB_MANAGER，见 db/27-async-message.sql）
    (79, 'async:msg:list', '任务告警消息查看', 'API', 1, NULL, NULL, 12, 1),
    (80, 'async:msg:read', '任务告警消息标记已读', 'API', 1, NULL, NULL, 13, 1);

-- -------------------------------------------------------------------
-- 4. 用户-角色
-- -------------------------------------------------------------------
INSERT INTO `sys_user_role` (`id`, `user_id`, `role_id`)
VALUES (1, 1, 1),
       (2, 2, 3);

-- -------------------------------------------------------------------
-- 5. 角色-权限
--    ROLE_ADMIN    ：全部权限
--    ROLE_KB_MANAGER：知识库/文档全量 + 问答
--    ROLE_KB_VIEWER ：只读（菜单 + 查询类接口）
-- -------------------------------------------------------------------
INSERT INTO `sys_role_permission` (`id`, `role_id`, `permission_id`)
VALUES
    -- ROLE_ADMIN -> 全部权限（含阶段4 新增的 doc:parse）
    (1, 1, 1), (2, 1, 2), (3, 1, 3), (4, 1, 4),
    (5, 1, 10), (6, 1, 11), (7, 1, 12), (8, 1, 13), (9, 1, 14), (10, 1, 15), (11, 1, 16),
    (12, 1, 20), (13, 1, 21), (14, 1, 22), (15, 1, 23), (16, 1, 24), (41, 1, 25),
    (17, 1, 30), (18, 1, 31), (19, 1, 32), (39, 1, 33),
    (20, 1, 40),
    -- 【P2-03】向量死信管理仅授予 ROLE_ADMIN（不授予 KB_MANAGER / KB_VIEWER）
    (50, 1, 50), (51, 1, 51),
    -- 【P2-08】知识库计数修复仅授予 ROLE_ADMIN
    (52, 1, 52),
    -- 【P2-09】知识库计数巡检仅授予 ROLE_ADMIN
    (53, 1, 53),
    -- 【P2-10】死信批量操作（批量归档/删除）仅授予 ROLE_ADMIN；批量重试沿用 vector:dl:retry
    (54, 1, 54),
    -- 【P2-11】死信清理管理仅授予 ROLE_ADMIN
    (55, 1, 55),
    -- 【P2-12】知识库回收站（查看/恢复/永久删除）仅授予 ROLE_ADMIN
    (56, 1, 56), (57, 1, 57), (58, 1, 58),
    -- 【P2-13】文档回收站（查看/恢复/永久删除）仅授予 ROLE_ADMIN
    (59, 1, 59), (60, 1, 60), (61, 1, 61),
    -- 【P2-16】文档解析任务调度与死信（查看/重试）仅授予 ROLE_ADMIN
    (66, 1, 66), (67, 1, 67), (68, 1, 68), (69, 1, 69),
    -- 【P2-18】监控看板查询仅授予 ROLE_ADMIN
    (70, 1, 70),
    -- 【P2-19】全链路指标看板页面（菜单权限）仅授予 ROLE_ADMIN
    (71, 1, 71),
    -- 【P2-21】文档更新 + 历史版本查看/回滚（授予 ROLE_ADMIN）
    (72, 1, 72), (73, 1, 73), (74, 1, 74),
    -- 【P2-22】文档快照清理（全局运维动作）仅授予 ROLE_ADMIN
    (78, 1, 75),
    -- 【P2-24】文档快照导出（授予 ROLE_ADMIN + ROLE_KB_MANAGER）
    (79, 1, 76),
    -- 【P2-26】异步任务中心：查看与取消（授予 ROLE_ADMIN）
    (81, 1, 77), (82, 1, 78),
    -- 【P2-27】任务告警消息：查看与标记已读（授予 ROLE_ADMIN）
    (85, 1, 79), (86, 1, 80),
    -- ROLE_KB_MANAGER -> 知识库/文档 + 问答 + 文档解析
    (21, 2, 2), (22, 2, 3), (23, 2, 4),
    (24, 2, 20), (25, 2, 21), (26, 2, 22), (27, 2, 23), (28, 2, 24), (42, 2, 25),
    (29, 2, 30), (30, 2, 31), (31, 2, 32), (40, 2, 33),
    -- 【P2-21】文档更新 + 历史版本查看/回滚（与 doc:delete 同授权范围）
    (75, 2, 72), (76, 2, 73), (77, 2, 74),
    -- 【P2-24】文档快照导出（与 doc:snapshot:list 同授权范围）
    (80, 2, 76),
    -- 【P2-26】异步任务中心：查看与取消（授予 ROLE_KB_MANAGER）
    (83, 2, 77), (84, 2, 78),
    -- 【P2-27】任务告警消息：查看与标记已读（授予 ROLE_KB_MANAGER）
    (87, 2, 79), (88, 2, 80),
    (32, 2, 40),
    -- ROLE_KB_VIEWER -> 只读 + 检索（检索结果仍受知识库成员权限限制，不会因有 kb:search 就越权）
    (33, 3, 2), (34, 3, 3), (35, 3, 4),
    (36, 3, 21), (37, 3, 31), (38, 3, 40), (43, 3, 25);

-- -------------------------------------------------------------------
-- 6. 演示知识库
--    1 = 私有（仅成员可见）  2 = 公开（全员可读）
-- -------------------------------------------------------------------
INSERT INTO `kb_knowledge_base` (`id`, `name`, `description`, `owner_id`, `visibility`, `status`)
VALUES (1, '企业制度知识库', '公司规章制度、流程规范等内部文档', 1, 0, 1),
       (2, '公共技术文档库', '对全员开放的技术资料，用于演示公开知识库', 1, 1, 1);

-- -------------------------------------------------------------------
-- 7. 知识库成员：admin 对私有知识库拥有 ADMIN 权限
-- -------------------------------------------------------------------
INSERT INTO `kb_member` (`id`, `kb_id`, `subject_type`, `subject_id`, `perm`)
VALUES (1, 1, 'USER', 1, 'ADMIN');
