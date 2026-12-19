package com.hospital.registration.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hospital.registration.entity.DoctorSchedule;
import com.hospital.registration.mapper.DoctorScheduleMapper;
import com.hospital.registration.service.DoctorScheduleService;
import org.springframework.stereotype.Service;

/**
 * 医生排班 / 号源服务实现（E12）
 */
@Service
public class DoctorScheduleServiceImpl extends ServiceImpl<DoctorScheduleMapper, DoctorSchedule> implements DoctorScheduleService {
}
