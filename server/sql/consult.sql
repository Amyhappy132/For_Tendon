-- ============================================================================
-- TendonAI 医患咨询表（在 backend_auth.sql 之后执行）
-- MySQL 8.0+ / InnoDB / utf8mb4
--
-- 与 tendonai_schema.sql 里的 consult_message 区别：
--   consult_message      —— App 本地 AI 问诊的留痕（user + session_id + sender_role）
--   consult_thread       —— 患者与某位医生之间的一条会话线（一对一）
--   consult_thread_message —— 这条会话线里的真实消息，分 PATIENT / DOCTOR 两侧
-- 两者不混用：AI 问答不落到医生收件箱，医生只看到患者主动提的问题。
-- ============================================================================

SET NAMES utf8mb4;

-- 医生资料（挂 admin_user.id）：科室、职称、擅长方向，App 选医生时展示
CREATE TABLE IF NOT EXISTS `doctor_profile` (
    `admin_id`       BIGINT UNSIGNED NOT NULL,
    `department`     VARCHAR(64)  DEFAULT NULL COMMENT '科室，如 康复医学科',
    `title`          VARCHAR(64)  DEFAULT NULL COMMENT '职称，如 主治医师',
    `specialty`      VARCHAR(128) DEFAULT NULL COMMENT '擅长方向',
    `accept_consult` TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '1=接受在线咨询 0=暂停接诊',
    `intro`          VARCHAR(255) DEFAULT NULL COMMENT '一句话简介',
    `created_at`     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`admin_id`),
    CONSTRAINT `fk_doctor_profile_admin` FOREIGN KEY (`admin_id`) REFERENCES `admin_user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='医生资料（科室/职称/擅长方向）';

-- 患者 ↔ 医生 的会话线：同一对组合只有一条，重复提问接在原来的线上
CREATE TABLE IF NOT EXISTS `consult_thread` (
    `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `patient_id`      BIGINT UNSIGNED NOT NULL COMMENT 'app_user.id',
    `doctor_id`       BIGINT UNSIGNED NOT NULL COMMENT 'admin_user.id',
    `status`          VARCHAR(16) NOT NULL DEFAULT 'OPEN' COMMENT 'OPEN=进行中 CLOSED=已结束',
    `last_message`    VARCHAR(200) DEFAULT NULL COMMENT '最后一条消息摘要，列表页直接展示',
    `last_message_at` DATETIME(3) DEFAULT NULL,
    `patient_unread`  INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '患者未读条数',
    `doctor_unread`   INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '医生未读条数',
    `created_at`      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`      DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_patient_doctor` (`patient_id`, `doctor_id`),
    KEY `idx_doctor_inbox` (`doctor_id`, `status`, `last_message_at` DESC),
    KEY `idx_patient_list` (`patient_id`, `last_message_at` DESC),
    CONSTRAINT `fk_thread_patient` FOREIGN KEY (`patient_id`) REFERENCES `app_user` (`id`) ON DELETE CASCADE,
    CONSTRAINT `fk_thread_doctor`  FOREIGN KEY (`doctor_id`)  REFERENCES `admin_user` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='患者与医生的咨询会话线（一对一）';

-- 会话线里的消息：id 单调递增，客户端用 sinceId 做增量拉取
CREATE TABLE IF NOT EXISTS `consult_thread_message` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
    `thread_id`   BIGINT UNSIGNED NOT NULL,
    `sender_type` VARCHAR(8) NOT NULL COMMENT 'PATIENT / DOCTOR',
    `sender_id`   BIGINT UNSIGNED NOT NULL COMMENT '患者取 app_user.id，医生取 admin_user.id',
    `body`        TEXT NOT NULL,
    `created_at`  DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    KEY `idx_thread_msg` (`thread_id`, `id`),
    CONSTRAINT `fk_msg_thread` FOREIGN KEY (`thread_id`) REFERENCES `consult_thread` (`id`) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='医患会话消息';
