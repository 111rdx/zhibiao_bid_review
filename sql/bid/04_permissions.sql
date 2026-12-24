-- 首次安装时在若依角色管理中提供可勾选的功能权限，不自动授权现有角色。
INSERT INTO sys_menu(menu_name,parent_id,order_num,path,menu_type,visible,status,create_by,create_time)
VALUES ('智标研判',0,10,'bid','M','1','0','admin',UTC_TIMESTAMP());
SET @bid_root = LAST_INSERT_ID();
INSERT INTO sys_menu(menu_name,parent_id,order_num,menu_type,perms,create_by,create_time) VALUES
('新建项目',@bid_root,1,'F','bid:project:add','admin',UTC_TIMESTAMP()),
('项目列表',@bid_root,2,'F','bid:project:list','admin',UTC_TIMESTAMP()),
('项目详情',@bid_root,3,'F','bid:project:query','admin',UTC_TIMESTAMP()),
('项目归档',@bid_root,4,'F','bid:project:archive','admin',UTC_TIMESTAMP()),
('成员列表',@bid_root,5,'F','bid:member:list','admin',UTC_TIMESTAMP()),
('管理成员',@bid_root,6,'F','bid:member:edit','admin',UTC_TIMESTAMP()),
('上传材料',@bid_root,7,'F','bid:document:add','admin',UTC_TIMESTAMP()),
('材料列表',@bid_root,8,'F','bid:document:list','admin',UTC_TIMESTAMP()),
('材料版本',@bid_root,9,'F','bid:document:query','admin',UTC_TIMESTAMP()),
('发布材料',@bid_root,10,'F','bid:document:publish','admin',UTC_TIMESTAMP()),
('查看与检索原文',@bid_root,11,'F','bid:evidence:query','admin',UTC_TIMESTAMP()),
('发起研判',@bid_root,12,'F','bid:review:add','admin',UTC_TIMESTAMP()),
('审查列表',@bid_root,13,'F','bid:review:list','admin',UTC_TIMESTAMP()),
('审查详情',@bid_root,14,'F','bid:review:query','admin',UTC_TIMESTAMP()),
('编辑应答',@bid_root,15,'F','bid:review:edit','admin',UTC_TIMESTAMP()),
('提交复核',@bid_root,16,'F','bid:review:submit','admin',UTC_TIMESTAMP()),
('独立复核',@bid_root,17,'F','bid:review:approve','admin',UTC_TIMESTAMP()),
('发起补证',@bid_root,18,'F','bid:gap:add','admin',UTC_TIMESTAMP()),
('补证列表',@bid_root,19,'F','bid:gap:list','admin',UTC_TIMESTAMP()),
('提交补证',@bid_root,20,'F','bid:gap:submit','admin',UTC_TIMESTAMP()),
('处理补证',@bid_root,21,'F','bid:gap:resolve','admin',UTC_TIMESTAMP()),
('任务进度',@bid_root,22,'F','bid:task:query','admin',UTC_TIMESTAMP()),
('取消任务',@bid_root,23,'F','bid:task:cancel','admin',UTC_TIMESTAMP()),
('重试任务',@bid_root,24,'F','bid:task:retry','admin',UTC_TIMESTAMP()),
('申请导出',@bid_root,25,'F','bid:export:add','admin',UTC_TIMESTAMP()),
('导出记录',@bid_root,26,'F','bid:export:query','admin',UTC_TIMESTAMP()),
('下载正式应答',@bid_root,27,'F','bid:export:download','admin',UTC_TIMESTAMP());
