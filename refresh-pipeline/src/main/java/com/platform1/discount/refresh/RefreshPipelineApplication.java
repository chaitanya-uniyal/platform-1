package com.platform1.discount.refresh;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * Command-line entry point: {@code java -jar refresh-pipeline.jar <command> [--key=value ...]}.
 * The process exit code is the command's result (see {@link CommandRunner}), so scripts can check it.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class RefreshPipelineApplication {

    public static void main(String[] args) {
        System.exit(SpringApplication.exit(SpringApplication.run(RefreshPipelineApplication.class, args)));
    }
}
