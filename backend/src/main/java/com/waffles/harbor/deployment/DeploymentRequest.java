package com.waffles.harbor.deployment;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Builder
@NoArgsConstructor
@AllArgsConstructor
@Data
public class DeploymentRequest {

    @Size(max = 255)
    @Pattern(
            regexp = "^[A-Za-z0-9._-]+$",
            message = "Public service name contains invalid characters"
    )
    private String publicService;

    @NotNull(message = "Public port is required")
    @Min(value = 1, message = "Public port must be between 1 and 65535")
    @Max(value = 65535, message = "Public port must be between 1 and 65535")
    private Integer publicPort;
}
