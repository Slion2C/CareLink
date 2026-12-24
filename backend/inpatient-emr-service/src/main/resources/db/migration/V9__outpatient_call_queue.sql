-- 门诊叫号本地队列持久化：joint 模式签到/叫号/过号进度落库，重启恢复、多实例共享
CREATE TABLE IF NOT EXISTS outpatient_call_queue (
  registration_id VARCHAR(64) NOT NULL,
  patient_id VARCHAR(64),
  doctor_id VARCHAR(64) NOT NULL,
  department_id VARCHAR(64),
  visit_date DATE NOT NULL,
  queue_no INT,
  status VARCHAR(32) NOT NULL,
  checked_in_at DATETIME(3),
  called_at DATETIME(3),
  called_by VARCHAR(64),
  call_count INT NOT NULL DEFAULT 0,
  skip_reason VARCHAR(255),
  check_in_synced TINYINT NOT NULL DEFAULT 0,
  complete_synced TINYINT NOT NULL DEFAULT 0,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (registration_id),
  KEY idx_outpatient_call_queue_doctor_date (doctor_id, visit_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
