-- 门诊叫号医生-日锁行：callNext/callPatient/restoreSkipped 临界区跨实例互斥
-- （SELECT ... FOR UPDATE 于 (doctor_id, visit_date) 行），保同医生至多一个
-- IN_PROGRESS、过号恢复 queueNo 不撞号。写法兼容 H2（MySQL 模式）与 MySQL 8。
CREATE TABLE IF NOT EXISTS outpatient_doctor_day_lock (
  doctor_id VARCHAR(64) NOT NULL,
  visit_date DATE NOT NULL,
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (doctor_id, visit_date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
