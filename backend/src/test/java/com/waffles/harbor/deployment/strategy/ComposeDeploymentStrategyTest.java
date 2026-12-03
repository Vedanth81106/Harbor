package com.waffles.harbor.deployment.strategy;

import com.waffles.harbor.auth.Role;
import com.waffles.harbor.compose.ComposeFileDetector;
import com.waffles.harbor.deployment.Deployment;
import com.waffles.harbor.deployment.enums.DeploymentStatus;
import com.waffles.harbor.deployment.enums.DeploymentType;
import com.waffles.harbor.deployment.enums.ResourceType;
import com.waffles.harbor.docker.ComposeRunner;
import com.waffles.harbor.docker.DockerService;
import com.waffles.harbor.exception.DeploymentStateException;
import com.waffles.harbor.git.GitCommit;
import com.waffles.harbor.git.GitService;
import com.waffles.harbor.project.Project;
import com.waffles.harbor.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ComposeDeploymentStrategyTest {

    @Mock
    private DockerService dockerService;

    @Mock
    private GitService gitService;

    @Mock
    private ComposeRunner composeRunner;

    @Mock
    private ComposeFileDetector composeFileDetector;

    @InjectMocks
    private ComposeDeploymentStrategy strategy;

    @TempDir
    private Path tempDirectory;

    private final UUID deploymentId = UUID.randomUUID();
    private final UUID projectId = UUID.randomUUID();
    private Path deploymentDirectory;
    private Path composeFile;
    private Deployment deployment;

    @BeforeEach
    void setUp() throws Exception {
        User user = User.builder()
                .userId(UUID.randomUUID())
                .username("happy")
                .email("happy@gmail.com")
                .passwordHash("hash")
                .role(Role.USER)
                .build();

        Project project = Project.builder()
                .projectId(projectId)
                .projectName("project")
                .user(user)
                .build();

        deploymentDirectory = tempDirectory
                .resolve(user.getUserId().toString())
                .resolve(projectId.toString())
                .resolve(deploymentId.toString());
        Files.createDirectories(deploymentDirectory);

        composeFile = deploymentDirectory.resolve("compose.yaml");
        Files.writeString(composeFile, "services: {}");

        deployment = Deployment.builder()
                .deploymentId(deploymentId)
                .project(project)
                .deploymentType(DeploymentType.COMPOSE)
                .status(DeploymentStatus.QUEUED)
                .publicService("web")
                .publicPort(3000)
                .build();

        ReflectionTestUtils.setField(strategy, "path", tempDirectory.toString());
        ReflectionTestUtils.setField(strategy, "domainName", "example.test");
    }

    @Test
    void shouldPrepareComposeDeploymentWithTraefikOverride() throws Exception {
        when(composeFileDetector.detectComposeFiles(deploymentDirectory.toString()))
                .thenReturn(Optional.of(composeFile));
        when(gitService.getLatestCommit(deploymentDirectory.toString()))
                .thenReturn(GitCommit.builder().hash("abc123").build());
        when(dockerService.getDeploymentNetworkName(deploymentId))
                .thenReturn("net-12345678");
        when(dockerService.createNetwork(deploymentId))
                .thenReturn("network-id");
        when(composeRunner.executeComposeCommand(anyList(), eq(deploymentDirectory)))
                .thenReturn(
                        List.of("web", "db"),
                        List.of(),
                        List.of("container-1")
                );
        doAnswer(invocation -> {
            Files.writeString(
                    deploymentDirectory.resolve(ComposeRunner.OVERRIDE_FILE),
                    "services: {}"
            );
            return null;
        }).when(composeRunner).generateOverrideYaml(
                "web",
                3000,
                deploymentId,
                "net-12345678",
                "example.test",
                deploymentDirectory
        );
        when(dockerService.getContainerMetadata(List.of("container-1")))
                .thenReturn(Map.of(
                        "container-1",
                        new DockerService.ContainerMetadata(
                                "harbor-12345678-web-1",
                                "web",
                                List.of(3000)
                        )
                ));
        when(dockerService.getImageMetadata(List.of("container-1")))
                .thenReturn(List.of(
                        new DockerService.ImageMetadata("image-id", "project-web", "web")
                ));
        when(dockerService.getNetworkMetadata(List.of("container-1")))
                .thenReturn(List.of(
                        new DockerService.NetworkMetadata("network-id", "net-12345678")
                ));

        DeploymentResult result = strategy.prepare(deployment, deploymentDirectory);

        assertEquals("abc123", result.commitHash());
        assertTrue(result.resources().stream()
                .anyMatch(resource -> resource.type() == ResourceType.NETWORK
                        && "network-id".equals(resource.externalId())));
        assertTrue(result.resources().stream()
                .anyMatch(resource -> resource.type() == ResourceType.CONTAINER
                        && "web".equals(resource.serviceName())));

        verify(composeRunner).generateOverrideYaml(
                "web",
                3000,
                deploymentId,
                "net-12345678",
                "example.test",
                deploymentDirectory
        );
        verify(composeRunner).executeComposeCommand(
                argThat(command -> command.contains("up")
                        && command.stream().anyMatch(value ->
                        value.endsWith(ComposeRunner.OVERRIDE_FILE))),
                eq(deploymentDirectory)
        );
    }

    @Test
    void shouldRejectMissingComposeService() throws Exception {
        when(composeFileDetector.detectComposeFiles(deploymentDirectory.toString()))
                .thenReturn(Optional.of(composeFile));
        when(composeRunner.executeComposeCommand(anyList(), eq(deploymentDirectory)))
                .thenReturn(List.of("db"));

        DeploymentStateException exception = assertThrows(
                DeploymentStateException.class,
                () -> strategy.prepare(deployment, deploymentDirectory)
        );

        assertTrue(exception.getMessage().contains("web"));
        verify(dockerService, never()).createNetwork(deploymentId);
        verify(composeRunner, never()).generateOverrideYaml(
                "web",
                3000,
                deploymentId,
                "net-12345678",
                "example.test",
                deploymentDirectory
        );
    }

    @Test
    void shouldActivateComposeDeployment() throws Exception {
        when(composeFileDetector.detectComposeFiles(deploymentDirectory.toString()))
                .thenReturn(Optional.of(composeFile));
        when(dockerService.getDeploymentNetworkName(deploymentId))
                .thenReturn("net-12345678");

        strategy.activate(deployment);

        verify(dockerService).connectTraefikToNetwork("net-12345678");
        verify(composeRunner).executeComposeCommand(
                argThat(command -> command.contains("start")),
                eq(deploymentDirectory)
        );
    }

    @Test
    void shouldSanitizeComposeProjectName() throws Exception {
        deployment.getProject().setProjectName("My App");
        when(composeFileDetector.detectComposeFiles(deploymentDirectory.toString()))
                .thenReturn(Optional.of(composeFile));
        when(dockerService.getDeploymentNetworkName(deploymentId))
                .thenReturn("net-12345678");

        String expectedProject = "my-app" + deploymentId.toString().substring(0, 8);

        strategy.activate(deployment);

        verify(composeRunner).executeComposeCommand(
                argThat(command -> command.contains("-p")
                        && command.contains(expectedProject)),
                eq(deploymentDirectory)
        );
    }

    @Test
    void shouldTearDownComposeDeploymentAndNetwork() throws Exception {
        when(composeFileDetector.detectComposeFiles(deploymentDirectory.toString()))
                .thenReturn(Optional.of(composeFile));
        when(dockerService.getDeploymentNetworkName(deploymentId))
                .thenReturn("net-12345678");

        strategy.teardown(deployment);

        verify(composeRunner).executeComposeCommand(
                argThat(command -> command.contains("down")
                        && command.contains("--remove-orphans")),
                eq(deploymentDirectory)
        );
        verify(dockerService).disconnectTraefikFromNetwork("net-12345678");
        verify(dockerService).removeNetworkIfPresent("net-12345678");
    }

    @Test
    void shouldRecoverComposeDeployment() throws Exception {
        when(composeFileDetector.detectComposeFiles(deploymentDirectory.toString()))
                .thenReturn(Optional.of(composeFile));
        when(dockerService.getDeploymentNetworkName(deploymentId))
                .thenReturn("net-12345678");

        strategy.recover(deployment);

        verify(dockerService).connectTraefikToNetwork("net-12345678");
        verify(composeRunner).executeComposeCommand(
                argThat(command -> command.contains("start")),
                eq(deploymentDirectory)
        );
    }
}
