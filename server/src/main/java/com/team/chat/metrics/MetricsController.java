package com.team.chat.metrics;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Serves the /metrics dashboard HTML page, the /api/metrics JSON snapshot endpoint,
 * and /api/join (the laptop's Wi-Fi addresses, shown as a QR code for phones to join).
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

    // Phase 9: the URLs phones on the same Wi-Fi/hotspot can open (private IPv4 addresses of this laptop)
    @GetMapping("/api/join")
    @ResponseBody
    public Map<String, Object> joinInfo(HttpServletRequest request) {
        int port = request.getLocalPort();
        List<String> urls = new ArrayList<>();
        try {
            for (NetworkInterface nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nic.getInetAddresses())) {
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress()) {
                        urls.add("http://" + addr.getHostAddress() + ":" + port + "/");
                    }
                }
            }
        } catch (Exception ignored) {
            // no network interfaces readable: the page falls back to its own address
        }
        return Map.of("urls", urls);
    }
}
