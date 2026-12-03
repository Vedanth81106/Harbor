
package com.waffles.harbor.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.*;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Service
@RequiredArgsConstructor
@Slf4j
public class DockerService {

    // TODO: Isolate Docker API access behind a restricted deployment worker/proxy.

    @Value("${domain-name}")
    private String domainName;
    private static final String TRAEFIK_CONTAINER = "traefik";
    private static final String NETWORK_PREFIX = "net-";
    private static final long MEMORY_LIMIT = 512L * 1024 * 1024;
    private static final long CPU_PERIOD = 100_000L;
    private static final long CPU_QUOTA = 50_000L;
    private static final long PID_LIMIT = 100L;

    private final DockerClient dockerClient;

    public String buildImage(String filePath, String imageTag) throws
            InterruptedException, TimeoutException, IOException {
        File buildDirectory = new File(filePath);
        File dockerfile = new File(buildDirectory, "Dockerfile");

        try(BuildImageResultCallback callback = new BuildImageResultCallback()){
            dockerClient.buildImageCmd()
                    .withBaseDirectory(buildDirectory)
                    .withDockerfile(dockerfile)
                    .withTags(Collections.singleton(imageTag))
                    .exec(callback);

            boolean completed = callback.awaitCompletion(10, TimeUnit.MINUTES);
            if(!completed) throw new TimeoutException("Docker image build exceeded 10 minutes and timed out");

            return callback.awaitImageId();
        }
    }

    public String createContainer(
            String imageTag,
            int containerPort,
            String containerName,
            String networkId
    ) {
        Network network = dockerClient.inspectNetworkCmd()
                        .withNetworkId(networkId).exec();
        String networkName = network.getName();

        HostConfig hostConfig = HostConfig.newHostConfig()
                .withNetworkMode(networkName)
                .withPidsLimit(PID_LIMIT)
                .withMemory(MEMORY_LIMIT)
                .withCpuPeriod(CPU_PERIOD)
                .withCpuQuota(CPU_QUOTA)
                .withLogConfig(new LogConfig(
                        LogConfig.LoggingType.JSON_FILE,
                        Map.of("max-size", "10m", "max-file", "3")))
                .withRestartPolicy(RestartPolicy.unlessStoppedRestart());

        Map<String, String> labels = createTraefikLabels(
                networkName,
                containerPort,
                containerName
        );

        CreateContainerResponse response = dockerClient
                .createContainerCmd(imageTag)
                .withLabels(labels)
                .withName(containerName)
                .withHostConfig(hostConfig)
                .exec();

        return response.getId();
    }

    public record ContainerMetadata(String containerName, String serviceName, List<Integer> exposedPorts){}
    public record NetworkMetadata(String networkId, String networkName){}
    public record ImageMetadata(String imageId, String imageName, String imageServiceName){}

    public Map<String, ContainerMetadata> getContainerMetadata(List<String> containerIds) {
        List<Container> containers = dockerClient.listContainersCmd()
                .withShowAll(true)
                .withIdFilter(containerIds)
                .exec();
        Map<String, ContainerMetadata> map = new HashMap<>();

        for (Container container : containers) {

            List<Integer> exposedPorts = Arrays.stream(container.getPorts())
                    .map(ContainerPort::getPrivatePort)
                    .distinct()
                    .toList();

            String containerName = null, serviceName = null;
            String[] names = container.getNames();

            if (names != null && names.length > 0 && names[0] != null) {
                String rawName = names[0];
                containerName = rawName.startsWith("/") ? rawName.substring(1) : rawName;
            }else continue;

            Map<String, String> labels = container.getLabels();
            if (labels != null) {
                serviceName = labels.get("com.docker.compose.service");
            }

            ContainerMetadata metadata = new ContainerMetadata(containerName, serviceName, exposedPorts);
            map.put(container.getId(), metadata);
        }
        return map;
    }

    public List<NetworkMetadata> getNetworkMetadata(List<String> containerIds) {
        List<Container> containers = dockerClient.listContainersCmd()
                .withShowAll(true)
                .withIdFilter(containerIds)
                .exec();

        Map<String, NetworkMetadata> metadata = new HashMap<>();

        for (Container container : containers) {
            if (container.getNetworkSettings() == null ||
                    container.getNetworkSettings().getNetworks() == null) {
                continue;
            }

            for (Map.Entry<String, ContainerNetwork> entry :
                    container.getNetworkSettings().getNetworks().entrySet()) {

                String networkName = entry.getKey();
                String networkId = entry.getValue().getNetworkID();

                // Containers created with `compose up --no-start` report their
                // networks before Docker assigns endpoint IDs, so skip those
                // incomplete entries. Harbor records its own network resource
                // separately using the real ID returned by createNetwork.
                if (networkId == null || networkId.isBlank()) {
                    continue;
                }

                metadata.putIfAbsent(
                        networkId,
                        new NetworkMetadata(networkId, networkName)
                );
            }
        }

        return new ArrayList<>(metadata.values());
    }

    public List<ImageMetadata> getImageMetadata(List<String> containerIds) {
        Map<String, ImageMetadata> metadata = new HashMap<>();

        for (String containerId : containerIds) {
            InspectContainerResponse info = dockerClient
                    .inspectContainerCmd(containerId)
                    .exec();

            Map<String, String> labels = info.getConfig().getLabels();

            String serviceName = labels != null
                    ? labels.get("com.docker.compose.service")
                    : null;

            String imageId = info.getImageId();
            String imageName = info.getConfig().getImage();

            metadata.putIfAbsent(
                    imageId,
                    new ImageMetadata(imageId, imageName, serviceName)
            );
        }

        return new ArrayList<>(metadata.values());
    }

    public void startContainer(String containerId, String networkId) {
        connectTraefikToNetwork(networkId);
        dockerClient.startContainerCmd(containerId).exec();
    }

    public void connectTraefikToNetwork(String networkId) {
        String traefikId = dockerClient
                .inspectContainerCmd(TRAEFIK_CONTAINER)
                .exec()
                .getId();

        boolean isAlreadyConnected = dockerClient.inspectNetworkCmd()
                .withNetworkId(networkId)
                .exec()
                .getContainers()
                .containsKey(traefikId);

        if (!isAlreadyConnected) {
            dockerClient.connectToNetworkCmd()
                    .withNetworkId(networkId)
                    .withContainerId(traefikId)
                    .exec();
        }
    }

    public void disconnectTraefikFromNetwork(String networkIdOrName) {
        try {
            String traefikId = dockerClient
                    .inspectContainerCmd(TRAEFIK_CONTAINER)
                    .exec()
                    .getId();

            dockerClient.disconnectFromNetworkCmd()
                    .withContainerId(traefikId)
                    .withNetworkId(networkIdOrName)
                    .exec();
        } catch (NotFoundException e) {
            log.debug(
                    "Traefik or network attachment {} is already absent.",
                    networkIdOrName
            );
        }
    }

    public void stopContainer(String containerId) {
        try {
            InspectContainerResponse container = dockerClient
                    .inspectContainerCmd(containerId)
                    .exec();

            if (Boolean.TRUE.equals(container.getState().getRunning())) {
                dockerClient.stopContainerCmd(containerId).exec();
            }
        } catch (NotFoundException e) {
            log.debug("Container {} is already absent.", containerId);
        }
    }

    public void removeContainer(String containerId) {
        try {
            dockerClient.removeContainerCmd(containerId).exec();
        } catch (NotFoundException e) {
            log.debug("Container {} is already absent.", containerId);
        }
    }

    public void recoverContainer(
            String containerId,
            String networkId
    ){
        try{
            InspectContainerResponse info = dockerClient
                    .inspectContainerCmd(containerId)
                    .exec();
            if(!Boolean.TRUE.equals(info.getState().getRunning())) {
                startContainer(containerId, networkId);
            } else reconnectTraefik(networkId, containerId);
        }catch (com.github.dockerjava.api.exception.NotFoundException e) {
            log.debug("Container with container id: " + containerId + "does not exist!");
        }
    }

    public void removeImage(String imageName) {
        try {
            InspectImageResponse image = dockerClient
                    .inspectImageCmd(imageName)
                    .exec();

            dockerClient.removeImageCmd(image.getId()).exec();
        } catch (NotFoundException e) {
            log.debug("Image {} is already absent.", imageName);
        }
    }

    /**
     * Removes a deployment's container, Traefik network attachment,
     * and dedicated network. Safe to call after partial provisioning.
     */

    public void tearDownDeployment(String containerId,
                                   String networkId) {
        List<RuntimeException> failures = new ArrayList<>();

        if (networkId != null) {
            try {
                String traefikId = dockerClient
                        .inspectContainerCmd(TRAEFIK_CONTAINER)
                        .exec()
                        .getId();

                dockerClient.disconnectFromNetworkCmd()
                        .withContainerId(traefikId)
                        .withNetworkId(networkId)
                        .exec();

            } catch (NotFoundException nfe) {
                log.debug("Traefik or network attachment {} is already absent.", networkId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }
        // Remove container
        if (containerId != null) {
            try {
                dockerClient.removeContainerCmd(containerId)
                        .withForce(true)
                        .exec();
            } catch (NotFoundException e) {
                log.debug("Container {} is already absent.", containerId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }

        if (networkId != null) {
            try {
                removeNetworkIfPresent(networkId);
            } catch (RuntimeException e) {
                failures.add(e);
            }
        }

        if (!failures.isEmpty()) {
            RuntimeException exception =
                    new RuntimeException("Deployment cleanup was incomplete");

            failures.forEach(exception::addSuppressed);
            throw exception;
        }
    }

    // this method is used for reconnecting traefik to existing deployment containers after a docker restart
    public void reconnectTraefik(String networkName, String containerId){

        try{
            InspectContainerResponse app = dockerClient
                    .inspectContainerCmd(containerId)
                    .exec();

            if (!Boolean.TRUE.equals(app.getState().getRunning())) {
                log.warn(
                        "Skipping routing recovery: container {} is not running",
                        containerId
                );
                return;
            }
            // verify deployment network exists
            dockerClient.inspectNetworkCmd()
                    .withNetworkId(networkName).exec();

            // verify traefik container exists
            String traefikId = dockerClient.inspectContainerCmd(TRAEFIK_CONTAINER)
                    .exec().getId();

            boolean isAlreadyConnected = dockerClient.inspectNetworkCmd()
                    .withNetworkId(networkName).exec()
                    .getContainers().containsKey(traefikId);

            if(!isAlreadyConnected){
                dockerClient.connectToNetworkCmd()
                        .withNetworkId(networkName)
                        .withContainerId(traefikId).exec();
            }
        }catch(NotFoundException e){
            log.warn(
                    "Cannot restore routing: container {} or network {} not found",
                    containerId,
                    networkName
            );
        }
    }

    public List<String> getContainerNetworkIds(String containerId) {

        InspectContainerResponse info = dockerClient
                .inspectContainerCmd(containerId)
                .exec();

        if (info.getNetworkSettings() == null ||
                info.getNetworkSettings().getNetworks() == null) {
            return List.of();
        }

        return info.getNetworkSettings()
                .getNetworks()
                .values()
                .stream()
                .map(ContainerNetwork::getNetworkID)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }


    public String createNetwork(UUID deploymentId){
        String networkName = getNetworkName(deploymentId);
        try {
            CreateNetworkResponse response = dockerClient.createNetworkCmd()
                    .withName(networkName)
                    .withDriver("bridge")
                    .exec();

            return response.getId();
        } catch (Exception e) {
            removeNetworkIfPresent(networkName);
            throw new RuntimeException(e);
        }
    }

    public String getDeploymentNetworkName(UUID deploymentId) {
        return getNetworkName(deploymentId);
    }

    public void removeNetworkIfPresent(String networkId) {
        try {
            Network network = dockerClient.inspectNetworkCmd()
                    .withNetworkId(networkId)
                    .exec();

            String networkName = network.getName();
            dockerClient.removeNetworkCmd(networkName).exec();
        } catch (NotFoundException e) {
            log.debug("Network {} is already absent.", networkId);
        }
    }

    private String getNetworkName(UUID deploymentId) {
        return NETWORK_PREFIX
                + deploymentId.toString().substring(0, 8);
    }

    private Map<String, String> createTraefikLabels(
            String networkName,
            int containerPort,
            String containerName
    ) {
        Map<String, String> labels = new HashMap<>();

        labels.put("traefik.enable", "true");
        labels.put("traefik.docker.network", networkName);
        labels.put(
                "traefik.http.routers." + containerName + ".entrypoints",
                "web"
        );
        labels.put(
                "traefik.http.routers." + containerName + ".rule",
                "Host(`" + containerName + "." + domainName+"`)"
        );
        labels.put(
                "traefik.http.services." + containerName
                        + ".loadbalancer.server.port",
                String.valueOf(containerPort)
        );

        return labels;
    }
}
