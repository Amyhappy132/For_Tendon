-- 科普内容表：视频与文章的云端数据来源，支持在线更新、审核署名与版本增量。
-- 由 DB.initSchema 自动执行；IF NOT EXISTS 可重复运行。

CREATE TABLE IF NOT EXISTS `edu_content` (
    `id`                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `kind`               VARCHAR(16)  NOT NULL COMMENT 'video=科普视频, article=科普文章',
    `title`              VARCHAR(200) NOT NULL,
    `summary`            VARCHAR(500) NOT NULL DEFAULT '' COMMENT '列表摘要 / 视频简介',
    `body`               TEXT         DEFAULT NULL COMMENT '文章正文（纯文本或轻量段落），视频可留空',
    `cover_url`          VARCHAR(512) NOT NULL DEFAULT '' COMMENT '封面图 URL，空则客户端显示默认占位',
    `media_url`          VARCHAR(512) NOT NULL DEFAULT '' COMMENT '视频 URL，支持 /media/ 或对象存储地址',
    `duration_label`     VARCHAR(16)  NOT NULL DEFAULT '' COMMENT '展示用时长，如 03:25',
    `duration_sec`       INT UNSIGNED NOT NULL DEFAULT 0,
    `author`             VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '撰写人',
    `source`             VARCHAR(128) NOT NULL DEFAULT '' COMMENT '内容来源/出处，如 自研、手外科科普',
    `reviewer_doctor_id` BIGINT UNSIGNED DEFAULT NULL COMMENT '审核医生（关联 doctor_profile.admin_id）',
    `reviewed_at`        DATETIME     DEFAULT NULL COMMENT '审核时间',
    `disclaimer`         VARCHAR(512) NOT NULL DEFAULT '' COMMENT '免责声明',
    `tags`               VARCHAR(255) NOT NULL DEFAULT '' COMMENT '逗号分隔标签，供风险类型精准推荐',
    `views`              BIGINT UNSIGNED NOT NULL DEFAULT 0,
    `sort_order`         INT          NOT NULL DEFAULT 0 COMMENT '越大越靠前',
    `status`             VARCHAR(16)  NOT NULL DEFAULT 'published' COMMENT 'draft/published/offline',
    `version`            INT UNSIGNED NOT NULL DEFAULT 1 COMMENT '每次更新 +1，供客户端增量判断',
    `created_at`         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_edu_pub` (`kind`, `status`, `sort_order` DESC, `updated_at` DESC),
    KEY `idx_edu_updated` (`status`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='科普视频与文章（云端可更新）';

CREATE TABLE IF NOT EXISTS `edu_content_read` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `content_id`  BIGINT UNSIGNED NOT NULL,
    `user_id`     BIGINT UNSIGNED DEFAULT NULL,
    `device_id`   VARCHAR(128) NOT NULL DEFAULT '',
    `read_at`     DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_edu_read_content` (`content_id`),
    KEY `idx_edu_read_user` (`user_id`, `read_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='科普阅读/播放记录（热度与个性化推荐）';

-- 首次初始化种子数据（幂等）：与 App 内置 strings.xml 科普内容一致，之后可通过管理端增删改。
INSERT IGNORE INTO `edu_content`
    (`id`, `kind`, `title`, `summary`, `body`, `duration_label`, `tags`, `source`, `disclaimer`, `sort_order`, `status`) VALUES
    (1, 'video', '腱鞘炎的日常预防：三个护腕动作', '通过腕部背伸牵伸、拇指放松与前臂旋转，缓解长时间重复动作带来的肌腱负担。每个动作 10 次，每小时做一组。', '', '03:25', '康复训练,日常预防', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 90, 'published'),
    (2, 'article', '手腕负荷指数是怎么算出来的？', '结合关节屈伸角度、高负荷时长与佩戴时间，把一天的腕部负担折算成 0–100 的直观分值。', '负荷指数以腕部屈伸角超过 30° 的累计时间为主要权重，并叠加过度屈曲（&gt;45°）与前臂姿态偏离。分值越高，说明肌腱持续受力越久，需要更早安排休息与牵伸。', '', '负荷指数,SUSTAINED_FLEX', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 90, 'published'),
    (3, 'video', '腕带佩戴位置与松紧怎么调', '传感器贴合腕背、避开骨突，松紧以能插入一指为宜；过紧会影响血液循环，过松则容易晃动影响角度读数。', '', '05:12', '设备佩戴,校准', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 80, 'published'),
    (4, 'article', '前臂侧偏和俯仰，为什么也要看', '手腕不痛但总是酸？可能是前臂长期处于尺偏、旋转的不良姿态。', '打字、握鼠标时前臂若持续侧偏或俯仰，腕部肌腱会在非中立位被拉扯，即使屈伸角度不大也会累积疲劳。把姿态合理占比保持在较高水平，比单纯减少活动量更有效。', '', '姿态,DEVIATION_COMBO', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 80, 'published'),
    (5, 'video', '办公桌前的手腕中立位', '键盘与鼠标齐平、前臂自然平放，避免长时间尺偏或背伸；每工作 40 分钟起身活动 2 分钟。', '', '02:40', '工效学,DEVIATION_COMBO', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 70, 'published'),
    (6, 'article', '出现麻木和夜间痛，该注意什么', '麻木、放射痛与晨僵是需要留意的信号，别只靠休息硬扛。', '若出现持续麻木、手指无力、夜间痛醒或局部明显红肿发热，建议尽快到医院手外科或康复科评估，由医生判断是否需要支具固定或进一步检查。', '', '就医提示,HIGH_FLEX', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 70, 'published'),
    (7, 'video', '热敷与冷敷：什么时候用哪个', '急性红肿疼痛期优先冷敷，每次 10 分钟；慢性僵硬酸胀可温热敷 15 分钟，皮肤破损或感觉异常时停用。', '', '04:08', '物理治疗,热敷', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 60, 'published'),
    (8, 'article', '康复训练：循序渐进的三阶段', '从无痛范围内的轻柔活动，到等长收缩，再到耐力恢复，别一开始就猛练。', '第一阶段以休息和轻柔牵伸为主；疼痛减轻后做不引起疼痛的等长收缩；最后逐步恢复日常握力与耐力。任何动作引发锐痛都应立刻停止。', '', '康复训练,LOW_ROM_GUARD', 'TendonAI 内置科普', '科普内容仅供参考，不能替代医生诊断；疼痛持续或加重请及时就医。', 60, 'published');
