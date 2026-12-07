package com.spotifyanalytics.platform.auth;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

@Service
public class SpotifyTokenService { // responsible for managing Spotify access & refresh tokens

    private final SpotifyConnectionRepository repository;
    private final TokenCryptoService crypto;
    private final RestClient http =
            RestClient.builder().baseUrl("https://accounts.spotify.com").build(); // this is diff from what we use in spotify client, coz this handles authentication and token operations
    private final String clientId;
    private final String clientSecret;

    public SpotifyTokenService(
            SpotifyConnectionRepository repository,
            TokenCryptoService crypto,
            Environment environment) {
        this.repository = repository;
        this.crypto = crypto;
        this.clientId = environment.getProperty("SPOTIFY_CLIENT_ID", "");
        this.clientSecret = environment.getProperty("SPOTIFY_CLIENT_SECRET", "");
    }

    // called by SpotifyClient before making req
    public String validAccessToken(String userId) {
        SpotifyConnection connection = repository.findById(userId) // search the db for a token
                .orElseThrow(() -> new ReauthRequiredException("Connect Spotify again."));

        // is disconnected then ask them to conect again
        if ("DISCONNECTED".equals(connection.getConnectionStatus())) {
            throw new ReauthRequiredException("Connect Spotify again.");
        }

        Instant expiry = connection.getAccessTokenExpiresAt(); // check expiry
        if (expiry != null && expiry.isAfter(Instant.now().plusSeconds(60))) { // if not expired with a 60 second buffer
            return crypto.decrypt(connection.getAccessTokenCiphertext()); // decrypt the token and return it
        }
        return refresh(connection); // if exp then send a refresh token
    }

    // comm with spotify to get a new token
    private String refresh(SpotifyConnection connection) {
        try {
            String credentials = clientId + ":" + clientSecret; // the format is 'client_id:client_secret'
            String basicAuth = Base64.getEncoder().encodeToString(
                    credentials.getBytes(StandardCharsets.UTF_8)); // convert cred into bytes and encode using base64, as spotify req auth
            String refreshToken = crypto.decrypt(
                    connection.getRefreshTokenCiphertext()); // get the ency refresh token from db and decrypt it

            // now we make the refresh request
            JsonNode response = http.post() // create a POST req
                    .uri("/api/token") // set spotify toke endpoint
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED) // url specific encoded data
                    .header("Authorization", "Basic " + basicAuth) // send application cred
                    .body("grant_type=refresh_token&refresh_token=" + refreshToken) // send ref tokenand grant type
                    .retrieve() // execute
                    .body(JsonNode.class);

            String accessToken = response.path("access_token").asText(); // extract new token
            String replacementRefreshToken =
                    response.path("refresh_token").asText(null); // extracts a replacement refresh token if Spotify provides one
            long expiresIn = response.path("expires_in").asLong(3600); // extract the time token is valid for (1 hr default)

            // update the db
            connection.updateTokens(
                    crypto.encrypt(accessToken),
                    replacementRefreshToken == null
                            ? null
                            : crypto.encrypt(replacementRefreshToken),
                    Instant.now().plusSeconds(expiresIn));
            repository.save(connection);
            return accessToken;
        } catch (HttpClientErrorException.BadRequest exception) {
            if (exception.getResponseBodyAsString().contains("invalid_grant")) {
                connection.disconnect();
                repository.save(connection);
                throw new ReauthRequiredException(
                        "Your Spotify connection expired. Connect again.");
            }
            throw exception;
        }
    }

    public static class ReauthRequiredException extends RuntimeException {
        public ReauthRequiredException(String message) {
            super(message);
        }
    }
}
