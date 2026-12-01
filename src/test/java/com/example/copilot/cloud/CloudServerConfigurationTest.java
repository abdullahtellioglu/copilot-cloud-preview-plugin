package com.example.copilot.cloud;

import java.util.Map;
import java.util.Properties;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CloudServerConfigurationTest {
    @Test
    void localEnvironmentUsesLocalhost() {
        assertEquals("http://localhost:8000", CloudServerConfiguration.serverUrl(new Properties(), Map.of("ENVIRONMENT", "local")));
        assertEquals("http://localhost:8000", CloudServerConfiguration.serverUrl(new Properties(), Map.of("ENVIRONMENT", " LOCAL ")));
    }

    @Test
    void otherAndUnsetEnvironmentsUsePublicServer() {
        for (var environment : java.util.List.of(Map.<String, String>of(), Map.of("ENVIRONMENT", "prod"),
                Map.of("ENVIRONMENT", "staging"), Map.of("ENVIRONMENT", ""))) {
            assertEquals("https://www.vaadinpreview-feature.win", CloudServerConfiguration.serverUrl(new Properties(), environment));
        }
    }

    @Test
    void jvmEnvironmentTakesPrecedenceOverEnvironmentVariable() {
        Properties properties = new Properties();
        properties.setProperty("environment", "local");
        assertEquals("http://localhost:8000", CloudServerConfiguration.serverUrl(properties, Map.of("ENVIRONMENT", "prod")));
    }

    @Test
    void explicitServerOverridesRemainAvailable() {
        Properties properties = new Properties();
        var environment = Map.of("ENVIRONMENT", "local", "COPILOT_CLOUD_SERVER_URL", "http://localhost:8001");
        assertEquals("http://localhost:8001", CloudServerConfiguration.serverUrl(properties, environment));
        properties.setProperty("copilot.cloud.server-url", "http://localhost:8002");
        assertEquals("http://localhost:8002", CloudServerConfiguration.serverUrl(properties, environment));
        properties.setProperty("copilot.cloud.server-url", " ");
        assertEquals("http://localhost:8001", CloudServerConfiguration.serverUrl(properties, environment));
    }
}
