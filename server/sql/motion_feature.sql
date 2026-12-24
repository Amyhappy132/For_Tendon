-- 动作衍生特征上报（由 Android MotionFeatures 每 10 秒汇总一次）。
-- 来源：现有 50Hz 双 MPU6050 四元数与欧拉角，零硬件改动。

CREATE TABLE IF NOT EXISTS `wrist_motion_feature` (
    `id`                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`            BIGINT UNSIGNED NOT NULL,
    `session_id`         VARCHAR(64)  NOT NULL DEFAULT '',
    `ts`                 DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `peak_ang_vel`       FLOAT        NOT NULL DEFAULT 0 COMMENT '峰值角速度 °/s',
    `peak_ang_acc`       FLOAT        NOT NULL DEFAULT 0 COMMENT '峰值角加速度 °/s²',
    `avg_yaw`            FLOAT        NOT NULL DEFAULT 0 COMMENT '由 q0 补算的平均 yaw（近似）',
    `tremor_energy`      FLOAT        NOT NULL DEFAULT 0 COMMENT '高频微颤二阶差分 RMS',
    `cycles`             INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '累计屈伸往复周期数',
    `deviation_combo_ms` BIGINT       NOT NULL DEFAULT 0 COMMENT '屈曲+侧偏复合暴露 ms',
    `max_static_ms`      INT          NOT NULL DEFAULT 0 COMMENT '最长不良姿态持续 ms',
    `rest_ms`            BIGINT       NOT NULL DEFAULT 0 COMMENT '低负荷间歇 ms',
    `data_quality`       TINYINT UNSIGNED NOT NULL DEFAULT 100 COMMENT '0~100 数据质量分',
    `side`               VARCHAR(8)   NOT NULL DEFAULT 'Right' COMMENT '佩戴侧别 Left/Right',
    PRIMARY KEY (`id`),
    KEY `idx_motion_user_ts` (`user_id`, `ts`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='动作衍生特征（可解释风险与 AI 建议的数据底座）';

-- 固件上行事件（ABCF [12..14]）：振动/热敷/校准/NTC/I2C/理疗会话闭环记录。
CREATE TABLE IF NOT EXISTS `device_event` (
    `id`           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `user_id`      BIGINT UNSIGNED NOT NULL,
    `session_id`   VARCHAR(64)  NOT NULL DEFAULT '',
    `event_code`   TINYINT UNSIGNED NOT NULL COMMENT '1姿势振动 2热敷变化 3校准 4NTC缺失 5I2C失败 6理疗会话 7手动振动 8低电量',
    `battery_pct`  TINYINT UNSIGNED NOT NULL DEFAULT 255 COMMENT '255=未知',
    `i2c_failures` TINYINT UNSIGNED NOT NULL DEFAULT 0,
    `joint_deg`    FLOAT        NOT NULL DEFAULT 0,
    `ts`           DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_device_event_user_ts` (`user_id`, `ts`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='腕带设备事件上行记录';
