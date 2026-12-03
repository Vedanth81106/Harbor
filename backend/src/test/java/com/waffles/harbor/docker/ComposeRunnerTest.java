package com.waffles.harbor.docker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComposeRunnerTest {

    @TempDir
    private Path directory;

    @Test
    void shouldGenerateTraefikOverrideAndKeepDefaultNetwork() throws Exception {
        ComposeRunner composeRunner = new ComposeRunner();
        UUID deploymentId = UUID.fromString("12345678-0000-0000-0000-000000000000");

        composeRunner.generateOverrideYaml(
                "web",
                8080,
                deploymentId,
                "net-12345678",
                "example.test",
                directory
        );

        Path overrideFile = directory.resolve(ComposeRunner.OVERRIDE_FILE);
        assertTrue(Files.isRegularFile(overrideFile));

        JsonNode root = new YAMLMapper().readTree(overrideFile.toFile());
        JsonNode service = root.path("services").path("web");

        assertTrue(service.path("labels").toString()
                .contains("Host(`harbor-12345678.example.test`)"));
        assertTrue(service.path("labels").toString()
                .contains("loadbalancer.server.port=8080"));
        assertTrue(service.path("networks").toString().contains("default"));
        assertTrue(service.path("networks").toString().contains("harbor-proxy"));

        JsonNode deploymentNetwork = root.path("networks").path("harbor-proxy");
        assertEquals("net-12345678", deploymentNetwork.path("name").asText());
        assertTrue(deploymentNetwork.path("external").asBoolean());
    }
}
