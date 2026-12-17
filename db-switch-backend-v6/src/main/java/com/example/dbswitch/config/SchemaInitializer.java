package com.example.dbswitch.config;

import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.Entities;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** Creates the tables (MySQL) and collections (MongoDB) if they do not exist. No data is inserted. */
@Component
public class SchemaInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SchemaInitializer.class);

    private final DatabaseRouter router;
    private final String initialActive;

    public SchemaInitializer(DatabaseRouter router,
                             @Value("${app.initial-active-db:A}") String initialActive) {
        this.router = router;
        this.initialActive = initialActive;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (DbName name : DbName.values()) {
            router.store(name).init(Entities.ALL);
        }
        router.initializeActive(DbName.parse(initialActive));
        log.info("{} is LIVE", router.getActive().label());
    }
}
