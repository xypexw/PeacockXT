package com.github.peacockxt.configuration;

import com.google.api.client.googleapis.auth.oauth2.GoogleIdTokenVerifier;
import com.google.api.client.googleapis.auth.oauth2.GooglePublicKeysManager;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

@Configuration
public class OAuth2Config {

    @Bean
    public GoogleIdTokenVerifier googleIdTokenVerifier(
            @Value("${oauth2.google.client-ids:}") List<String> rawClientIds
    ) {
        List<String> clientIds = rawClientIds.stream()
                .map(String::trim)
                .filter(id -> !id.isEmpty())
                .toList();

        GooglePublicKeysManager keysManager = new GooglePublicKeysManager.Builder(
                new NetHttpTransport(),
                GsonFactory.getDefaultInstance()
        ).build();

        return new GoogleIdTokenVerifier.Builder(keysManager)
                .setAudience(clientIds)
                .build();
    }
}
