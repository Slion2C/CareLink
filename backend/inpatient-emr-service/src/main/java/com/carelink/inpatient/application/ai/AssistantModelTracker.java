package com.carelink.inpatient.application.ai;

import org.springframework.stereotype.Component;

/**
 * 本轮对话实际参与的模型标识（工具选择/结构化组织回答的响应 modelVersion）。
 * 工具处理函数签名不携带该信息，故以 ThreadLocal 在单次 chat 调用内传递，
 * chat 入口清除、出口读出并清除；无真实模型参与时保持规则降级标识。
 */
@Component
class AssistantModelTracker {

    private final ThreadLocal<String> currentModelName = new ThreadLocal<>();

    void noteModelUsed(String modelVersion) {
        if (!AiModelNames.isDegraded(modelVersion)) {
            currentModelName.set(AiModelNames.normalize(modelVersion));
        }
    }

    void clear() {
        currentModelName.remove();
    }

    String currentOrRule() {
        String modelName = currentModelName.get();
        return modelName == null ? AiModelNames.RULE : modelName;
    }
}
