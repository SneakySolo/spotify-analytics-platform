package com.spotifyanalytics.platform.spotify;

import com.fasterxml.jackson.databind.JsonNode;
import com.spotifyanalytics.platform.auth.SpotifyTokenService;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Supplier;

@Service
public class SpotifyClient {

    private static final Logger log = LoggerFactory.getLogger(SpotifyClient.class);
    private final SpotifyTokenService tokens;
    private final CloseableHttpClient httpClient; // manages HTTP connection
    private final RestClient rest; // used to make request to spotify
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor(); // used to executes multiple API requests concurrently using virtual threads

    public SpotifyClient(SpotifyTokenService tokens) {
        this.tokens = tokens;

        // creating a connection pool
        PoolingHttpClientConnectionManager connectionManager = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(50) // upto 50 total connection
                .setMaxConnPerRoute(20) // and upto 20 connection at the same time
                .build();
        RequestConfig requestConfig = RequestConfig.custom() // configuring timeouts
                .setConnectionRequestTimeout(Timeout.ofSeconds(2)) // max time to wait for a connection from the above pool
                .setResponseTimeout(Timeout.ofSeconds(15)) // max time to wait for server's response
                .build();
        this.httpClient = HttpClients.custom() // attaches the connection pool
                .setConnectionManager(connectionManager) // apply the timeout config
                .setDefaultRequestConfig(requestConfig)
                .evictExpiredConnections() // this removes expired connections
                .build();
        this.rest = RestClient.builder() // create the spring rest client
                .baseUrl("https://api.spotify.com/v1") // setting spotify base url
                .requestFactory(new HttpComponentsClientHttpRequestFactory(httpClient)) // finally connect it to the Apache HTTP client
                .build();

        /**
         * NOTE - RestClient provides a convenient way to write API requests
         * and HttpClient handles the underlying HTTP connections, pooling and timeouts
         */
    }

    // fetches all the required Spotify data for the user
    public SpotifySnapshot fetch(OAuth2AuthenticationToken authentication) {

        String token = tokens.validAccessToken(authentication.getName()); // get the access token (if exp then gives out refresh tokens)

        // we hold the results in Future as they become available when the task finishes
        // we submit each task to the executor
        // also the 'timed()' measures how long the api call takes
        Future<SpotifySnapshot.Profile> profile = executor.submit(() -> timed("profile", () -> profile(token))); // fetching user's spotify profile
        Future<List<SpotifySnapshot.Track>> longTracks = executor.submit(() -> timed("top-tracks-long-term", () -> topTracks(token, "long_term"))); // fetching user's long term track
        Future<List<SpotifySnapshot.Track>> shortTracks = executor.submit(() -> timed("top-tracks-short-term", () -> topTracks(token, "short_term"))); // fetching short term tracks
        Future<List<SpotifySnapshot.Artist>> artists = executor.submit(() -> timed("top-artists", () -> topArtists(token))); // fetching user's top artist
        Future<List<SpotifySnapshot.PlayedTrack>> recent = executor.submit(() -> timed("recently-played", () -> recentlyPlayed(token))); // fetching the user's recently played tracks

        try {
            return new SpotifySnapshot( // we combined into one SpotifySnapshot object
                    await(profile), // we use await() as we need to waits for each Future to finish and retrieves its result
                    await(longTracks),
                    await(shortTracks),
                    await(artists),
                    await(recent));
        }
        catch (RuntimeException exception) { // if one fails, we cancel the remaining tasks
            profile.cancel(true);
            longTracks.cancel(true);
            shortTracks.cancel(true);
            artists.cancel(true);
            recent.cancel(true);
            throw exception;
        }
    }

    // we use this func to measure the api performance
    private <T> T timed(String endpoint, Supplier<T> operation) {
        long started = System.nanoTime(); // nano time for high precision
        try {
            T result = operation.get(); // store the result
            log.info("spotify_endpoint={} duration_ms={} outcome=success", endpoint, elapsedMillis(started));
            return result;
        }
        catch (RuntimeException exception) {
            log.info("spotify_endpoint={} duration_ms={} outcome=failure", endpoint, elapsedMillis(started));
            throw exception;
        }
    }

    // we need this to make API execution times easier to understand in logs.
    private long elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    // this func is used to get the future results, waits for async task to complete
    private <T> T await(Future<T> future) {
        try {
            return future.get(); // waits until task finishes and gets it
        }
        catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new SpotifyException("Spotify request was interrupted.", true, exception);
        }
        catch (ExecutionException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new SpotifyException("Spotify is temporarily unavailable. Please try again.", true, exception);
        }
    }

    // helps us get the user's profile
    private SpotifySnapshot.Profile profile(String token) {
        JsonNode n = get(token, "/me"); // calls the spotify /me endpoint
        return new SpotifySnapshot.Profile(n.path("display_name").asText(null), image(n));// gets the img and name from returned JSON
    }

    // func to get user's top tracks
    private List<SpotifySnapshot.Track> topTracks(String token, String range) {
        JsonNode root = get(token, "/me/top/tracks?time_range=" + range + "&limit=50"); // from top track endpoint, we req upto 50 tracks, range is as per requirment
        List<SpotifySnapshot.Track> out = new ArrayList<>();
        root.path("items").forEach(n -> out.add(track(n))); // convert each JSON track into a SpotifySnapshot.Track object using track() coz analytic module needs it that way

        return out;
    }

    // func to fetch top artists
    private List<SpotifySnapshot.Artist> topArtists(String token) {
        JsonNode root = get(token, "/me/top/artists?time_range=long_term&limit=50");
        List<SpotifySnapshot.Artist> out = new ArrayList<>();
        root.path("items").forEach(n -> out.add(artist(n))); // same logic

        return out;
    }

    // func to fetch recent played song by user
    private List<SpotifySnapshot.PlayedTrack> recentlyPlayed(String token) {
        JsonNode root = get(token, "/me/player/recently-played?limit=50"); // call recent played end point and req upto 50
        List<SpotifySnapshot.PlayedTrack> out = new ArrayList<>();
        root.path("items").forEach(n -> {
            try {
                out.add(new SpotifySnapshot.PlayedTrack(track(n.path("track")), // get the tracks
                        Instant.parse(n.path("played_at").asText()))); // get the time stamps
            }
            catch (RuntimeException ignored) {} });
        return out;
    }

    // helper func for making GET requests to Spotify
    private JsonNode get(String token, String path) {
        for (int attempt = 0; attempt < 3; attempt++) { // retry upto 3 times
            try {
                JsonNode root = rest.get() // creates GET req
                        .uri(path) // sets endpoint
                        .headers(h -> h.setBearerAuth(token)) // loads the bearer token
                        .retrieve() // executes the req
                        .body(JsonNode.class);

                if (root == null || !root.isObject()) {
                    throw new SpotifyException("Spotify returned an invalid response.", false);
                }
                return root;
            }
            catch (RestClientResponseException ex) {
                if (ex.getStatusCode().value() != 429 || attempt == 2) {
                    throw new SpotifyException("Spotify is temporarily unavailable. Please try again.", true, ex);
                }

                try { // wait before retrying
                    Thread.sleep(200L * (attempt + 1)); // sleep time inc after each iteration
                }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SpotifyException("Spotify request was interrupted.", true, interrupted);
                }
            }
            catch (SpotifyException ex) {
                throw ex;
            }
            catch (Exception ex) {
                throw new SpotifyException("Spotify is temporarily unavailable. Please try again.", true, ex);
            }
        }
        throw new SpotifyException("Spotify is temporarily unavailable. Please try again.", true);
    }

    //
    private SpotifySnapshot.Artist artist(JsonNode n) {
        List<String> genres = new ArrayList<>();
        n.path("genres").forEach(g -> genres.add(g.asText())); // get the genre

        return new SpotifySnapshot.Artist( // get teh artist id, name, genre and img
                n.path("id").asText(null),
                n.path("name").asText(null),
                genres,
                image(n)
        );
    }

    // func to get the track
    private SpotifySnapshot.Track track(JsonNode n) {
        JsonNode as = n.path("artists"); // get the artist associated with the track
        SpotifySnapshot.Artist a;
        if (as.isArray() && !as.isEmpty()) { // if at least one artist is associated
            a = artist(as.get(0));
        }
        else {
            a = new SpotifySnapshot.Artist(null, null, List.of(), null);
        }

        JsonNode album = n.path("album"); // also get the album info

        return new SpotifySnapshot.Track( //
                n.path("id").asText(null),
                n.path("name").asText(null),
                n.path("duration_ms").asInt(0),
                a,
                album.path("id").asText(null),
                album.path("name").asText(null),
                image(album)
        );
    }

    // func to extract image
    private String image(JsonNode n) {
        JsonNode images = n.path("images");

        if (images.isArray() && !images.isEmpty()) {
            return images.get(0).path("url").asText(null);
        }
        return null;
    }

    @PreDestroy
    void shutdown() { // for cleaning up resources (don't want conn being left open and unused)
        executor.close();
        try {
            httpClient.close();
        }
        catch (Exception exception) {
            log.warn("Could not close Spotify HTTP client cleanly.", exception);
        }
    }

    public static class SpotifyException extends RuntimeException {
        private final boolean retryable;

        public SpotifyException(String m, boolean r) {
            super(m); retryable = r;
        }

        public SpotifyException(String m, boolean r, Throwable c) {
            super(m, c); retryable = r;
        }
        public boolean retryable() {

            return retryable;
        }
    }
}