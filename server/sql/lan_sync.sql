-- 安卓局域网同步（LanClient / DeviceReporter）落库表。
-- 由 DB.initSchema 自动执行；IF NOT EXISTS 可重复运行。

CREATE TABLE IF NOT EXISTS `device_session` (
    `id`          VARCHAR(64)  NOT NULL COMMENT 'App 生成的 client_id，幂等键',
    `user_id`     BIGINT UNSIGNED NOT NULL,
    `started_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_device_session_user` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='腕带数据上报会话';

CREATE TABLE IF NOT EXISTS `device_record` (
    `id`          VARCHAR(64)  NOT NULL COMMENT 'App 端 UUID，INSERT IGNORE 保证重传幂等',
    `user_id`     BIGINT UNSIGNED NOT NULL,
    `session_id`  VARCHAR(64)  NOT NULL DEFAULT '',
    `ts`          DOUBLE       NOT NULL COMMENT 'Unix 秒（带小数）',
    `hand`        VARCHAR(8)   NOT NULL DEFAULT 'Right',
    `angle`       FLOAT        NOT NULL DEFAULT 0 COMMENT '当前关节角，度',
    `risk`        VARCHAR(16)  NOT NULL DEFAULT 'LOW',
    `source`      VARCHAR(16)  NOT NULL DEFAULT 'ble',
    `created_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_device_record_user_ts` (`user_id`, `ts`),
    KEY `idx_device_record_session` (`session_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='腕带 1Hz 抽样记录';

CREATE TABLE IF NOT EXISTS `device_alert` (
    `id`          VARCHAR(64)  NOT NULL COMMENT 'client_id 幂等键',
    `user_id`     BIGINT UNSIGNED NOT NULL,
    `session_id`  VARCHAR(64)  NOT NULL DEFAULT '',
    `tier`        VARCHAR(32)  NOT NULL DEFAULT '',
    `message`     VARCHAR(512) NOT NULL DEFAULT '',
    `ts`          DOUBLE       NOT NULL DEFAULT 0,
    `created_at`  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_device_alert_user_ts` (`user_id`, `ts`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='腕带风险告警';
