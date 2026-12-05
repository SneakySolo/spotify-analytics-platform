package com.spotifyanalytics.platform.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.stereotype.Component;

import java.io.IOException;

@Component
public class OAuthSuccessHandler implements AuthenticationSuccessHandler {

    /**
     * NOTE : OAuth2AuthorizedClientService is a spring provided storage service
     * for OAuth2 authorized clients.
     * It keeps stuff like Access token, refresh token, etc
     */
    private final OAuth2AuthorizedClientService clients;
    private final SpotifyConnectionRepository repository;
    private final TokenCryptoService crypto;

    public OAuthSuccessHandler(
            OAuth2AuthorizedClientService clients,
            SpotifyConnectionRepository repository,
            TokenCryptoService crypto) {
        this.clients = clients;
        this.repository = repository;
        this.crypto = crypto;
    }

    @Override
    public void onAuthenticationSuccess(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication) throws IOException {
        OAuth2AuthenticationToken login =
                (OAuth2AuthenticationToken) authentication; // we convert the authentication obj as an OAuth specific object
        OAuth2AuthorizedClient client =
                clients.loadAuthorizedClient("spotify", login.getName()); // we get the Spotify OAuth2 client associated with this user

        // get the user and user id
        OAuth2User user = login.getPrincipal();
        String userId = user.getAttribute("id");

        if (userId == null) {
            throw new IllegalStateException("Spotify profile did not include an id");
        }

        // get those tokens and encrypt them
        String accessToken = crypto.encrypt(client.getAccessToken().getTokenValue());
        String refreshToken = null;

        if (client.getRefreshToken() != null) {
            refreshToken = crypto.encrypt(client.getRefreshToken().getTokenValue());
        }

        // see if whether the user already exist or not
        SpotifyConnection connection = repository.findById(userId).orElse(null);
        if (connection == null) { // if new user then create a record
            repository.save(new SpotifyConnection(
                    userId,
                    user.getAttribute("display_name"),
                    accessToken,
                    refreshToken,
                    client.getAccessToken().getExpiresAt()));
        }
        else { // if already a user then update those records
            connection.updateTokens(
                    accessToken,
                    refreshToken,
                    client.getAccessToken().getExpiresAt());
            repository.save(connection);
        }

        response.sendRedirect("/wrap?autogenerate=1"); // at last, send them to the wrap page
    }
}
