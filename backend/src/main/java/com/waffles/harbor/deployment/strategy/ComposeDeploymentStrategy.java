package com.waffles.harbor.deployment.strategy;

import com.waffles.harbor.compose.ComposeFileDetector;
import com.waffles.harbor.deployment.Deployment;
import com.waffles.harbor.deployment.enums.DeploymentType;
import com.waffles.harbor.deployment.enums.ResourceType;
import com.waffles.harbor.docker.ComposeRunner;
import com.waffles.harbor.docker.DockerService;
import com.waffles.harbor.exception.DeploymentStateException;
import com.waffles.harbor.git.GitCommit;
import com.waffles.harbor.git.GitService;
import com.waffles.harbor.project.Project;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
@RequiredArgsConstructor
public class ComposeDeploymentStrategy implements DeploymentStrategy {

    private final DockerService dockerService;
    private final GitService gitService;
    private final ComposeRunner composeRunner;
    private final ComposeFileDetector composeFileDetector;

    @Value("${configuration-path}")
    private String path;

    @Value("${domain-name}")
    private String domainName;

    @Override
    public DeploymentType getType() {
        return DeploymentType.COMPOSE;
    }

    @Override
    public DeploymentResult prepare(Deployment deployment, Path directory) throws Exception {
        String projectName = createProjectName(deployment);
        String publicService = deployment.getPublicService();
        Integer publicPort = deployment.getPublicPort();

        if (publicService == null || publicService.isBlank() || publicPort == null) {
            throw new DeploymentStateException(
                    "Compose deployments require publicService and publicPort"
            );
        }

        Path composeFile = composeFileDetector.detectComposeFiles(directory.toString())
                .orElseThrow(() -> new DeploymentStateException(
                        "No compose file found in deployment directory"
                ));

        composeRunner.composeFileValidator(directory, projectName);

        List<String> services = composeRunner.executeComposeCommand(
                composeCommand(projectName, composeFile, null, List.of("config", "--services")),
                directory
        );

        if (!services.contains(publicService)) {
            throw new DeploymentStateException(
                    "Compose service '" + publicService + "' was not found"
            );
        }

        String networkId = null;
        String networkName = dockerService.getDeploymentNetworkName(deployment.getDeploymentId());
        Path overrideFile = directory.resolve(ComposeRunner.OVERRIDE_FILE);

        try {
            GitCommit latestCommit = gitService.getLatestCommit(directory.toString());

            networkId = dockerService.createNetwork(deployment.getDeploymentId());
            composeRunner.generateOverrideYaml(
                    publicService,
                    publicPort,
                    deployment.getDeploymentId(),
                    networkName,
                    domainName,
                    directory
            );

            composeRunner.executeComposeCommand(
                    composeCommand(
                            projectName,
                            composeFile,
                            overrideFile,
                            List.of("up", "--no-start", "--build")
                    ),
                    directory
            );

            List<DeploymentResult.Result> resources =
                    getDeploymentResources(projectName, directory, composeFile, overrideFile);
            ensureNetworkResource(resources, networkId, networkName);

            return new DeploymentResult(latestCommit.getHash(), resources);

        } catch (Exception e) {
            try {
                composeRunner.executeComposeCommand(
                        composeCommand(
                                projectName,
                                composeFile,
                                overrideFile,
                                List.of("down", "--remove-orphans")
                        ),
                        directory
                );
            } catch (Exception cleanupException) {
                e.addSuppressed(cleanupException);
            }

            if (networkId != null) {
                try {
                    dockerService.disconnectTraefikFromNetwork(networkName);
                } catch (RuntimeException cleanupException) {
                    e.addSuppressed(cleanupException);
                }

                try {
                    dockerService.removeNetworkIfPresent(networkName);
                } catch (RuntimeException cleanupException) {
                    e.addSuppressed(cleanupException);
                }
            }

            throw e;
        }
    }

    private List<DeploymentResult.Result> getDeploymentResources(
            String projectName,
            Path directory,
            Path composeFile,
            Path overrideFile
    ) throws IOException, InterruptedException {
        List<String> containerIds = composeRunner.executeComposeCommand(
                composeCommand(projectName, composeFile, overrideFile, List.of("ps", "-a", "-q")),
                directory
        );

        if (containerIds.isEmpty()) {
            throw new DeploymentStateException(
                    "No containers were created for Compose project: " + projectName
            );
        }

        Map<String, DockerService.ContainerMetadata> map =
                dockerService.getContainerMetadata(containerIds);
        List<DockerService.ImageMetadata> images =
                dockerService.getImageMetadata(containerIds);
        List<DockerService.NetworkMetadata> networks =
                dockerService.getNetworkMetadata(containerIds);

        List<DeploymentResult.Result> resources = new ArrayList<>();

        for (String containerId : map.keySet()) {
            resources.add(new DeploymentResult.Result(
                    ResourceType.CONTAINER,
                    containerId,
                    map.get(containerId).containerName(),
                    map.get(containerId).serviceName()
            ));
        }

        for (DockerService.ImageMetadata image : images) {
            resources.add(new DeploymentResult.Result(
                    ResourceType.IMAGE,
                    image.imageId(),
                    image.imageName(),
                    image.imageServiceName()
            ));
        }

        for (DockerService.NetworkMetadata network : networks) {
            resources.add(new DeploymentResult.Result(
                    ResourceType.NETWORK,
                    network.networkId(),
                    network.networkName(),
                    null
            ));
        }

        return resources;
    }

    private void ensureNetworkResource(
            List<DeploymentResult.Result> resources,
            String networkId,
            String networkName
    ) {
        boolean present = resources.stream().anyMatch(resource ->
                resource.type() == ResourceType.NETWORK
                        && (networkId.equals(resource.externalId())
                        || networkName.equals(resource.resourceName()))
        );

        if (!present) {
            resources.add(new DeploymentResult.Result(
                    ResourceType.NETWORK,
                    networkId,
                    networkName,
                    null
            ));
        }
    }

    @Override
    public void activate(Deployment deployment) {
        Path directory = getDeploymentDirectory(deployment);
        Path composeFile = findComposeFile(directory);
        Path overrideFile = directory.resolve(ComposeRunner.OVERRIDE_FILE);
        String networkName = dockerService.getDeploymentNetworkName(deployment.getDeploymentId());

        dockerService.connectTraefikToNetwork(networkName);

        runCompose(
                createProjectName(deployment),
                composeFile,
                overrideFile,
                List.of("start"),
                directory
        );
    }

    @Override
    public void teardown(Deployment deployment) {
        Path directory = getDeploymentDirectory(deployment);
        String networkName = dockerService.getDeploymentNetworkName(deployment.getDeploymentId());
        Path composeFile = composeFileDetector.detectComposeFiles(directory.toString())
                .orElse(null);
        Path overrideFile = directory.resolve(ComposeRunner.OVERRIDE_FILE);

        RuntimeException failure = null;

        if (composeFile != null && Files.isDirectory(directory)) {
            try {
                runCompose(
                        createProjectName(deployment),
                        composeFile,
                        overrideFile,
                        List.of("down", "--remove-orphans"),
                        directory
                );
            } catch (RuntimeException e) {
                failure = e;
            }
        }

        try {
            dockerService.disconnectTraefikFromNetwork(networkName);
        } catch (RuntimeException e) {
            failure = addFailure(failure, e);
        }

        try {
            dockerService.removeNetworkIfPresent(networkName);
        } catch (RuntimeException e) {
            failure = addFailure(failure, e);
        }

        if (failure != null) {
            throw failure;
        }
    }

    @Override
    public void recover(Deployment deployment) {
        Path directory = getDeploymentDirectory(deployment);
        Path composeFile = findComposeFile(directory);
        Path overrideFile = directory.resolve(ComposeRunner.OVERRIDE_FILE);
        String networkName = dockerService.getDeploymentNetworkName(deployment.getDeploymentId());

        dockerService.connectTraefikToNetwork(networkName);

        runCompose(
                createProjectName(deployment),
                composeFile,
                overrideFile,
                List.of("start"),
                directory
        );
    }

    private void runCompose(
            String projectName,
            Path composeFile,
            Path overrideFile,
            List<String> action,
            Path directory
    ) {
        try {
            composeRunner.executeComposeCommand(
                    composeCommand(projectName, composeFile, overrideFile, action),
                    directory
            );
        } catch (IOException e) {
            throw new RuntimeException("Compose command failed: " + action, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Compose command was interrupted: " + action, e);
        }
    }

    private List<String> composeCommand(
            String projectName,
            Path composeFile,
            Path overrideFile,
            List<String> action
    ) {
        List<String> command = new ArrayList<>();
        command.add("docker");
        command.add("compose");
        command.add("-f");
        command.add(composeFile.toString());

        if (overrideFile != null && Files.exists(overrideFile)) {
            command.add("-f");
            command.add(overrideFile.toString());
        }

        command.add("-p");
        command.add(projectName);
        command.addAll(action);

        return command;
    }

    private Path findComposeFile(Path directory) {
        return composeFileDetector.detectComposeFiles(directory.toString())
                .orElseThrow(() -> new DeploymentStateException(
                        "No compose file found in deployment directory"
                ));
    }

    private RuntimeException addFailure(RuntimeException existing, RuntimeException current) {
        if (existing == null) {
            return current;
        }

        existing.addSuppressed(current);
        return existing;
    }

    private String createProjectName(Deployment deployment) {
        // Docker Compose only accepts lowercase alphanumeric project names
        // (plus '-' and '_'), while Harbor project names are free-form.
        String projectName = deployment.getProject().getProjectName();
        String sanitized = projectName == null
                ? ""
                : projectName.toLowerCase(Locale.ROOT)
                        .replaceAll("[^a-z0-9_-]", "-")
                        .replaceAll("^[^a-z0-9]+", "");

        if (sanitized.isEmpty()) {
            sanitized = "harbor";
        }

        return sanitized + deployment.getDeploymentId().toString().substring(0, 8);
    }

    private Path getDeploymentDirectory(Deployment deployment) {
        Project project = deployment.getProject();

        return Path.of(
                path,
                project.getUser().getUserId().toString(),
                project.getProjectId().toString(),
                deployment.getDeploymentId().toString()
        );
    }
}
