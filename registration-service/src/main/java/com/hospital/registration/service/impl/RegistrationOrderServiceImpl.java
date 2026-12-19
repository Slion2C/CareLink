package com.hospital.registration.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hospital.registration.entity.RegistrationOrder;
import com.hospital.registration.mapper.RegistrationOrderMapper;
import com.hospital.registration.service.RegistrationOrderService;
import org.springframework.stereotype.Service;

/**
 * 预约挂号单服务实现（E13）
 */
@Service
public class RegistrationOrderServiceImpl extends ServiceImpl<RegistrationOrderMapper, RegistrationOrder> implements RegistrationOrderService {
}
