package com.carelink.inpatient.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

@Data
@EqualsAndHashCode(callSuper = true)
@TableName("bed")
public class BedEntity extends AuditedEntity {

    private Long wardId;
    private Long roomId;
    private String bedNo;

    /** 床号自然序排序键（V17，NaturalOrder.sortKey 维护），住院列表 DB 分页排序用。 */
    private String bedNoSortKey;
    private String bedType;
    private String status;

    @TableField("is_added_bed")
    private Integer addedBed;

    private Long currentEncounterId;
    private LocalDateTime cleaningUntil;
    private String remark;

    @TableField("is_locked")
    private Integer locked;

    private String lockReason;
    private LocalDateTime archivedAt;
}
