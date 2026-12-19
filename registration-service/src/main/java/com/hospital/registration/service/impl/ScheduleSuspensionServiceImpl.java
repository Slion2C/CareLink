package com.hospital.registration.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hospital.registration.entity.ScheduleSuspension;
import com.hospital.registration.mapper.ScheduleSuspensionMapper;
import com.hospital.registration.service.ScheduleSuspensionService;
import org.springframework.stereotype.Service;

/**
 * 停诊记录服务实现（E15）
 */
@Service
public class ScheduleSuspensionServiceImpl extends ServiceImpl<ScheduleSuspensionMapper, ScheduleSuspension> implements ScheduleSuspensionService {
}
