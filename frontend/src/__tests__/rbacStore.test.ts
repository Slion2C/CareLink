import { describe, it, expect, beforeEach } from 'vitest';
import { setActivePinia, createPinia } from 'pinia';
import { useAuthStore } from '../stores/auth';
import { ROLE_CODES } from '../types/api';

/**
 * AGY 前端 RBAC 契约红灯测试（严禁 Grok 删改断言）：
 * 验证 10 角色独立拆分（原 7 角色 + DOCTOR/EXAM_DOCTOR/PHARMACIST），
 * 确保 ADMIN 与新角色不可冒充临床签字权限，CHIEF 拥有超上限加床二次审批权。
 */
describe('Auth Store 10-Role RBAC Contract', () => {
  beforeEach(() => {
    setActivePinia(createPinia());
  });

  it('defines all 10 independent RBAC roles', () => {
    expect(ROLE_CODES).toEqual([
      'RESIDENT',
      'ATTENDING',
      'CHIEF',
      'DOCTOR',
      'EXAM_DOCTOR',
      'PHARMACIST',
      'NURSE',
      'HEAD_NURSE',
      'QC_OFFICER',
      'ADMIN'
    ]);
  });

  it('enforces clinical sign and overflow temporary bed boundaries', () => {
    const store = useAuthStore();

    store.setSession({ userId: '1001', username: 'admin1', roles: ['ADMIN'], token: 'tok-admin' });
    expect(store.canSignEmr).toBe(false);
    expect(store.canApproveOverflowTemporaryBed).toBe(false);
    expect(store.canManageConfig).toBe(true);

    store.setSession({ userId: '1002', username: 'attending1', roles: ['ATTENDING'], token: 'tok-att' });
    expect(store.canSignEmr).toBe(true);
    expect(store.canApproveOverflowTemporaryBed).toBe(false);

    store.setSession({ userId: '1003', username: 'chief1', roles: ['CHIEF'], token: 'tok-chief' });
    expect(store.canSignEmr).toBe(true);
    expect(store.canApproveOverflowTemporaryBed).toBe(true);

    // 新角色不放宽住院签名：DOCTOR/EXAM_DOCTOR/PHARMACIST 均无签字与加床审批权
    for (const role of ['DOCTOR', 'EXAM_DOCTOR', 'PHARMACIST'] as const) {
      store.setSession({ userId: '1004', username: role, roles: [role], token: 'tok-' + role });
      expect(store.canSignEmr).toBe(false);
      expect(store.canApproveOverflowTemporaryBed).toBe(false);
      expect(store.canManageConfig).toBe(false);
    }
  });
});
