package com.hospital.registration.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hospital.registration.entity.RegistrationWaitlist;
import com.hospital.registration.mapper.RegistrationWaitlistMapper;
import com.hospital.registration.service.RegistrationWaitlistService;
import org.springframework.stereotype.Service;

/**
 * 候补 / 加号申请服务实现（E14）
 */
@Service
public class RegistrationWaitlistServiceImpl extends ServiceImpl<RegistrationWaitlistMapper, RegistrationWaitlist> implements RegistrationWaitlistService {
}
