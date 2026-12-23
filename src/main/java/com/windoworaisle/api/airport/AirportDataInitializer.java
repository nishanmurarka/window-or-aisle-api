package com.windoworaisle.api.airport;

import java.io.IOException;
import java.io.InputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "app.airports.import-on-startup", havingValue = "true", matchIfMissing = true)
public class AirportDataInitializer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(AirportDataInitializer.class);

    private final AirportImportService importService;
    private final Resource dataset;

    public AirportDataInitializer(
            AirportImportService importService,
            @Value("${app.airports.csv-path:classpath:data/airports.csv}") Resource dataset) {
        this.importService = importService;
        this.dataset = dataset;
    }

    @Override
    public void run(ApplicationArguments args) throws IOException {
        if (!dataset.exists()) {
            log.warn("Airport dataset resource not found; skipping startup import: {}", dataset);
            return;
        }
        try (InputStream stream = dataset.getInputStream()) {
            importService.importCsv(stream);
        }
    }
}
