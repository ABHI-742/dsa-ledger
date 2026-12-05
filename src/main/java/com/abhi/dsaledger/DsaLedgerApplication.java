package com.abhi.dsaledger;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class DsaLedgerApplication {

    public static void main(String[] args) {
        if (args.length == 1 && args[0].equals("generate-signing-key")) {
            // Prints a new JWK Set (one 3072-bit RSA key, private part included) for JWT_SIGNING_KEYS; starts nothing.
            System.out.println(com.abhi.dsaledger.config.JwtKeys.newKeySetJson());
            return;
        }
        SpringApplication.run(DsaLedgerApplication.class, args);
    }
}
