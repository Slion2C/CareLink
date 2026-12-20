package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("nurse_workload_daily")
public class NurseWorkloadDailyEntity extends AuditedEntity {

    private Long wardId;
    private Long nurseId;
    private LocalDate statDate;
    private String shiftCode;
    private Integer taskTotal;
    private Integer taskCompleted;
    private Integer taskSkipped;
    private Integer taskPending;
    private BigDecimal workloadPoints;
    private LocalDateTime generatedAt;
}
