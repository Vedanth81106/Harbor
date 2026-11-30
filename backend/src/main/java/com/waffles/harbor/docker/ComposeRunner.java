package com.waffles.harbor.docker;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Path;
import java.util.List;

public class ComposeRunner {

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
}
