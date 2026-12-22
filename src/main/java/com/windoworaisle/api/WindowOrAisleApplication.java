package com.windoworaisle.api;

import java.time.ZoneOffset;
import java.util.TimeZone;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class WindowOrAisleApplication {

    public static void main(String[] args) {
        // The PostgreSQL driver sends the JVM time zone when opening a connection.
        TimeZone.setDefault(TimeZone.getTimeZone(ZoneOffset.UTC));
        SpringApplication.run(WindowOrAisleApplication.class, args);
    }
}
