package com.waffles.harbor.docker;

import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Component
public class ComposeRunner {

    public static final String OVERRIDE_FILE = "harbor.override.yaml";

    public List<String> executeComposeCommand(
            List<String> commands,
            Path directory
    ) throws IOException, InterruptedException {

        ProcessBuilder builder = new ProcessBuilder(commands);
        builder.directory(directory.toFile());
        builder.redirectErrorStream(true);

        Process process = builder.start();

        List<String> output;

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream()))) {

            output = reader.lines().toList();
        }

        int exitCode = process.waitFor();

        if (exitCode != 0) {
            throw new IOException(
                    "Compose command failed with exit code "
                            + exitCode + ":\n"
                            + String.join("\n", output)
            );
        }

        return output;
    }

    public void composeFileValidator(Path directory, String projectName)
            throws IOException, InterruptedException {

        List<String> command = List.of(
                "docker", "compose",
                "-p", projectName,
                "config"
        );

        executeComposeCommand(command, directory);
    }

    public void generateOverrideYaml(
            String serviceName,
            int port,
            UUID deploymentId,
            String networkName,
            String domainName,
            Path directory
    ) {
        String routerName = "harbor-" + deploymentId.toString().substring(0, 8);
        String proxyNetwork = "harbor-proxy";

        List<String> labels = List.of(
                "traefik.enable=true",
                "traefik.http.routers." + routerName + ".entrypoints=web",
                "traefik.http.routers." + routerName
                        + ".rule=Host(`" + routerName + "." + domainName + "`)",
                "traefik.http.services." + routerName
                        + ".loadbalancer.server.port=" + port,
                "traefik.docker.network=" + networkName
        );

        Map<String, Object> serviceConfig = new LinkedHashMap<>();
        serviceConfig.put("labels", labels);
        // Keep the service on the project's default network so it can still
        // reach its sibling services, and add the Harbor deployment network
        // Traefik is attached to. Compose merges this with any networks the
        // service already declares.
        serviceConfig.put("networks", List.of("default", proxyNetwork));

        Map<String, Object> services = new LinkedHashMap<>();
        services.put(serviceName, serviceConfig);

        Map<String, Object> networkConfig = new LinkedHashMap<>();
        networkConfig.put("external", true);
        networkConfig.put("name", networkName);

        Map<String, Object> networks = new LinkedHashMap<>();
        networks.put(proxyNetwork, networkConfig);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("services", services);
        root.put("networks", networks);

        YAMLMapper yamlMapper = YAMLMapper.builder()
                .disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                .build();

        try {
            Files.createDirectories(directory);

            Path overrideFile = directory.resolve(OVERRIDE_FILE);
            yamlMapper.writeValue(overrideFile.toFile(), root);

        } catch (IOException e) {
            throw new RuntimeException("Failed to generate Harbor Compose override", e);
        }
    }

}
