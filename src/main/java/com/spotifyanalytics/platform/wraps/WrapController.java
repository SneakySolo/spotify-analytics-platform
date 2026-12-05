package com.spotifyanalytics.platform.wraps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.spotifyanalytics.platform.analytics.AnalyticsService;
import com.spotifyanalytics.platform.analytics.WrapResult;
import com.spotifyanalytics.platform.auth.SpotifyTokenService;
import com.spotifyanalytics.platform.spotify.SpotifyClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/wraps")
public class WrapController {

    private final StringRedisTemplate redis; // this is used to communicate with Redis and store/retrieve strings
    private final ObjectMapper mapper;
    private final SpotifyClient spotify;
    private final AnalyticsService analytics;
    private final Duration cacheTtl;
    private final boolean disableWrapCache;

    // injects the config value from application.yml or env variable
    // also we disable redis if we wanted to check latency, by default redis is enabled
    public WrapController(StringRedisTemplate redis, ObjectMapper mapper, SpotifyClient spotify,
                          AnalyticsService analytics,
                          @Value("${cache.wrap.ttl:15m}") Duration cacheTtl,
                          @Value("${performance.disable-wrap-cache:false}") boolean disableWrapCache) {
        this.redis = redis;
        this.mapper = mapper;
        this.spotify = spotify;
        this.analytics = analytics;
        this.cacheTtl = cacheTtl;
        this.disableWrapCache = disableWrapCache;
    }

    @PostMapping
    public ResponseEntity<?> generate(OAuth2AuthenticationToken authentication) {
        String key = "spotify_wrap:" + authentication.getName(); // we create a redis key, ex - spotify_wrap:12345678
        if (!disableWrapCache) {
            try {
                String cached = redis.opsForValue().get(key); // get the cache warp for the user
                if (cached != null) { // if there
                    JsonNode cachedResult = mapper.readTree(cached); // then we convert the JSON string to JsonNode
                    return ResponseEntity.ok(cachedResult);
                }
            }
            catch (Exception ignored) {
                // Redis is an optional performance cache; generate a fresh Wrap if unavailable.
            }
        }

        // if wrap is not found in cache, then
        try {
            WrapResult result = analytics.analyze(spotify.fetch(authentication)); // fetch the users spotify data and pass it to analytics module
            if (!disableWrapCache) {
                try {
                    redis.opsForValue().set(key, mapper.writeValueAsString(result), cacheTtl); // if done, then converts the Java object into a JSON string and then save to redis with ttl of 15 minutes
                }
                catch (Exception ignored) {
                    // A cache write failure must not fail Wrap generation.
                }
            }
            return ResponseEntity.ok(result); // return the result
        }
        catch (SpotifyTokenService.ReauthRequiredException exception) {
            return ResponseEntity.status(401).body(Map.of(
                    "code", "reauth_required",
                    "message", exception.getMessage()));
        }
        catch (SpotifyClient.SpotifyException exception) {
            return ResponseEntity.status(502).body(Map.of(
                    "code", "spotify_error",
                    "message", exception.getMessage()));
        }
        catch (Exception exception) {
            return ResponseEntity.internalServerError().body(Map.of(
                    "code", "generation_failed",
                    "message", "We could not generate your wrap. Please try again."));
        }
    }
}
