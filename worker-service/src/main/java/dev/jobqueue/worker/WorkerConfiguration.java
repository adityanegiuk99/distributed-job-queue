package dev.jobqueue.worker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WorkerConfiguration {
    @Bean
    ObjectMapper objectMapper() { return new ObjectMapper(); }
}
