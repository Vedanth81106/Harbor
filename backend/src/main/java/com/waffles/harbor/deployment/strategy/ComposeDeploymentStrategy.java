package com.waffles.harbor.deployment.strategy;

import com.waffles.harbor.deployment.Deployment;
import com.waffles.harbor.deployment.enums.DeploymentType;
import com.waffles.harbor.deployment.enums.ResourceType;
import com.waffles.harbor.docker.ComposeRunner;
import com.waffles.harbor.docker.DockerService;
import com.waffles.harbor.git.GitCommit;
import com.waffles.harbor.git.GitService;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Service
@AllArgsConstructor
public class ComposeDeploymentStrategy implements DeploymentStrategy{

    private final DockerService dockerService;
    private final GitService gitService;
    private final ComposeRunner composeRunner;

    @Override
    public DeploymentType getType() {
        return DeploymentType.COMPOSE;
    }


    @Override
    public DeploymentResult prepare(Deployment deployment, Path directory) throws Exception {

        String projectName = createProjectName(deployment);

        try {
            // Get the Git commit associated with this deployment
            GitCommit latestCommit = gitService.getLatestCommit(directory.toString());

            // Provision Compose services without starting them
            List<String> upCommand = List.of(
                    "docker", "compose",
                    "-p", projectName,
                    "up", "--no-start", "--build"
            );

            composeRunner.executeComposeCommand(upCommand, directory);

            // Discover containers, images and networks
            List<DeploymentResult.Result> resources =
                    getDeploymentResources(projectName, directory);

            return new DeploymentResult(
                    latestCommit.getHash(),
                    resources
            );

        } catch (Exception e) {

            // Roll back any resources created by Compose
            try {
                List<String> downCommand = List.of(
                        "docker", "compose",
                        "-p", projectName,
                        "down", "--remove-orphans"
                );

                composeRunner.executeComposeCommand(downCommand, directory);

            } catch (Exception cleanupException) {
                e.addSuppressed(cleanupException);
            }

            throw e;
        }
    }


    private List<DeploymentResult.Result> getDeploymentResources(String projectName, Path directory) throws IOException, InterruptedException {

        List<String> commands = List.of(
                "docker", "compose",
                "-p", projectName,
                "ps", "-a", "-q"
        );

        List<String> containerIds =
                composeRunner.executeComposeCommand(commands, directory);

        Map<String, DockerService.ContainerMetadata> map = dockerService.getContainerMetadata(containerIds);
        List<DockerService.ImageMetadata> images = dockerService.getImageMetadata(containerIds);
        List<DockerService.NetworkMetadata> networks = dockerService.getNetworkMetadata(containerIds);

        List<DeploymentResult.Result> resources = new ArrayList<>();

        for(String containerId : map.keySet()){
            resources.add(new DeploymentResult.Result(
                    ResourceType.CONTAINER,
                    containerId,
                    map.get(containerId).containerName(),
                    map.get(containerId).serviceName()
            ));
        }

        for(DockerService.ImageMetadata image : images){
            resources.add(new DeploymentResult.Result(
                    ResourceType.IMAGE,
                    image.imageId(),
                    image.imageName(),
                    image.imageServiceName()
            ));
        }

        for(DockerService.NetworkMetadata network : networks){
            resources.add(new DeploymentResult.Result(
                    ResourceType.NETWORK,
                    network.networkId(),
                    network.networkName(),
                    null
            ));
        }

        return resources;
    }

    @Override
    public void activate(Deployment deployment) {

    }

    @Override
    public void teardown(Deployment deployment) {

    }

    @Override
    public void recover(Deployment deployment) {

    }

    private String createProjectName(Deployment deployment){
        return deployment.getProject().getProjectName() + deployment.getDeploymentId().toString().substring(0,8);
    }
}
