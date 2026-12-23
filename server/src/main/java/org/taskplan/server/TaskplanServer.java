package org.taskplan.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** Entry point of the taskplan API server. */
@SpringBootApplication
@ConfigurationPropertiesScan
public class TaskplanServer {

    public static void main(String[] args) {
        SpringApplication.run(TaskplanServer.class, args);
    }
}
