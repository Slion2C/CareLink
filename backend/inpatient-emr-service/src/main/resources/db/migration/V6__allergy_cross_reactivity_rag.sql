-- 过敏交叉反应知识库（RAG）：医嘱安全审查检索依据
INSERT INTO rag_knowledge_doc (id, doc_code, doc_title, source_type, version, abstract_text, icd_codes_json, risk_tags_json, authority_score, owner_dept, status) VALUES
(900001, 'ALLERGY-BETA-LACTAM', '青霉素与头孢菌素交叉过敏', 'DRUG_KB', '1', '青霉素过敏患者使用头孢菌素（头孢曲松、头孢呋辛、头孢他啶等）存在交叉过敏风险，严重过敏史禁用，轻度需皮试并密切观察。碳青霉烯类（美罗培南）交叉率低但仍需评估。', '[]', '["青霉素","头孢","过敏","交叉"]', 0.950, '药学部', 'ACTIVE'),
(900002, 'ALLERGY-SULFA', '磺胺类药物过敏交叉', 'DRUG_KB', '1', '磺胺过敏患者禁用复方新诺明、磺胺嘧啶；呋塞米、氢氯噻嗪、塞来昔布含磺胺结构，需谨慎评估交叉反应。', '[]', '["磺胺","过敏","交叉"]', 0.920, '药学部', 'ACTIVE'),
(900003, 'ALLERGY-NSAID', '非甾体抗炎药交叉过敏', 'DRUG_KB', '1', '阿司匹林过敏患者使用布洛芬、双氯芬酸、塞来昔布等非甾体抗炎药可交叉诱发哮喘或荨麻疹，需避免同类药物。', '[]', '["阿司匹林","布洛芬","过敏","交叉"]', 0.920, '药学部', 'ACTIVE'),
(900004, 'ALLERGY-ACEI', 'ACE抑制剂与血管性水肿', 'DRUG_KB', '1', '卡托普利、依那普利等ACE抑制剂可致血管性水肿，有该病史者禁用同类，ARB类（缬沙坦）需谨慎。', '[]', '["卡托普利","依那普利","过敏","水肿"]', 0.900, '药学部', 'ACTIVE'),
(900005, 'ALLERGY-CONTRAST', '碘造影剂过敏与含碘药物', 'DRUG_KB', '1', '碘造影剂过敏患者增强CT/MRI造影需预处理或替代检查；胺碘酮含碘，过敏史者评估后使用。', '[]', '["碘","造影剂","过敏"]', 0.900, '药学部', 'ACTIVE')
ON DUPLICATE KEY UPDATE abstract_text = VALUES(abstract_text), status = 'ACTIVE';
