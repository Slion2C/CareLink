package com.carelink.inpatient.infrastructure.integration;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;

/**
 * 入站请求出站总预算：请求开始即计时，本请求内全部出站调用共享截止时间。
 * 默认 90s（单次 AI 调用上限 60s + 工具/缴费等串行调用余量），
 * 可经 carelink.integration.request-budget-ms 调整；<=0 关闭。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class OutboundBudgetFilter extends OncePerRequestFilter {

    private final long budgetMs;

    public OutboundBudgetFilter(
            @Value("${carelink.integration.request-budget-ms:90000}") long budgetMs) {
        this.budgetMs = budgetMs;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        if (budgetMs <= 0) {
            filterChain.doFilter(request, response);
            return;
        }
        try (OutboundCallBudget.Scope ignored = OutboundCallBudget.begin(Duration.ofMillis(budgetMs))) {
            filterChain.doFilter(request, response);
        }
    }
}
