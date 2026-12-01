package com.example.copilot.cloud;

import com.vaadin.flow.component.dependency.JavaScript;
import com.vaadin.flow.server.ServiceInitEvent;
import com.vaadin.flow.server.VaadinServiceInitListener;
import com.vaadin.flow.shared.ui.LoadMode;

public final class CloudPreviewServiceInitListener implements VaadinServiceInitListener {
    @Override
    public void serviceInit(ServiceInitEvent event) {
        if (!event.getSource().getDeploymentConfiguration().isProductionMode()) {
            event.getSource().addUIInitListener(ui -> {
                // Use the controls already loaded by Copilot; do not add application
                // components or trigger frontend dependency updates when a UI starts.
                ui.getUI().getPage().addJavaScript(
                        scriptUrl(), LoadMode.EAGER, JavaScript.Type.MODULE);
            });
        }
    }

    static String scriptUrl() {
        try (var input = CloudPreviewServiceInitListener.class.getResourceAsStream(
                "/META-INF/resources/copilot-cloud/cloud-plugin.js")) {
            if (input == null) throw new IllegalStateException("Cloud preview browser module is missing");
            String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(input.readAllBytes())).substring(0, 12);
            String url = "context://copilot-cloud/cloud-plugin.js?v=" + hash;
            org.slf4j.LoggerFactory.getLogger(CloudPreviewServiceInitListener.class).info("Loading cloud preview module {}", url);
            return url;
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException error) {
            throw new IllegalStateException("Cannot fingerprint the cloud preview browser module", error);
        }
    }
}
