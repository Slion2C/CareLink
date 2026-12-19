package com.hospital.registration.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hospital.registration.entity.ScheduleRule;
import com.hospital.registration.mapper.ScheduleRuleMapper;
import com.hospital.registration.service.ScheduleRuleService;
import org.springframework.stereotype.Service;

/**
 * 排班规则服务实现（E11）
 */
@Service
public class ScheduleRuleServiceImpl extends ServiceImpl<ScheduleRuleMapper, ScheduleRule> implements ScheduleRuleService {
}
