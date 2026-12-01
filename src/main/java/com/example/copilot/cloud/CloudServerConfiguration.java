package com.example.copilot.cloud;

import java.util.Map;
import java.util.Properties;

final class CloudServerConfiguration {
    static String serverUrl(Properties properties, Map<String, String> environment) {
        String override = firstNonBlank(properties.getProperty("copilot.cloud.server-url"),
                environment.get("COPILOT_CLOUD_SERVER_URL"));
        if (override != null) return override;
        String selectedEnvironment = firstNonBlank(properties.getProperty("environment"), environment.get("ENVIRONMENT"));
        return "local".equalsIgnoreCase(selectedEnvironment)
                ? "http://localhost:8000" : "http://www.vaadinpreview-feature.win";
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) return first.trim();
        return second == null || second.isBlank() ? null : second.trim();
    }
}
