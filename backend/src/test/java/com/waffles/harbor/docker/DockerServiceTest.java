package com.waffles.harbor.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.BuildImageCmd;
import com.github.dockerjava.api.command.BuildImageResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.DisconnectFromNetworkCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.RemoveImageCmd;
import com.github.dockerjava.api.command.RemoveNetworkCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Network;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedConstruction;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DockerServiceTest {

    private static final UUID DEPLOYMENT_ID =
            UUID.fromString("12345678-1234-1234-1234-123456789012");
    private static final String NETWORK_NAME = "net-12345678";
    private static final String NETWORK_ID = "network-id";

    @Mock
    private DockerClient dockerClient;

    @InjectMocks
    private DockerService dockerService;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(dockerService, "domainName", "example.com");
    }

    private void stubNetworkInspection() {
        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.withNetworkId(NETWORK_ID)).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        when(network.getName()).thenReturn(NETWORK_NAME);
    }

    // ---------- buildImage ----------

    @Test
    void shouldBuildImageWithDirectoryAndDockerfile(@TempDir Path directory) throws Exception {
        BuildImageCmd buildImageCmd = mock(BuildImageCmd.class);

        when(dockerClient.buildImageCmd()).thenReturn(buildImageCmd);
        when(buildImageCmd.withBaseDirectory(any(File.class))).thenReturn(buildImageCmd);
        when(buildImageCmd.withDockerfile(any(File.class))).thenReturn(buildImageCmd);
        when(buildImageCmd.withTags(anySet())).thenReturn(buildImageCmd);

        try (MockedConstruction<BuildImageResultCallback> construction = mockConstruction(
                BuildImageResultCallback.class,
                (callback, context) -> {
                    when(callback.awaitCompletion(anyLong(), any(TimeUnit.class))).thenReturn(true);
                    when(callback.awaitImageId()).thenReturn("image-id");
                })) {

            String imageId = dockerService.buildImage(directory.toString(), "project:latest");

            assertEquals("image-id", imageId);
            assertEquals(1, construction.constructed().size());
            verify(construction.constructed().get(0)).awaitImageId();
        }

        verify(buildImageCmd).withBaseDirectory(new File(directory.toString()));
        verify(buildImageCmd).withDockerfile(new File(directory.toFile(), "Dockerfile"));
        verify(buildImageCmd).withTags(Set.of("project:latest"));
    }

    // ---------- createContainer ----------

    @Test
    void shouldCreateContainerOnIsolatedNetworkWithTraefikLabels() {
        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.withNetworkId(NETWORK_ID)).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        when(network.getName()).thenReturn(NETWORK_NAME);

        CreateContainerCmd createContainerCmd = mock(CreateContainerCmd.class);
        when(dockerClient.createContainerCmd("project:latest")).thenReturn(createContainerCmd);
        when(createContainerCmd.withLabels(anyMap())).thenReturn(createContainerCmd);
        when(createContainerCmd.withName("harbor-12345678")).thenReturn(createContainerCmd);
        when(createContainerCmd.withHostConfig(any(HostConfig.class))).thenReturn(createContainerCmd);

        CreateContainerResponse response = new CreateContainerResponse();
        response.setId("container-id");
        when(createContainerCmd.exec()).thenReturn(response);

        String containerId = dockerService.createContainer(
                "project:latest",
                8080,
                "harbor-12345678",
                NETWORK_ID
        );

        assertEquals("container-id", containerId);
        verify(dockerClient, never()).createNetworkCmd();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> labelsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(createContainerCmd).withLabels(labelsCaptor.capture());
        Map<String, String> labels = labelsCaptor.getValue();

        assertEquals("true", labels.get("traefik.enable"));
        assertEquals(NETWORK_NAME, labels.get("traefik.docker.network"));
        assertEquals(
                "web",
                labels.get("traefik.http.routers.harbor-12345678.entrypoints")
        );
        assertEquals(
                "Host(`harbor-12345678.example.com`)",
                labels.get("traefik.http.routers.harbor-12345678.rule")
        );
        assertEquals(
                "8080",
                labels.get("traefik.http.services.harbor-12345678.loadbalancer.server.port")
        );

        ArgumentCaptor<HostConfig> hostConfigCaptor = ArgumentCaptor.forClass(HostConfig.class);
        verify(createContainerCmd).withHostConfig(hostConfigCaptor.capture());
        HostConfig hostConfig = hostConfigCaptor.getValue();

        assertEquals(NETWORK_NAME, hostConfig.getNetworkMode());
        assertEquals(512L * 1024 * 1024, hostConfig.getMemory().longValue());
        assertEquals(100_000L, hostConfig.getCpuPeriod().longValue());
        assertEquals(50_000L, hostConfig.getCpuQuota().longValue());
        assertEquals(100L, hostConfig.getPidsLimit().longValue());
        assertNotNull(hostConfig.getRestartPolicy());
    }

    @Test
    void shouldPropagateContainerCreationFailure() {
        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.withNetworkId(NETWORK_ID)).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        when(network.getName()).thenReturn(NETWORK_NAME);

        CreateContainerCmd createContainerCmd = mock(CreateContainerCmd.class);
        when(dockerClient.createContainerCmd("project:latest")).thenReturn(createContainerCmd);
        when(createContainerCmd.withLabels(anyMap())).thenReturn(createContainerCmd);
        when(createContainerCmd.withName("harbor-12345678")).thenReturn(createContainerCmd);
        when(createContainerCmd.withHostConfig(any(HostConfig.class))).thenReturn(createContainerCmd);
        when(createContainerCmd.exec()).thenThrow(new RuntimeException("docker failure"));

        assertThrows(
                RuntimeException.class,
                () -> dockerService.createContainer(
                        "project:latest",
                        8080,
                        "harbor-12345678",
                        NETWORK_ID
                )
        );
    }

    // ---------- startContainer ----------

    @Test
    void shouldConnectTraefikAndStartContainer() {
        InspectContainerCmd inspectTraefik = mock(InspectContainerCmd.class);
        InspectContainerResponse traefikInfo = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("traefik")).thenReturn(inspectTraefik);
        when(inspectTraefik.exec()).thenReturn(traefikInfo);
        when(traefikInfo.getId()).thenReturn("traefik-id");

        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.withNetworkId(NETWORK_ID)).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        when(network.getContainers()).thenReturn(Map.of());

        ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class);
        when(dockerClient.connectToNetworkCmd()).thenReturn(connect);
        when(connect.withNetworkId(NETWORK_ID)).thenReturn(connect);
        when(connect.withContainerId("traefik-id")).thenReturn(connect);

        StartContainerCmd start = mock(StartContainerCmd.class);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(start);

        dockerService.startContainer("container-id", NETWORK_ID);

        verify(connect).exec();
        verify(start).exec();
    }

    @Test
    void shouldNotReconnectTraefikWhenAlreadyConnected() {
        InspectContainerCmd inspectTraefik = mock(InspectContainerCmd.class);
        InspectContainerResponse traefikInfo = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("traefik")).thenReturn(inspectTraefik);
        when(inspectTraefik.exec()).thenReturn(traefikInfo);
        when(traefikInfo.getId()).thenReturn("traefik-id");

        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.withNetworkId(NETWORK_ID)).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        when(network.getContainers()).thenReturn(
                Map.of("traefik-id", mock(Network.ContainerNetworkConfig.class))
        );

        StartContainerCmd start = mock(StartContainerCmd.class);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(start);

        dockerService.startContainer("container-id", NETWORK_ID);

        verify(dockerClient, never()).connectToNetworkCmd();
        verify(start).exec();
    }

    // ---------- stopContainer / removeContainer ----------

    @Test
    void shouldStopRunningContainer() {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse info = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(info);
        when(info.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        StopContainerCmd stop = mock(StopContainerCmd.class);
        when(dockerClient.stopContainerCmd("container-id")).thenReturn(stop);

        dockerService.stopContainer("container-id");

        verify(stop).exec();
    }

    @Test
    void shouldNotStopAlreadyStoppedContainer() {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse info = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(info);
        when(info.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(false);

        dockerService.stopContainer("container-id");

        verify(dockerClient, never()).stopContainerCmd(any());
    }

    @Test
    void shouldIgnoreMissingContainerWhenStopping() {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("absent"));

        assertDoesNotThrow(() -> dockerService.stopContainer("container-id"));

        verify(dockerClient, never()).stopContainerCmd(any());
    }

    @Test
    void shouldIgnoreMissingContainerWhenRemoving() {
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(remove);
        when(remove.exec()).thenThrow(new NotFoundException("absent"));

        assertDoesNotThrow(() -> dockerService.removeContainer("container-id"));
    }

    // ---------- images ----------

    @Test
    void shouldRemoveImageByItsId() {
        InspectImageCmd inspect = mock(InspectImageCmd.class);
        InspectImageResponse image = new InspectImageResponse().withId("image-id");
        when(dockerClient.inspectImageCmd("project:latest")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(image);

        RemoveImageCmd remove = mock(RemoveImageCmd.class);
        when(dockerClient.removeImageCmd("image-id")).thenReturn(remove);

        dockerService.removeImage("project:latest");

        verify(remove).exec();
    }

    @Test
    void shouldIgnoreMissingImageWhenRemoving() {
        InspectImageCmd inspect = mock(InspectImageCmd.class);
        when(dockerClient.inspectImageCmd("project:latest")).thenReturn(inspect);
        when(inspect.exec()).thenThrow(new NotFoundException("absent"));

        assertDoesNotThrow(() -> dockerService.removeImage("project:latest"));

        verify(dockerClient, never()).removeImageCmd(any());
    }

    // ---------- network metadata ----------

    @Test
    void shouldIgnoreNetworksWithoutAssignedEndpointId() {
        ListContainersCmd listContainers = mock(ListContainersCmd.class);
        when(dockerClient.listContainersCmd()).thenReturn(listContainers);
        when(listContainers.withShowAll(true)).thenReturn(listContainers);
        when(listContainers.withIdFilter(any())).thenReturn(listContainers);

        Container container = mock(Container.class);
        ContainerNetworkSettings settings = mock(ContainerNetworkSettings.class);
        when(listContainers.exec()).thenReturn(java.util.List.of(container));
        when(container.getNetworkSettings()).thenReturn(settings);

        ContainerNetwork incomplete = mock(ContainerNetwork.class);
        when(incomplete.getNetworkID()).thenReturn("");

        ContainerNetwork complete = mock(ContainerNetwork.class);
        when(complete.getNetworkID()).thenReturn(NETWORK_ID);

        when(settings.getNetworks()).thenReturn(Map.of(
                "pending_default", incomplete,
                NETWORK_NAME, complete
        ));

        var networks = dockerService.getNetworkMetadata(
                java.util.List.of("container-id")
        );

        assertEquals(1, networks.size());
        assertEquals(NETWORK_ID, networks.getFirst().networkId());
        assertEquals(NETWORK_NAME, networks.getFirst().networkName());
    }

    // ---------- tearDownDeployment ----------

    @Test
    void shouldTearDownDisconnectContainerAndNetwork() {
        stubNetworkInspection();
        InspectContainerCmd inspectTraefik = mock(InspectContainerCmd.class);
        InspectContainerResponse traefikInfo = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("traefik")).thenReturn(inspectTraefik);
        when(inspectTraefik.exec()).thenReturn(traefikInfo);
        when(traefikInfo.getId()).thenReturn("traefik-id");

        DisconnectFromNetworkCmd disconnect = mock(DisconnectFromNetworkCmd.class);
        when(dockerClient.disconnectFromNetworkCmd()).thenReturn(disconnect);
        when(disconnect.withContainerId("traefik-id")).thenReturn(disconnect);
        when(disconnect.withNetworkId(NETWORK_ID)).thenReturn(disconnect);

        RemoveContainerCmd remove = mock(RemoveContainerCmd.class);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(remove);
        when(remove.withForce(true)).thenReturn(remove);

        RemoveNetworkCmd removeNetwork = mock(RemoveNetworkCmd.class);
        when(dockerClient.removeNetworkCmd(NETWORK_NAME)).thenReturn(removeNetwork);

        dockerService.tearDownDeployment("container-id", NETWORK_ID);

        verify(disconnect).exec();
        verify(remove).exec();
        verify(removeNetwork).exec();
    }

    @Test
    void shouldTearDownNetworkWhenContainerIdWasNeverSaved() {
        stubNetworkInspection();
        InspectContainerCmd inspectTraefik = mock(InspectContainerCmd.class);
        InspectContainerResponse traefikInfo = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("traefik")).thenReturn(inspectTraefik);
        when(inspectTraefik.exec()).thenReturn(traefikInfo);
        when(traefikInfo.getId()).thenReturn("traefik-id");

        DisconnectFromNetworkCmd disconnect = mock(DisconnectFromNetworkCmd.class);
        when(dockerClient.disconnectFromNetworkCmd()).thenReturn(disconnect);
        when(disconnect.withContainerId("traefik-id")).thenReturn(disconnect);
        when(disconnect.withNetworkId(NETWORK_ID)).thenReturn(disconnect);

        RemoveNetworkCmd removeNetwork = mock(RemoveNetworkCmd.class);
        when(dockerClient.removeNetworkCmd(NETWORK_NAME)).thenReturn(removeNetwork);

        dockerService.tearDownDeployment(null, NETWORK_ID);

        verify(dockerClient, never()).removeContainerCmd(any());
        verify(removeNetwork).exec();
    }

    @Test
    void shouldStillTearDownWhenTraefikIsMissing() {
        stubNetworkInspection();
        InspectContainerCmd inspectTraefik = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("traefik")).thenReturn(inspectTraefik);
        when(inspectTraefik.exec()).thenThrow(new NotFoundException("absent"));

        RemoveContainerCmd remove = mock(RemoveContainerCmd.class);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(remove);
        when(remove.withForce(true)).thenReturn(remove);

        RemoveNetworkCmd removeNetwork = mock(RemoveNetworkCmd.class);
        when(dockerClient.removeNetworkCmd(NETWORK_NAME)).thenReturn(removeNetwork);

        dockerService.tearDownDeployment("container-id", NETWORK_ID);

        verify(dockerClient, never()).disconnectFromNetworkCmd();
        verify(remove).exec();
        verify(removeNetwork).exec();
    }

    @Test
    void shouldTearDownWithoutNetworkId() {
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class);
        when(dockerClient.removeContainerCmd("container-id")).thenReturn(remove);
        when(remove.withForce(true)).thenReturn(remove);

        assertDoesNotThrow(() -> dockerService.tearDownDeployment("container-id", null));

        verify(remove).exec();
        verify(dockerClient, never()).inspectContainerCmd("traefik");
        verify(dockerClient, never()).inspectNetworkCmd();
    }

    // ---------- reconnectTraefik / recoverContainer ----------

    @Test
    void shouldReconnectTraefikToRunningDeployment() {
        InspectContainerCmd inspectApp = mock(InspectContainerCmd.class);
        InspectContainerResponse appInfo = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState appState = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspectApp);
        when(inspectApp.exec()).thenReturn(appInfo);
        when(appInfo.getState()).thenReturn(appState);
        when(appState.getRunning()).thenReturn(true);

        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.withNetworkId(NETWORK_ID)).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        when(network.getContainers()).thenReturn(Map.of());

        InspectContainerCmd inspectTraefik = mock(InspectContainerCmd.class);
        InspectContainerResponse traefikInfo = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("traefik")).thenReturn(inspectTraefik);
        when(inspectTraefik.exec()).thenReturn(traefikInfo);
        when(traefikInfo.getId()).thenReturn("traefik-id");

        ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class);
        when(dockerClient.connectToNetworkCmd()).thenReturn(connect);
        when(connect.withNetworkId(NETWORK_ID)).thenReturn(connect);
        when(connect.withContainerId("traefik-id")).thenReturn(connect);

        dockerService.reconnectTraefik(NETWORK_ID, "container-id");

        verify(connect).exec();
    }

    @Test
    void shouldSkipReconnectWhenContainerIsNotRunning() {
        InspectContainerCmd inspectApp = mock(InspectContainerCmd.class);
        InspectContainerResponse appInfo = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState appState = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspectApp);
        when(inspectApp.exec()).thenReturn(appInfo);
        when(appInfo.getState()).thenReturn(appState);
        when(appState.getRunning()).thenReturn(false);

        dockerService.reconnectTraefik(NETWORK_ID, "container-id");

        verify(dockerClient, never()).inspectNetworkCmd();
        verify(dockerClient, never()).connectToNetworkCmd();
    }

    @Test
    void shouldIgnoreMissingContainerWhenReconnectingTraefik() {
        InspectContainerCmd inspectApp = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspectApp);
        when(inspectApp.exec()).thenThrow(new NotFoundException("absent"));

        assertDoesNotThrow(
                () -> dockerService.reconnectTraefik(NETWORK_ID, "container-id")
        );
    }

    @Test
    void shouldRestartContainerDuringRecoveryWhenItIsNotRunning() {
        InspectContainerCmd inspectApp = mock(InspectContainerCmd.class);
        InspectContainerResponse appInfo = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState appState = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspectApp);
        when(inspectApp.exec()).thenReturn(appInfo);
        when(appInfo.getState()).thenReturn(appState);
        when(appState.getRunning()).thenReturn(false);

        InspectContainerCmd inspectTraefik = mock(InspectContainerCmd.class);
        InspectContainerResponse traefikInfo = mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd("traefik")).thenReturn(inspectTraefik);
        when(inspectTraefik.exec()).thenReturn(traefikInfo);
        when(traefikInfo.getId()).thenReturn("traefik-id");

        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class);
        Network network = mock(Network.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.withNetworkId(NETWORK_ID)).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        when(network.getContainers()).thenReturn(Map.of());

        ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class);
        when(dockerClient.connectToNetworkCmd()).thenReturn(connect);
        when(connect.withNetworkId(NETWORK_ID)).thenReturn(connect);
        when(connect.withContainerId("traefik-id")).thenReturn(connect);

        StartContainerCmd start = mock(StartContainerCmd.class);
        when(dockerClient.startContainerCmd("container-id")).thenReturn(start);

        dockerService.recoverContainer("container-id", NETWORK_ID);

        verify(start).exec();
    }

    @Test
    void shouldIgnoreMissingContainerDuringRecovery() {
        InspectContainerCmd inspectApp = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("container-id")).thenReturn(inspectApp);
        when(inspectApp.exec()).thenThrow(new NotFoundException("absent"));

        assertDoesNotThrow(
                () -> dockerService.recoverContainer("container-id", NETWORK_ID)
        );
    }
}
