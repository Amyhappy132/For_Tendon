-- ============================================================================
-- TendonAI 云端数据库结构  (MySQL 8.0+ / InnoDB / utf8mb4)
--
-- 目标：
--   1) 逐帧保存「每时每刻」的腕部弯曲欧拉角（50Hz，ESP32-C3 NOTIFY 帧）；
--   2) 预计算便于判断腱鞘炎（尤其 de Quervain 桡骨茎突狭窄性腱鞘炎）的暴露指标；
--   3) 与 App 现有字段一一对应，避免客户端再猜口径。
--
-- 对应关系（app/src/main/java/com/example/tendonai）：
--   BleProtocol.ImuFrame : jointDeg / roll / pitch / q0 / q1 / qJoint / frameCounter
--   Metrics.java         : FLEX_THRESHOLD=30, HIGH_THRESHOLD=45,
--                          ROLL_WARN=10, ROLL_BAD=20, PITCH_WARN=20, PITCH_BAD=35,
--                          loadScore = 100*(0.65*屈曲暴露 + 0.35*avgDeg/60)
--   ConsultSession.java  : consent_version = data-upload-v1
--
-- 容量提醒：50Hz × 8h = 144 万行/人/天。原始帧按月分区、建议只留 90 天；
--           判断类查询一律走 minute/hour/day 汇总表，不要扫 wrist_frame。
--
-- 合规提醒：这是「风险筛查」，不是诊断。是否腱鞘炎必须由医生结合
--           Finkelstein 试验、压痛与超声判断；本结构只提供可解释的暴露证据。
-- ============================================================================

SET NAMES utf8mb4;

-- ----------------------------------------------------------------------------
-- 1. 用户、授权、设备
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `app_user` (
    `id`            BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `open_id`       VARCHAR(64)  NOT NULL COMMENT '登录主体：手机号哈希 / 第三方 openid，不存明文密码',
    `display_name`  VARCHAR(64)  DEFAULT NULL,
    `status`        TINYINT      NOT NULL DEFAULT 1 COMMENT '1=正常 0=停用',
    `created_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_open_id` (`open_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户（去标识化，健康数据用内部 id 关联）';

CREATE TABLE IF NOT EXISTS `consent_record` (
    `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`         BIGINT UNSIGNED NOT NULL,
    `consent_version` VARCHAR(32)  NOT NULL COMMENT '对应 App 的 data-upload-v1',
    `scope`           VARCHAR(255) NOT NULL DEFAULT 'wrist_frame,consult_message'
                                    COMMENT '授权上传的数据范围',
    `action`          TINYINT      NOT NULL COMMENT '1=同意上传 0=撤回授权',
    `source`          VARCHAR(32)  NOT NULL DEFAULT 'app_login' COMMENT '触发入口：登录勾选框',
    `client_ip`       VARCHAR(45)  DEFAULT NULL,
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_user_time` (`user_id`, `created_at` DESC),
    CONSTRAINT `fk_consent_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据上传授权审计：登录即授权，撤回后不再写入新帧';

CREATE TABLE IF NOT EXISTS `device` (
    `id`           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`      BIGINT UNSIGNED NOT NULL,
    `ble_mac`      VARCHAR(32)  NOT NULL COMMENT 'ESP32-C3 MAC 地址',
    `model`        VARCHAR(32)  NOT NULL DEFAULT 'TendonAI-V2',
    `firmware_ver` VARCHAR(32)  DEFAULT NULL COMMENT 'v1=56字节无姿态，v2=64字节带 roll/pitch',
    `bound_at`     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `unbound_at`   DATETIME(3)  DEFAULT NULL,
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_mac_user` (`ble_mac`, `user_id`),
    KEY `idx_user` (`user_id`),
    CONSTRAINT `fk_device_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='绑定的手环';

-- ----------------------------------------------------------------------------
-- 2. 采集会话与上传批次（离线补传 / 幂等去重）
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `wrist_session` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '一次连接/佩戴会话',
    `user_id`     BIGINT UNSIGNED NOT NULL,
    `device_id`   BIGINT UNSIGNED NOT NULL,
    `started_at`  DATETIME(3) NOT NULL,
    `ended_at`    DATETIME(3) DEFAULT NULL,
    `frame_count` INT         NOT NULL DEFAULT 0,
    `active_ms`   BIGINT      NOT NULL DEFAULT 0 COMMENT '有效采样时长（跳过断连空档）',
    PRIMARY KEY (`id`),
    KEY `idx_user_start` (`user_id`, `started_at` DESC),
    CONSTRAINT `fk_session_user`   FOREIGN KEY (`user_id`)   REFERENCES `app_user` (`id`),
    CONSTRAINT `fk_session_device` FOREIGN KEY (`device_id`) REFERENCES `device` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='佩戴会话';

CREATE TABLE IF NOT EXISTS `wrist_frame_batch` (
    `id`                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`            BIGINT UNSIGNED NOT NULL,
    `session_id`         BIGINT UNSIGNED DEFAULT NULL,
    `client_batch_id`    VARCHAR(64)  NOT NULL COMMENT '客户端生成的 UUID，重试不会重复入库',
    `frame_count`        INT          NOT NULL,
    `first_event_time_ms` BIGINT      NOT NULL,
    `last_event_time_ms`  BIGINT      NOT NULL,
    `upload_status`      TINYINT      NOT NULL DEFAULT 0 COMMENT '0=已接收 1=已校验 2=已聚合',
    `created_at`         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_client_batch` (`user_id`, `client_batch_id`),
    KEY `idx_user_time` (`user_id`, `last_event_time_ms` DESC),
    CONSTRAINT `fk_batch_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='逐帧上传批次（移动端批量 POST）';

-- ----------------------------------------------------------------------------
-- 3. 逐帧原始数据：每时每刻的弯曲欧拉角
--    按 event_date 做 RANGE COLUMNS 分区，便于按天归档 / 删除。
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `wrist_frame` (
    `user_id`         BIGINT UNSIGNED NOT NULL,
    `event_date`      DATE         AS (DATE(`local_time`)) STORED COMMENT '分区键（设备本地日期）',
    `event_time_ms`   BIGINT UNSIGNED NOT NULL COMMENT '权威时刻：App 收到帧的 Unix UTC 毫秒',
    `local_time`      DATETIME(3)  NOT NULL COMMENT '设备本地时间，用于按小时统计',
    `frame_counter`   SMALLINT UNSIGNED NOT NULL COMMENT '固件 uint16 序号，配合时间戳防重复',
    `session_id`      BIGINT UNSIGNED NOT NULL,
    `batch_id`        BIGINT UNSIGNED NOT NULL,

    -- 原始四元数 (x,y,z,w)：保留后可重算任意欧拉角/坐标系，避免只存角度丢失信息
    `q0_x` FLOAT NOT NULL COMMENT '近端绝对姿态 x',
    `q0_y` FLOAT NOT NULL,
    `q0_z` FLOAT NOT NULL,
    `q0_w` FLOAT NOT NULL,
    `q1_x` FLOAT NOT NULL COMMENT '远端绝对姿态 x',
    `q1_y` FLOAT NOT NULL,
    `q1_z` FLOAT NOT NULL,
    `q1_w` FLOAT NOT NULL,
    `qj_x` FLOAT NOT NULL COMMENT '关节相对姿态 x（已扣中立位）',
    `qj_y` FLOAT NOT NULL,
    `qj_z` FLOAT NOT NULL,
    `qj_w` FLOAT NOT NULL,

    -- 欧拉角（度）
    `flex_deg`   FLOAT NOT NULL COMMENT '关节弯曲角 jointDeg = qJoint 主旋转角',
    `roll_deg`   FLOAT NOT NULL DEFAULT 0 COMMENT '近端侧偏，绕 X 轴 ±180°（尺偏/桡偏）',
    `pitch_deg`  FLOAT NOT NULL DEFAULT 0 COMMENT '近端俯仰，绕 Y 轴 ±90°',
    `yaw_deg`    FLOAT DEFAULT NULL COMMENT '预留：当前固件未下发，可由四元数补算；NULL 表示无数据',
    `has_posture` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '0=v1帧(无 roll/pitch)，不参与姿态评估',

    -- 逐帧派生：不存也能算，但存了可直接筛风险帧
    `dt_ms`          SMALLINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '距上一有效帧间隔 ms，0=断连空档不计时长',
    `posture_level`  TINYINT NOT NULL COMMENT '0=合理 1=留意 2=不良（Metrics.postureLevel）',
    `worst_issue`    TINYINT NOT NULL COMMENT '0=无 1=屈曲 2=侧偏 3=俯仰（Metrics.worstIssue）',
    `server_received_at` DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),

    PRIMARY KEY (`user_id`, `event_date`, `event_time_ms`, `frame_counter`),
    KEY `idx_session` (`session_id`, `event_time_ms`),
    KEY `idx_batch`   (`batch_id`),
    KEY `idx_risk`    (`user_id`, `event_date`, `posture_level`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='腕部逐帧欧拉角（50Hz，按月分区）'
PARTITION BY RANGE COLUMNS(`event_date`) (
    PARTITION `p202612` VALUES LESS THAN ('2027-01-01'),
    PARTITION `p202701` VALUES LESS THAN ('2027-02-01'),
    PARTITION `p202702` VALUES LESS THAN ('2027-03-01'),
    PARTITION `pmax`    VALUES LESS THAN (MAXVALUE)
);
-- 滚动维护示例（每月执行一次，然后 REORGANIZE PARTITION pmax）：
-- ALTER TABLE `wrist_frame` DROP PARTITION `p202612`;
-- ALTER TABLE `wrist_frame` REORGANIZE PARTITION `pmax` INTO (
--     PARTITION `p202703` VALUES LESS THAN ('2027-04-01'),
--     PARTITION `pmax`    VALUES LESS THAN (MAXVALUE));

-- ----------------------------------------------------------------------------
-- 4. 预聚合：所有「是否腱鞘炎」的判断都应查这些表
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `wrist_metrics_minute` (
    `user_id`        BIGINT UNSIGNED NOT NULL,
    `minute_at`      DATETIME     NOT NULL COMMENT '设备本地整分钟',
    `local_hour`     TINYINT UNSIGNED NOT NULL,
    `frames`         INT          NOT NULL DEFAULT 0,
    `active_ms`      BIGINT       NOT NULL DEFAULT 0,
    `flex_ms`        BIGINT       NOT NULL DEFAULT 0 COMMENT '|flex|>30° 累计时长',
    `high_ms`        BIGINT       NOT NULL DEFAULT 0 COMMENT '|flex|>45° 累计时长',
    `reasonable_ms`  BIGINT       NOT NULL DEFAULT 0 COMMENT '三维均达标时长',
    `avg_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `max_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `min_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `rom_deg`        DECIMAL(6,2) NOT NULL DEFAULT 0 COMMENT '活动度 = max-min（下降提示保护性制动）',
    `avg_roll_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `avg_pitch_deg`  DECIMAL(6,2) NOT NULL DEFAULT 0,
    `load_score`     DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '与 App 同公式 0~100',
    `hist_0_ms`      BIGINT NOT NULL DEFAULT 0 COMMENT '0~15° 时长',
    `hist_1_ms`      BIGINT NOT NULL DEFAULT 0 COMMENT '15~30°',
    `hist_2_ms`      BIGINT NOT NULL DEFAULT 0 COMMENT '30~45°',
    `hist_3_ms`      BIGINT NOT NULL DEFAULT 0 COMMENT '45~60°',
    `hist_4_ms`      BIGINT NOT NULL DEFAULT 0 COMMENT '>60°',
    `cycles`         INT          NOT NULL DEFAULT 0 COMMENT '屈伸往复周期数（峰值/过零检测）',
    `peak_ang_vel`   DECIMAL(8,2) NOT NULL DEFAULT 0 COMMENT '角速度峰值 °/s',
    `peak_ang_acc`   DECIMAL(8,2) NOT NULL DEFAULT 0 COMMENT '角加速度峰值 °/s²，瞬时冲击',
    `max_static_ms`  INT          NOT NULL DEFAULT 0 COMMENT '最长一次不良姿态持续 ms',
    `deviation_combo_ms` BIGINT   NOT NULL DEFAULT 0 COMMENT '|roll|>10° 且 |flex|>30° 同时成立时长（类 Finkelstein 体位）',
    PRIMARY KEY (`user_id`, `minute_at`),
    KEY `idx_hour` (`user_id`, `local_hour`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='分钟级指标（风险判断主表）';

CREATE TABLE IF NOT EXISTS `wrist_metrics_hour` (
    `user_id`        BIGINT UNSIGNED NOT NULL,
    `hour_at`        DATETIME     NOT NULL COMMENT '设备本地整点',
    `local_hour`     TINYINT UNSIGNED NOT NULL,
    `frames`         INT          NOT NULL DEFAULT 0,
    `active_ms`      BIGINT       NOT NULL DEFAULT 0,
    `flex_ms`        BIGINT       NOT NULL DEFAULT 0,
    `high_ms`        BIGINT       NOT NULL DEFAULT 0,
    `reasonable_ms`  BIGINT       NOT NULL DEFAULT 0,
    `avg_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `max_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `rom_deg`        DECIMAL(6,2) NOT NULL DEFAULT 0,
    `avg_roll_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `avg_pitch_deg`  DECIMAL(6,2) NOT NULL DEFAULT 0,
    `load_score`     DECIMAL(5,2) NOT NULL DEFAULT 0,
    `cycles`         INT          NOT NULL DEFAULT 0,
    `deviation_combo_ms` BIGINT   NOT NULL DEFAULT 0,
    PRIMARY KEY (`user_id`, `hour_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='小时级指标（对齐 App 的 hourlyLoad）';

CREATE TABLE IF NOT EXISTS `wrist_daily_summary` (
    `user_id`        BIGINT UNSIGNED NOT NULL,
    `stat_date`      DATE         NOT NULL,
    `sessions`       INT          NOT NULL DEFAULT 0,
    `frames`         INT          NOT NULL DEFAULT 0,
    `active_ms`      BIGINT       NOT NULL DEFAULT 0,
    `flex_ms`        BIGINT       NOT NULL DEFAULT 0,
    `high_ms`        BIGINT       NOT NULL DEFAULT 0,
    `reasonable_ms`  BIGINT       NOT NULL DEFAULT 0,
    `avg_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `max_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `min_flex_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `rom_deg`        DECIMAL(6,2) NOT NULL DEFAULT 0,
    `avg_roll_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `avg_pitch_deg`  DECIMAL(6,2) NOT NULL DEFAULT 0,
    `load_score`     DECIMAL(5,2) NOT NULL DEFAULT 0,
    `hist_0_ms`      BIGINT NOT NULL DEFAULT 0,
    `hist_1_ms`      BIGINT NOT NULL DEFAULT 0,
    `hist_2_ms`      BIGINT NOT NULL DEFAULT 0,
    `hist_3_ms`      BIGINT NOT NULL DEFAULT 0,
    `hist_4_ms`      BIGINT NOT NULL DEFAULT 0,
    `cycles`         INT          NOT NULL DEFAULT 0,
    `cycles_per_hour` DECIMAL(7,2) NOT NULL DEFAULT 0 COMMENT '重复频率，腱鞘炎核心诱因',
    `longest_static_flex_ms` BIGINT NOT NULL DEFAULT 0 COMMENT '最长持续屈曲，静态负荷',
    `deviation_combo_ms`     BIGINT NOT NULL DEFAULT 0 COMMENT '屈曲+侧偏复合暴露',
    `rest_ratio`     DECIMAL(5,4) NOT NULL DEFAULT 0 COMMENT '低负荷间歇占比（恢复不足则风险升高）',
    PRIMARY KEY (`user_id`, `stat_date`),
    KEY `idx_date_load` (`stat_date`, `load_score`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='日汇总（对齐 App 的 DailyRecord）';

-- ----------------------------------------------------------------------------
-- 5. 腱鞘炎判断：风险事件 + 可解释评估
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `wrist_risk_event` (
    `id`             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`        BIGINT UNSIGNED NOT NULL,
    `session_id`     BIGINT UNSIGNED DEFAULT NULL,
    `event_type`     VARCHAR(32)  NOT NULL COMMENT 'SUSTAINED_FLEX / HIGH_FLEX / DEVIATION_COMBO / REPETITION_BURST / LOW_ROM_GUARD / NO_REST',
    `severity`       TINYINT      NOT NULL COMMENT '1=留意 2=预警 3=高危',
    `started_at`     DATETIME(3)  NOT NULL,
    `ended_at`       DATETIME(3)  DEFAULT NULL,
    `duration_ms`    BIGINT       NOT NULL DEFAULT 0,
    `peak_flex_deg`  DECIMAL(6,2) NOT NULL DEFAULT 0,
    `avg_roll_deg`   DECIMAL(6,2) NOT NULL DEFAULT 0,
    `avg_pitch_deg`  DECIMAL(6,2) NOT NULL DEFAULT 0,
    `evidence_json`  JSON         DEFAULT NULL COMMENT '触发阈值快照与代表帧，供医生/客服回看',
    `handled`        TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否已人工跟进（咨询页转人工）',
    PRIMARY KEY (`id`),
    KEY `idx_user_time` (`user_id`, `started_at` DESC),
    KEY `idx_type` (`user_id`, `event_type`, `severity`),
    CONSTRAINT `fk_risk_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='风险动作片段（可直接推送到咨询窗口）';

CREATE TABLE IF NOT EXISTS `tenosynovitis_assessment` (
    `id`                  BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`             BIGINT UNSIGNED NOT NULL,
    `assessment_date`     DATE         NOT NULL COMMENT '评估归属日',
    `window_type`         VARCHAR(16)  NOT NULL COMMENT 'day / 7d / 30d',
    `window_start`        DATETIME(3)  NOT NULL,
    `window_end`          DATETIME(3)  NOT NULL,

    `risk_score`          DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '0~100 综合风险分',
    `risk_level`          TINYINT      NOT NULL DEFAULT 0 COMMENT '0=低 1=中 2=高 3=建议就诊',

    -- 六项可解释因子（0~100），能回答「为什么风险高」
    `exposure_score`      DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '屈曲暴露',
    `repetition_score`    DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '重复频率',
    `deviation_score`     DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '屈曲+尺/桡偏复合体位',
    `static_score`        DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '持续静态负荷',
    `recovery_score`      DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '休息不足（越高越差）',
    `rom_score`           DECIMAL(5,2) NOT NULL DEFAULT 0 COMMENT '活动度下降/保护性制动',

    -- 支撑统计（前端与医生可直接读）
    `total_active_ms`        BIGINT       NOT NULL DEFAULT 0,
    `flex_exposure_ratio`    DECIMAL(5,4) NOT NULL DEFAULT 0,
    `high_exposure_ratio`    DECIMAL(5,4) NOT NULL DEFAULT 0,
    `cycles_per_hour`        DECIMAL(7,2) NOT NULL DEFAULT 0,
    `longest_static_flex_ms` BIGINT       NOT NULL DEFAULT 0,
    `deviation_combo_ms`     BIGINT       NOT NULL DEFAULT 0,
    `rest_ratio`             DECIMAL(5,4) NOT NULL DEFAULT 0,
    `rom_deg`                DECIMAL(6,2) NOT NULL DEFAULT 0,

    `advice`          VARCHAR(500) DEFAULT NULL COMMENT '生成的建议文案',
    `recommend_clinic` TINYINT(1)  NOT NULL DEFAULT 0 COMMENT '是否建议线下就诊',
    `model_version`   VARCHAR(32)  NOT NULL DEFAULT 'rule-v1' COMMENT '规则/模型版本，便于回溯',
    `source`          VARCHAR(16)  NOT NULL DEFAULT 'rule' COMMENT 'rule / ai',
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_window` (`user_id`, `assessment_date`, `window_type`, `model_version`),
    KEY `idx_user_level` (`user_id`, `risk_level`, `assessment_date` DESC),
    CONSTRAINT `fk_assess_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='腱鞘炎风险评估（结论 + 六项归因）';

CREATE TABLE IF NOT EXISTS `assessment_event_ref` (
    `assessment_id` BIGINT UNSIGNED NOT NULL,
    `event_id`      BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (`assessment_id`, `event_id`),
    KEY `idx_event` (`event_id`),
    CONSTRAINT `fk_ref_assess` FOREIGN KEY (`assessment_id`) REFERENCES `tenosynovitis_assessment` (`id`),
    CONSTRAINT `fk_ref_event`  FOREIGN KEY (`event_id`)      REFERENCES `wrist_risk_event` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='评估结论引用的证据片段';

-- ----------------------------------------------------------------------------
-- 6. 咨询消息（对应刚完成的 ConsultFragment：AI 与人工共用一条会话流）
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS `consult_message` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`     BIGINT UNSIGNED NOT NULL,
    `session_id`  VARCHAR(64)  NOT NULL COMMENT '客户端会话 id',
    `sender_role` TINYINT      NOT NULL COMMENT '0=用户 1=AI 2=人工 3=系统',
    `content`     TEXT         NOT NULL,
    `created_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_user_session` (`user_id`, `session_id`, `id`),
    CONSTRAINT `fk_msg_user` FOREIGN KEY (`user_id`) REFERENCES `app_user` (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='咨询会话：AI 与人工消息同表，靠 sender_role 区分';

-- ----------------------------------------------------------------------------
-- 7. 常用查询视图
-- ----------------------------------------------------------------------------

CREATE OR REPLACE VIEW `v_wrist_daily_risk` AS
SELECT d.user_id,
       d.stat_date,
       d.active_ms,
       d.avg_flex_deg,
       d.rom_deg,
       d.cycles_per_hour,
       d.longest_static_flex_ms,
       d.deviation_combo_ms,
       d.rest_ratio,
       d.load_score,
       a.risk_score,
       a.risk_level,
       a.exposure_score,
       a.repetition_score,
       a.deviation_score,
       a.static_score,
       a.recovery_score,
       a.rom_score,
       a.advice
FROM `wrist_daily_summary` d
LEFT JOIN `tenosynovitis_assessment` a
       ON a.user_id = d.user_id
      AND a.assessment_date = d.stat_date
      AND a.window_type = 'day'
      AND a.id = (SELECT MAX(a2.id) FROM `tenosynovitis_assessment` a2
                  WHERE a2.user_id = d.user_id
                    AND a2.assessment_date = d.stat_date
                    AND a2.window_type = 'day');

-- ============================================================================
-- 附：推荐评分口径（rule-v1，可在服务端实现，前端只展示结果）
--
--   exposure   = MIN(100, 100 * flex_ms / active_ms)
--   repetition = 下限 30 次/小时→0 分，上限 300 次/小时→100 分，线性截断
--   deviation  = MIN(100, 100 * deviation_combo_ms / active_ms)
--   static     = MIN(100, 100 * longest_static_flex_ms / 60000)
--   recovery   = 100 * (1 - rest_ratio)
--   rom        = MIN(100, 100 * MAX(0, 45 - rom_deg) / 45)
--
--   risk_score = 0.30*exposure + 0.20*repetition + 0.20*deviation
--              + 0.15*static + 0.10*recovery + 0.05*rom
--   risk_level = <30 低 / 30~55 中 / 55~75 高 / >=75 建议就诊
--
-- 说明：Finkelstein 试验需要「拇指内收 + 腕尺偏」，当前硬件没有拇指传感器，
--       deviation_combo_ms（屈曲 + 侧偏同时成立）只是近似体位，不能当作确诊依据。
-- ============================================================================
