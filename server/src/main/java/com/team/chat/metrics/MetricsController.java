package com.team.chat.metrics;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Map;

/**
 * Serves the /metrics dashboard HTML page and the /api/metrics JSON snapshot endpoint.
 */
@Controller
public class MetricsController {

    private final MetricsService metricsService;

    public MetricsController(MetricsService metricsService) {
        this.metricsService = metricsService;
    }

    @GetMapping("/metrics")
    public String metricsPage() {
        return "forward:/metrics.html";
    }

    @GetMapping("/api/metrics")
    @ResponseBody
    public Map<String, Object> metricsApi() {
        return metricsService.snapshot();
    }
}
